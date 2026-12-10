/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.dbm;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The stored results of the Database Monitoring recommendation monitor (V043, docs/26 section 2.6,
 * ADR-0011 C-326): per database entity the open recommendations with when they were first and last
 * found, the resolved ones (kept 90 days) and the last evaluation. Written by the monitor's thread
 * only ({@link #apply}, one transaction per database), read by the database detail and the fleet
 * list. Every read is bounded by a key list and an explicit {@code LIMIT}.
 */
@Repository
public class DbmRecommendationStore {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** Largest stored detail (bytes of its JSON text, the V043 CHECK). */
  public static final int MAX_DETAIL_BYTES = 4_096;

  /** Days a resolved recommendation is kept (the nightly clean-up). */
  public static final int RESOLVED_DAYS = 90;

  /** Rows the clean-up deletes per statement. */
  public static final int BATCH = 5_000;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public DbmRecommendationStore(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  /**
   * One recommendation as the monitor computed it.
   *
   * @param kind the kind
   * @param severity info, warning or critical
   * @param identity the recommendation's identity (kind, database, schema, table, index, signature,
   *     source joined): {@link #targetKey} hashes it
   * @param database the database as the engine names it, or null
   * @param schema the schema, or null
   * @param table the table, or null
   * @param index the index, or null
   * @param signature the query signature (bits), or null
   * @param source the evidence source, or null
   * @param detail the numbers behind it
   */
  public record Current(
      String kind,
      String severity,
      String identity,
      @Nullable String database,
      @Nullable String schema,
      @Nullable String table,
      @Nullable String index,
      @Nullable Long signature,
      @Nullable String source,
      Map<String, Object> detail) {}

  /**
   * One stored recommendation.
   *
   * @param entityId the database entity
   * @param kind the kind
   * @param targetKey the hashed identity
   * @param severity the last severity
   * @param database the database ('' when none)
   * @param schema the schema ('' when none)
   * @param table the table ('' when none)
   * @param index the index ('' when none)
   * @param signature the query signature, or null
   * @param source the evidence source ('' when none)
   * @param detail the stored detail
   * @param firstSeen when first found (this occurrence)
   * @param lastSeen the last run that found it
   * @param resolvedAt null while open
   */
  public record Row(
      long entityId,
      String kind,
      String targetKey,
      String severity,
      String database,
      String schema,
      String table,
      String index,
      @Nullable Long signature,
      String source,
      Map<String, Object> detail,
      Instant firstSeen,
      Instant lastSeen,
      @Nullable Instant resolvedAt) {

    /** Whether it is still open. */
    public boolean open() {
      return resolvedAt == null;
    }
  }

  /**
   * What one {@link #apply} changed.
   *
   * @param opened rows inserted or reopened
   * @param kept open rows found again
   * @param resolved open rows no longer found
   */
  public record Applied(int opened, int kept, int resolved) {}

  /** The hashed identity of a recommendation: 32 hexadecimal digits of SHA-256. */
  public static String targetKey(String identity) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  /**
   * The JSON text of a detail within {@link #MAX_DETAIL_BYTES}: the detail itself, else its
   * numbers, booleans and short strings with {@code "truncated": true}.
   */
  static String detailJson(Map<String, Object> detail) {
    String full = JSON.writeValueAsString(detail);
    if (full.getBytes(StandardCharsets.UTF_8).length <= MAX_DETAIL_BYTES) {
      return full;
    }
    Map<String, Object> small = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : detail.entrySet()) {
      Object v = e.getValue();
      if (v instanceof Number || v instanceof Boolean) {
        small.put(e.getKey(), v);
      } else if (v instanceof String s && s.length() <= 256) {
        small.put(e.getKey(), s);
      }
    }
    small.put("truncated", true);
    String cut = JSON.writeValueAsString(small);
    return cut.getBytes(StandardCharsets.UTF_8).length <= MAX_DETAIL_BYTES
        ? cut
        : "{\"truncated\":true}";
  }

  /**
   * Records one evaluation of a database at {@code at}: the current recommendations are inserted
   * (first and last seen {@code at}) or moved on (last seen {@code at}, severity and detail
   * replaced); a resolved one found again is reopened with first seen {@code at}; an open one not
   * found any more is resolved at {@code at}; the run marker is set. One transaction.
   */
  public Applied apply(long entityId, List<Current> current, Instant at) {
    Map<String, Current> byKey = new LinkedHashMap<>();
    for (Current c : current) {
      byKey.putIfAbsent(c.kind() + "\u0000" + targetKey(c.identity()), c);
    }
    Applied result =
        tx.execute(
            status -> {
              Map<String, Boolean> stored = new HashMap<>();
              jdbc.query(
                  "SELECT kind, target_key, resolved_at IS NULL AS open"
                      + " FROM argos.dbm_recommendations WHERE entity_id = ? FOR UPDATE",
                  rs -> {
                    stored.put(
                        rs.getString("kind") + "\u0000" + rs.getString("target_key"),
                        rs.getBoolean("open"));
                  },
                  entityId);
              Timestamp ts = Timestamp.from(at);
              int opened = 0;
              int kept = 0;
              List<Object[]> inserts = new ArrayList<>();
              List<Object[]> updates = new ArrayList<>();
              for (Map.Entry<String, Current> e : byKey.entrySet()) {
                Current c = e.getValue();
                String key = e.getKey().substring(e.getKey().indexOf('\u0000') + 1);
                Boolean open = stored.get(e.getKey());
                String detail = detailJson(c.detail());
                if (open == null) {
                  opened++;
                  inserts.add(
                      new Object[] {
                        entityId,
                        c.kind(),
                        key,
                        c.severity(),
                        nz(c.database()),
                        nz(c.schema()),
                        nz(c.table()),
                        nz(c.index()),
                        c.signature(),
                        nz(c.source()),
                        detail,
                        ts,
                        ts
                      });
                } else {
                  if (open) {
                    kept++;
                  } else {
                    opened++;
                  }
                  updates.add(
                      new Object[] {c.severity(), detail, ts, ts, ts, entityId, c.kind(), key});
                }
              }
              if (!inserts.isEmpty()) {
                jdbc.batchUpdate(
                    "INSERT INTO argos.dbm_recommendations (entity_id, kind, target_key, severity,"
                        + " database, schema_name, table_name, index_name, query_signature,"
                        + " source, detail, first_seen, last_seen) VALUES"
                        + " (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?)",
                    inserts,
                    inserts.size(),
                    (ps, r) -> {
                      ps.setLong(1, (Long) r[0]);
                      ps.setString(2, (String) r[1]);
                      ps.setString(3, (String) r[2]);
                      ps.setString(4, (String) r[3]);
                      ps.setString(5, (String) r[4]);
                      ps.setString(6, (String) r[5]);
                      ps.setString(7, (String) r[6]);
                      ps.setString(8, (String) r[7]);
                      if (r[8] == null) {
                        ps.setNull(9, Types.BIGINT);
                      } else {
                        ps.setLong(9, (Long) r[8]);
                      }
                      ps.setString(10, (String) r[9]);
                      ps.setString(11, (String) r[10]);
                      ps.setTimestamp(12, (Timestamp) r[11]);
                      ps.setTimestamp(13, (Timestamp) r[12]);
                    });
              }
              if (!updates.isEmpty()) {
                // A reopened row starts a new occurrence: its first_seen moves to this run.
                jdbc.batchUpdate(
                    "UPDATE argos.dbm_recommendations SET severity = ?, detail = CAST(? AS jsonb),"
                        + " last_seen = ?,"
                        + " first_seen = CASE WHEN resolved_at IS NULL THEN first_seen ELSE ? END,"
                        + " resolved_at = NULL"
                        + " WHERE entity_id = ? AND kind = ? AND target_key = ?"
                        + " AND last_seen <= ?",
                    updates,
                    updates.size(),
                    (ps, r) -> {
                      ps.setString(1, (String) r[0]);
                      ps.setString(2, (String) r[1]);
                      ps.setTimestamp(3, (Timestamp) r[2]);
                      ps.setTimestamp(4, (Timestamp) r[3]);
                      ps.setLong(5, (Long) r[5]);
                      ps.setString(6, (String) r[6]);
                      ps.setString(7, (String) r[7]);
                      ps.setTimestamp(8, (Timestamp) r[4]);
                    });
              }
              int resolved = 0;
              for (Map.Entry<String, Boolean> e : stored.entrySet()) {
                if (Boolean.TRUE.equals(e.getValue()) && !byKey.containsKey(e.getKey())) {
                  int sep = e.getKey().indexOf('\u0000');
                  resolved +=
                      jdbc.update(
                          "UPDATE argos.dbm_recommendations SET resolved_at = ?"
                              + " WHERE entity_id = ? AND kind = ? AND target_key = ?"
                              + " AND resolved_at IS NULL",
                          ts,
                          entityId,
                          e.getKey().substring(0, sep),
                          e.getKey().substring(sep + 1));
                }
              }
              jdbc.update(
                  "INSERT INTO argos.dbm_recommendation_runs (entity_id, evaluated_at, open_count)"
                      + " VALUES (?, ?, ?) ON CONFLICT (entity_id) DO UPDATE SET"
                      + " evaluated_at = GREATEST(argos.dbm_recommendation_runs.evaluated_at,"
                      + " EXCLUDED.evaluated_at), open_count = EXCLUDED.open_count",
                  entityId,
                  ts,
                  byKey.size());
              return new Applied(opened, kept, resolved);
            });
    return result == null ? new Applied(0, 0, 0) : result;
  }

  /**
   * The filter of a read.
   *
   * @param kinds the kinds (empty: every kind)
   * @param severities the severities (empty: every severity)
   * @param open true: open only, false: resolved only, null: both
   */
  public record Filter(Set<String> kinds, Set<String> severities, @Nullable Boolean open) {

    /** Every row. */
    public static Filter all() {
      return new Filter(Set.of(), Set.of(), null);
    }
  }

  /**
   * The rows of the databases that pass the filter: open first, then the incident-related kinds
   * (long_running, high_impact_blocker, disk_queue_depth, low_storage; docs/26 section 2.1.6), then
   * by severity (critical first) and last seen (newest first), at most {@code limit}.
   */
  public List<Row> list(Collection<Long> entityIds, Filter f, int limit) {
    if (entityIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT entity_id, kind, target_key, severity, database, schema_name,"
                      + " table_name, index_name, query_signature, source, detail::text AS detail,"
                      + " first_seen, last_seen, resolved_at FROM argos.dbm_recommendations"
                      + " WHERE entity_id = ANY (?)"
                      + " AND (cardinality(CAST(? AS text[])) = 0 OR kind = ANY (?))"
                      + " AND (cardinality(CAST(? AS text[])) = 0 OR severity = ANY (?))"
                      + " AND (CAST(? AS boolean) IS NULL"
                      + " OR (resolved_at IS NULL) = CAST(? AS boolean))"
                      + " ORDER BY resolved_at IS NULL DESC,"
                      + " kind IN ('long_running', 'high_impact_blocker', 'disk_queue_depth',"
                      + " 'low_storage') DESC,"
                      + " CASE severity WHEN 'critical' THEN 0 WHEN 'warning' THEN 1 ELSE 2 END,"
                      + " last_seen DESC, entity_id, kind, target_key LIMIT ?");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          Array kinds = con.createArrayOf("text", f.kinds().toArray());
          ps.setArray(2, kinds);
          ps.setArray(3, kinds);
          Array severities = con.createArrayOf("text", f.severities().toArray());
          ps.setArray(4, severities);
          ps.setArray(5, severities);
          if (f.open() == null) {
            ps.setNull(6, Types.BOOLEAN);
            ps.setNull(7, Types.BOOLEAN);
          } else {
            ps.setBoolean(6, f.open());
            ps.setBoolean(7, f.open());
          }
          ps.setInt(8, limit);
          return ps;
        },
        (rs, i) -> row(rs));
  }

  /** The open recommendations of the databases per kind. */
  public Map<String, Long> openByKind(Collection<Long> entityIds) {
    Map<String, Long> out = new TreeMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        (Connection con) -> {
          var ps =
              con.prepareStatement(
                  "SELECT kind, count(*) FROM argos.dbm_recommendations"
                      + " WHERE entity_id = ANY (?) AND resolved_at IS NULL GROUP BY kind");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          return ps;
        },
        rs -> {
          out.put(rs.getString(1), rs.getLong(2));
        });
    return out;
  }

  /** The last evaluation of each database that has one. */
  public Map<Long, Instant> runs(Collection<Long> entityIds) {
    Map<Long, Instant> out = new HashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        (Connection con) -> {
          var ps =
              con.prepareStatement(
                  "SELECT entity_id, evaluated_at FROM argos.dbm_recommendation_runs"
                      + " WHERE entity_id = ANY (?)");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          return ps;
        },
        rs -> {
          out.put(rs.getLong(1), rs.getTimestamp(2).toInstant());
        });
    return out;
  }

  /**
   * Deletes the recommendations resolved before {@code before}, the open ones of databases not
   * evaluated since then (monitoring removed or the database gone: nothing will resolve them) and
   * the run markers of databases not evaluated since then that have no row left, {@value #BATCH}
   * rows per statement.
   *
   * @return the recommendation rows deleted
   */
  public long cleanupResolved(Instant before) {
    long total = 0;
    while (true) {
      int n =
          jdbc.update(
              "DELETE FROM argos.dbm_recommendations WHERE (entity_id, kind, target_key) IN"
                  + " (SELECT entity_id, kind, target_key FROM argos.dbm_recommendations"
                  + " WHERE resolved_at < ? LIMIT ?)",
              Timestamp.from(before),
              BATCH);
      total += n;
      if (n < BATCH) {
        break;
      }
    }
    while (true) {
      int n =
          jdbc.update(
              "DELETE FROM argos.dbm_recommendations WHERE (entity_id, kind, target_key) IN"
                  + " (SELECT d.entity_id, d.kind, d.target_key FROM argos.dbm_recommendations d"
                  + " LEFT JOIN argos.dbm_recommendation_runs r ON r.entity_id = d.entity_id"
                  + " WHERE d.resolved_at IS NULL"
                  + " AND (r.evaluated_at IS NULL OR r.evaluated_at < ?) LIMIT ?)",
              Timestamp.from(before),
              BATCH);
      total += n;
      if (n < BATCH) {
        break;
      }
    }
    jdbc.update(
        "DELETE FROM argos.dbm_recommendation_runs r WHERE r.evaluated_at < ?"
            + " AND NOT EXISTS (SELECT 1 FROM argos.dbm_recommendations d"
            + " WHERE d.entity_id = r.entity_id)",
        Timestamp.from(before));
    return total;
  }

  private static Row row(ResultSet rs) throws SQLException {
    long sig = rs.getLong("query_signature");
    Long signature = rs.wasNull() ? null : sig;
    Timestamp resolved = rs.getTimestamp("resolved_at");
    Map<String, Object> detail;
    try {
      detail = JSON.readValue(rs.getString("detail"), MAP);
    } catch (RuntimeException e) {
      detail = Map.of();
    }
    return new Row(
        rs.getLong("entity_id"),
        rs.getString("kind"),
        rs.getString("target_key"),
        rs.getString("severity"),
        rs.getString("database"),
        rs.getString("schema_name"),
        rs.getString("table_name"),
        rs.getString("index_name"),
        signature,
        rs.getString("source"),
        detail == null ? Map.of() : detail,
        rs.getTimestamp("first_seen").toInstant(),
        rs.getTimestamp("last_seen").toInstant(),
        resolved == null ? null : resolved.toInstant());
  }

  private static String nz(@Nullable String s) {
    return s == null ? "" : s;
  }
}
