/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.dbm;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The PostgreSQL side of Database Monitoring (V032, ADR-0011 C-306): query texts, settings and
 * their history, indexes and the APM links. Written by the DBM core's own thread, read by the DBM
 * query API. Every text here is already masked by the core (docs/21 section 6). Every read is
 * bounded by an explicit {@code LIMIT} or a key list.
 */
@Repository
public class DbmRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** Rows per batch statement. */
  static final int BATCH = 1_000;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public DbmRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  // --- query texts ------------------------------------------------------------------------------

  /**
   * One query text.
   *
   * @param entityId the database entity
   * @param signature the query signature
   * @param text the masked text
   * @param truncated whether it is incomplete
   * @param command the first keyword
   * @param procedure the module it belongs to, or null
   * @param firstSeen first seen
   * @param lastSeen last used
   */
  public record TextRow(
      long entityId,
      long signature,
      String text,
      boolean truncated,
      String command,
      @Nullable String procedure,
      Instant firstSeen,
      Instant lastSeen) {}

  /**
   * Inserts new texts and moves {@code last_seen} of known ones; a complete text replaces a
   * truncated one, a known module is kept when the new row has none.
   */
  public void upsertTexts(List<TextRow> rows) {
    for (int from = 0; from < rows.size(); from += BATCH) {
      List<TextRow> part = rows.subList(from, Math.min(rows.size(), from + BATCH));
      jdbc.batchUpdate(
          "INSERT INTO argos.dbm_query_text (entity_id, query_signature, text, truncated, command,"
              + " procedure, first_seen, last_seen) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
              + " ON CONFLICT (entity_id, query_signature) DO UPDATE SET"
              + " last_seen = GREATEST(argos.dbm_query_text.last_seen, EXCLUDED.last_seen),"
              + " text = CASE WHEN argos.dbm_query_text.truncated AND NOT EXCLUDED.truncated"
              + " THEN EXCLUDED.text ELSE argos.dbm_query_text.text END,"
              + " truncated = argos.dbm_query_text.truncated AND EXCLUDED.truncated,"
              + " procedure = COALESCE(EXCLUDED.procedure, argos.dbm_query_text.procedure)",
          part,
          part.size(),
          (ps, r) -> {
            ps.setLong(1, r.entityId());
            ps.setLong(2, r.signature());
            ps.setString(3, r.text());
            ps.setBoolean(4, r.truncated());
            ps.setString(5, r.command());
            if (r.procedure() == null) {
              ps.setNull(6, Types.VARCHAR);
            } else {
              ps.setString(6, r.procedure());
            }
            ps.setTimestamp(7, Timestamp.from(r.firstSeen()));
            ps.setTimestamp(8, Timestamp.from(r.lastSeen()));
          });
    }
  }

  /** Moves {@code last_seen} of known texts of one database to {@code seen}. */
  public void touchTexts(long entityId, Collection<Long> signatures, Instant seen) {
    List<Long> keys = new ArrayList<>(signatures);
    for (int from = 0; from < keys.size(); from += BATCH) {
      List<Long> part = keys.subList(from, Math.min(keys.size(), from + BATCH));
      jdbc.update(
          con -> {
            var ps =
                con.prepareStatement(
                    "UPDATE argos.dbm_query_text SET last_seen = ? WHERE entity_id = ?"
                        + " AND query_signature = ANY (?) AND last_seen < ?");
            ps.setTimestamp(1, Timestamp.from(seen));
            ps.setLong(2, entityId);
            ps.setArray(3, con.createArrayOf("bigint", part.toArray()));
            ps.setTimestamp(4, Timestamp.from(seen));
            return ps;
          });
    }
  }

  /** The texts of {@code signatures} of one database (at most 1,000 keys). */
  public Map<Long, TextRow> texts(long entityId, Collection<Long> signatures) {
    Map<Long, TextRow> out = new HashMap<>();
    if (signatures.isEmpty()) {
      return out;
    }
    List<Long> keys = new ArrayList<>(signatures);
    for (int from = 0; from < keys.size(); from += BATCH) {
      List<Long> part = keys.subList(from, Math.min(keys.size(), from + BATCH));
      jdbc.query(
          con -> {
            var ps =
                con.prepareStatement(
                    "SELECT entity_id, query_signature, text, truncated, command, procedure,"
                        + " first_seen, last_seen FROM argos.dbm_query_text"
                        + " WHERE entity_id = ? AND query_signature = ANY (?)");
            ps.setLong(1, entityId);
            Array array = con.createArrayOf("bigint", part.toArray());
            ps.setArray(2, array);
            return ps;
          },
          rs -> {
            TextRow t = text(rs);
            out.put(t.signature(), t);
          });
    }
    return out;
  }

  /** The signatures of one database whose text contains {@code search} (case-insensitive). */
  public List<Long> searchTexts(long entityId, String search, int limit) {
    String pattern = "%" + likeEscape(search) + "%";
    return jdbc.query(
        "SELECT query_signature FROM argos.dbm_query_text WHERE entity_id = ? AND text ILIKE ?"
            + " ESCAPE '!' ORDER BY last_seen DESC LIMIT ?",
        (rs, i) -> rs.getLong(1),
        entityId,
        pattern,
        limit);
  }

  /** The signatures of one database that belong to {@code procedure}. */
  public List<Long> procedureSignatures(long entityId, String procedure, int limit) {
    return jdbc.query(
        "SELECT query_signature FROM argos.dbm_query_text WHERE entity_id = ? AND procedure = ?"
            + " ORDER BY last_seen DESC LIMIT ?",
        (rs, i) -> rs.getLong(1),
        entityId,
        procedure,
        limit);
  }

  /** The databases that have texts (at most {@code limit}). */
  public List<Long> entitiesWithTexts(int limit) {
    return jdbc.query(
        "SELECT entity_id FROM argos.dbm_query_text GROUP BY entity_id ORDER BY entity_id LIMIT ?",
        (rs, i) -> rs.getLong(1),
        limit);
  }

  /** Deletes texts last used before {@code before}, at most {@code batch} rows. */
  public int cleanupTexts(Instant before, int batch) {
    return jdbc.update(
        "DELETE FROM argos.dbm_query_text WHERE ctid IN (SELECT ctid FROM argos.dbm_query_text"
            + " WHERE last_seen < ? LIMIT ?)",
        Timestamp.from(before),
        batch);
  }

  private static TextRow text(ResultSet rs) throws SQLException {
    return new TextRow(
        rs.getLong("entity_id"),
        rs.getLong("query_signature"),
        rs.getString("text"),
        rs.getBoolean("truncated"),
        rs.getString("command"),
        rs.getString("procedure"),
        rs.getTimestamp("first_seen").toInstant(),
        rs.getTimestamp("last_seen").toInstant());
  }

  static String likeEscape(String s) {
    StringBuilder out = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '!' || c == '%' || c == '_') {
        out.append('!');
      }
      out.append(c);
    }
    return out.toString();
  }

  // --- settings ---------------------------------------------------------------------------------

  /**
   * One stored setting.
   *
   * @param name the name
   * @param value the value (masked for secrets), or null
   * @param unit the unit, or null
   * @param defaultValue the built-in default, or null
   * @param source where the value comes from, or null
   * @param pendingRestart whether a change waits for a restart
   * @param valueChangedAt when the core last saw the value change, or null
   */
  public record SettingRow(
      String name,
      @Nullable String value,
      @Nullable String unit,
      @Nullable String defaultValue,
      @Nullable String source,
      boolean pendingRestart,
      @Nullable Instant valueChangedAt) {}

  /**
   * One change.
   *
   * @param name the setting
   * @param oldValue the previous value, or null
   * @param newValue the new value, or null
   * @param changedAt when the change was seen
   */
  public record HistoryRow(
      String name, @Nullable String oldValue, @Nullable String newValue, Instant changedAt) {}

  /** The stored settings of a database, by name (at most {@code limit}). */
  public Map<String, SettingRow> settings(long entityId, int limit) {
    Map<String, SettingRow> out = new LinkedHashMap<>();
    jdbc.query(
        "SELECT name, value, unit, default_value, source, pending_restart, value_changed_at"
            + " FROM argos.dbm_settings WHERE entity_id = ? ORDER BY name LIMIT ?",
        rs -> {
          Timestamp changed = rs.getTimestamp("value_changed_at");
          out.put(
              rs.getString("name"),
              new SettingRow(
                  rs.getString("name"),
                  rs.getString("value"),
                  rs.getString("unit"),
                  rs.getString("default_value"),
                  rs.getString("source"),
                  rs.getBoolean("pending_restart"),
                  changed == null ? null : changed.toInstant()));
        },
        entityId,
        limit);
    return out;
  }

  /**
   * Replaces the settings of a database with {@code rows} and appends {@code history}, in one
   * transaction.
   */
  public void replaceSettings(
      long entityId, List<SettingRow> rows, List<HistoryRow> history, Instant readAt) {
    tx.executeWithoutResult(
        status -> {
          jdbc.update("DELETE FROM argos.dbm_settings WHERE entity_id = ?", entityId);
          for (int from = 0; from < rows.size(); from += BATCH) {
            List<SettingRow> part = rows.subList(from, Math.min(rows.size(), from + BATCH));
            jdbc.batchUpdate(
                "INSERT INTO argos.dbm_settings (entity_id, name, value, unit, default_value,"
                    + " source, pending_restart, value_changed_at, read_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                part,
                part.size(),
                (ps, r) -> {
                  ps.setLong(1, entityId);
                  ps.setString(2, r.name());
                  ps.setString(3, r.value());
                  ps.setString(4, r.unit());
                  ps.setString(5, r.defaultValue());
                  ps.setString(6, r.source());
                  ps.setBoolean(7, r.pendingRestart());
                  if (r.valueChangedAt() == null) {
                    ps.setNull(8, Types.TIMESTAMP_WITH_TIMEZONE);
                  } else {
                    ps.setTimestamp(8, Timestamp.from(r.valueChangedAt()));
                  }
                  ps.setTimestamp(9, Timestamp.from(readAt));
                });
          }
          if (!history.isEmpty()) {
            jdbc.batchUpdate(
                "INSERT INTO argos.dbm_settings_history (entity_id, name, old_value, new_value,"
                    + " changed_at) VALUES (?, ?, ?, ?, ?)",
                history,
                history.size(),
                (ps, h) -> {
                  ps.setLong(1, entityId);
                  ps.setString(2, h.name());
                  ps.setString(3, h.oldValue());
                  ps.setString(4, h.newValue());
                  ps.setTimestamp(5, Timestamp.from(h.changedAt()));
                });
          }
        });
  }

  /** The changes of a database in {@code [from, to)}, newest first. */
  public List<HistoryRow> history(long entityId, Instant from, Instant to, int limit) {
    return jdbc.query(
        "SELECT name, old_value, new_value, changed_at FROM argos.dbm_settings_history"
            + " WHERE entity_id = ? AND changed_at >= ? AND changed_at < ?"
            + " ORDER BY changed_at DESC, id DESC LIMIT ?",
        (rs, i) ->
            new HistoryRow(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()),
        entityId,
        Timestamp.from(from),
        Timestamp.from(to),
        limit);
  }

  /** Deletes history older than {@code before}, at most {@code batch} rows. */
  public int cleanupHistory(Instant before, int batch) {
    return jdbc.update(
        "DELETE FROM argos.dbm_settings_history WHERE id IN (SELECT id FROM"
            + " argos.dbm_settings_history WHERE changed_at < ? LIMIT ?)",
        Timestamp.from(before),
        batch);
  }

  // --- indexes ----------------------------------------------------------------------------------

  /**
   * One index.
   *
   * @param database the database ('' for the connection's)
   * @param schema the schema
   * @param table the table
   * @param index the index
   * @param columns the key columns (masked)
   * @param unique unique
   * @param primary primary key
   * @param scans scans since the statistics reset, or null
   * @param sizeBytes size, or null
   * @param readAt when it was read
   */
  public record IndexRow(
      String database,
      String schema,
      String table,
      String index,
      List<String> columns,
      boolean unique,
      boolean primary,
      @Nullable Long scans,
      @Nullable Long sizeBytes,
      Instant readAt) {}

  /** Replaces the indexes of a database (every database of the snapshot) with {@code rows}. */
  public void replaceIndexes(long entityId, List<IndexRow> rows) {
    tx.executeWithoutResult(
        status -> {
          jdbc.update("DELETE FROM argos.dbm_indexes WHERE entity_id = ?", entityId);
          for (int from = 0; from < rows.size(); from += BATCH) {
            List<IndexRow> part = rows.subList(from, Math.min(rows.size(), from + BATCH));
            jdbc.batchUpdate(
                "INSERT INTO argos.dbm_indexes (entity_id, database, schema_name, table_name,"
                    + " index_name, columns, is_unique, is_primary, scans, size_bytes, read_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                part,
                part.size(),
                (ps, r) -> {
                  ps.setLong(1, entityId);
                  ps.setString(2, r.database());
                  ps.setString(3, r.schema());
                  ps.setString(4, r.table());
                  ps.setString(5, r.index());
                  ps.setArray(6, ps.getConnection().createArrayOf("text", r.columns().toArray()));
                  ps.setBoolean(7, r.unique());
                  ps.setBoolean(8, r.primary());
                  if (r.scans() == null) {
                    ps.setNull(9, Types.BIGINT);
                  } else {
                    ps.setLong(9, r.scans());
                  }
                  if (r.sizeBytes() == null) {
                    ps.setNull(10, Types.BIGINT);
                  } else {
                    ps.setLong(10, r.sizeBytes());
                  }
                  ps.setTimestamp(11, Timestamp.from(r.readAt()));
                });
          }
        });
  }

  /**
   * One missing index suggestion of the optimizer (V033).
   *
   * @param database the database ('' for the connection's)
   * @param schema the schema
   * @param table the table
   * @param equalityColumns equality predicate columns
   * @param inequalityColumns other predicate columns
   * @param includedColumns included columns
   * @param seeks seeks it would have served
   * @param scans scans it would have served
   * @param avgTotalUserCost average statement cost, or null
   * @param avgUserImpact expected cost reduction in percent, or null
   * @param readAt when it was read
   */
  public record MissingIndexRow(
      String database,
      String schema,
      String table,
      List<String> equalityColumns,
      List<String> inequalityColumns,
      List<String> includedColumns,
      long seeks,
      long scans,
      @Nullable Double avgTotalUserCost,
      @Nullable Double avgUserImpact,
      Instant readAt) {}

  /** Replaces the missing index suggestions of a database entity with {@code rows}, in order. */
  public void replaceMissingIndexes(long entityId, List<MissingIndexRow> rows) {
    tx.executeWithoutResult(
        status -> {
          jdbc.update("DELETE FROM argos.dbm_missing_indexes WHERE entity_id = ?", entityId);
          if (rows.isEmpty()) {
            return;
          }
          jdbc.batchUpdate(
              "INSERT INTO argos.dbm_missing_indexes (entity_id, ordinal, database, schema_name,"
                  + " table_name, equality_columns, inequality_columns, included_columns, seeks,"
                  + " scans, avg_total_user_cost, avg_user_impact, read_at)"
                  + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
              new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                  MissingIndexRow r = rows.get(i);
                  ps.setLong(1, entityId);
                  ps.setInt(2, i);
                  ps.setString(3, r.database());
                  ps.setString(4, r.schema());
                  ps.setString(5, r.table());
                  ps.setArray(
                      6, ps.getConnection().createArrayOf("text", r.equalityColumns().toArray()));
                  ps.setArray(
                      7, ps.getConnection().createArrayOf("text", r.inequalityColumns().toArray()));
                  ps.setArray(
                      8, ps.getConnection().createArrayOf("text", r.includedColumns().toArray()));
                  ps.setLong(9, r.seeks());
                  ps.setLong(10, r.scans());
                  if (r.avgTotalUserCost() == null) {
                    ps.setNull(11, Types.DOUBLE);
                  } else {
                    ps.setDouble(11, r.avgTotalUserCost());
                  }
                  if (r.avgUserImpact() == null) {
                    ps.setNull(12, Types.DOUBLE);
                  } else {
                    ps.setDouble(12, r.avgUserImpact());
                  }
                  ps.setTimestamp(13, Timestamp.from(r.readAt()));
                }

                @Override
                public int getBatchSize() {
                  return rows.size();
                }
              });
        });
  }

  /** The missing index suggestions of a database entity, in the engine's order. */
  public List<MissingIndexRow> missingIndexes(long entityId, int limit) {
    return jdbc.query(
        "SELECT database, schema_name, table_name, equality_columns, inequality_columns,"
            + " included_columns, seeks, scans, avg_total_user_cost, avg_user_impact, read_at"
            + " FROM argos.dbm_missing_indexes WHERE entity_id = ? ORDER BY ordinal LIMIT ?",
        (rs, i) -> {
          double cost = rs.getDouble("avg_total_user_cost");
          Double costValue = rs.wasNull() ? null : cost;
          double impact = rs.getDouble("avg_user_impact");
          Double impactValue = rs.wasNull() ? null : impact;
          return new MissingIndexRow(
              rs.getString("database"),
              rs.getString("schema_name"),
              rs.getString("table_name"),
              textArray(rs.getArray("equality_columns")),
              textArray(rs.getArray("inequality_columns")),
              textArray(rs.getArray("included_columns")),
              rs.getLong("seeks"),
              rs.getLong("scans"),
              costValue,
              impactValue,
              rs.getTimestamp("read_at").toInstant());
        },
        entityId,
        limit);
  }

  private static List<String> textArray(@Nullable Array a) throws SQLException {
    List<String> out = new ArrayList<>();
    if (a != null) {
      for (Object o : (Object[]) a.getArray()) {
        out.add(String.valueOf(o));
      }
    }
    return out;
  }

  /** The indexes of a database (at most {@code limit}). */
  public List<IndexRow> indexes(long entityId, int limit) {
    return jdbc.query(
        "SELECT database, schema_name, table_name, index_name, columns, is_unique, is_primary,"
            + " scans, size_bytes, read_at FROM argos.dbm_indexes WHERE entity_id = ?"
            + " ORDER BY database, schema_name, table_name, index_name LIMIT ?",
        (rs, i) -> {
          Array a = rs.getArray("columns");
          List<String> columns = new ArrayList<>();
          if (a != null) {
            for (Object o : (Object[]) a.getArray()) {
              columns.add(String.valueOf(o));
            }
          }
          long scans = rs.getLong("scans");
          Long scanValue = rs.wasNull() ? null : scans;
          long size = rs.getLong("size_bytes");
          Long sizeValue = rs.wasNull() ? null : size;
          return new IndexRow(
              rs.getString("database"),
              rs.getString("schema_name"),
              rs.getString("table_name"),
              rs.getString("index_name"),
              columns,
              rs.getBoolean("is_unique"),
              rs.getBoolean("is_primary"),
              scanValue,
              sizeValue,
              rs.getTimestamp("read_at").toInstant());
        },
        entityId,
        limit);
  }

  // --- APM links --------------------------------------------------------------------------------

  /**
   * One link.
   *
   * @param appId the application
   * @param sqlId the agent dictionary id of the statement
   * @param entityId the database entity
   * @param signature the query signature
   */
  public record LinkRow(int appId, long sqlId, long entityId, long signature) {}

  /**
   * One agent statement of the dictionary.
   *
   * @param appId the application
   * @param sqlId the dictionary id
   * @param text the agent's normalized text
   */
  public record AgentSql(int appId, long sqlId, String text) {}

  /** Writes links (new ones inserted, known ones moved to {@code seen}). */
  public void upsertLinks(List<LinkRow> rows, Instant seen) {
    for (int from = 0; from < rows.size(); from += BATCH) {
      List<LinkRow> part = rows.subList(from, Math.min(rows.size(), from + BATCH));
      jdbc.batchUpdate(
          "INSERT INTO argos.dbm_apm_links (app_id, sql_id, entity_id, query_signature, last_seen)"
              + " VALUES (?, ?, ?, ?, ?) ON CONFLICT (app_id, sql_id, entity_id) DO UPDATE SET"
              + " query_signature = EXCLUDED.query_signature, last_seen = EXCLUDED.last_seen",
          part,
          part.size(),
          (ps, r) -> {
            ps.setInt(1, r.appId());
            ps.setLong(2, r.sqlId());
            ps.setLong(3, r.entityId());
            ps.setLong(4, r.signature());
            ps.setTimestamp(5, Timestamp.from(seen));
          });
    }
  }

  /** Deletes links not seen since {@code before}. */
  public int cleanupLinks(Instant before) {
    return jdbc.update(
        "DELETE FROM argos.dbm_apm_links WHERE last_seen < ?", Timestamp.from(before));
  }

  /** The statements of the agents' SQL dictionary of {@code appIds} seen since {@code since}. */
  public List<AgentSql> agentSql(Collection<Integer> appIds, Instant since, int limit) {
    if (appIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT app_id, hash64, text FROM argos.dictionary WHERE kind = 'sql'"
                      + " AND app_id = ANY (?) AND last_seen >= ? AND NOT truncated"
                      + " ORDER BY last_seen DESC LIMIT ?");
          ps.setArray(1, con.createArrayOf("integer", appIds.toArray()));
          ps.setTimestamp(2, Timestamp.from(since));
          ps.setInt(3, limit);
          return ps;
        },
        (rs, i) -> new AgentSql(rs.getInt(1), rs.getLong(2), rs.getString(3)));
  }

  /** The signatures of {@code entityId} among {@code signatures} that have a text. */
  public List<Long> knownSignatures(long entityId, Collection<Long> signatures) {
    return new ArrayList<>(texts(entityId, signatures).keySet());
  }

  /** The links of a query. */
  public List<LinkRow> linksOf(long entityId, long signature, int limit) {
    return jdbc.query(
        "SELECT app_id, sql_id, entity_id, query_signature FROM argos.dbm_apm_links"
            + " WHERE entity_id = ? AND query_signature = ? ORDER BY app_id, sql_id LIMIT ?",
        (rs, i) -> new LinkRow(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)),
        entityId,
        signature,
        limit);
  }

  /** The links of a database. */
  public List<LinkRow> linksOfEntity(long entityId, int limit) {
    return jdbc.query(
        "SELECT app_id, sql_id, entity_id, query_signature FROM argos.dbm_apm_links"
            + " WHERE entity_id = ? ORDER BY app_id, sql_id LIMIT ?",
        (rs, i) -> new LinkRow(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)),
        entityId,
        limit);
  }

  /** The links of statements of an application. */
  public List<LinkRow> linksOfApp(int appId, Collection<Long> sqlIds) {
    if (sqlIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT app_id, sql_id, entity_id, query_signature FROM argos.dbm_apm_links"
                      + " WHERE app_id = ? AND sql_id = ANY (?) ORDER BY sql_id, entity_id"
                      + " LIMIT 1000");
          ps.setInt(1, appId);
          ps.setArray(2, con.createArrayOf("bigint", sqlIds.toArray()));
          return ps;
        },
        (rs, i) -> new LinkRow(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
  }

  /** The number of applications linked to each of {@code entityIds}. */
  public Map<Long, Integer> linkedApps(Collection<Long> entityIds) {
    Map<Long, Integer> out = new HashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT entity_id, count(DISTINCT app_id) FROM argos.dbm_apm_links"
                      + " WHERE entity_id = ANY (?) GROUP BY entity_id");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          return ps;
        },
        rs -> {
          out.put(rs.getLong(1), rs.getInt(2));
        });
    return out;
  }

  /** The number of applications per linked signature of one database. */
  public Map<Long, Integer> linkedAppsBySignature(long entityId, Collection<Long> signatures) {
    Map<Long, Integer> out = new HashMap<>();
    if (signatures.isEmpty()) {
      return out;
    }
    jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT query_signature, count(DISTINCT app_id) FROM argos.dbm_apm_links"
                      + " WHERE entity_id = ? AND query_signature = ANY (?) GROUP BY"
                      + " query_signature");
          ps.setLong(1, entityId);
          ps.setArray(2, con.createArrayOf("bigint", signatures.toArray()));
          return ps;
        },
        rs -> {
          out.put(rs.getLong(1), rs.getInt(2));
        });
    return out;
  }

  // --- events, roles, plan baselines and table statistics (V041, ADR-0011 C-323) ----------------

  /**
   * One Database Monitoring event.
   *
   * @param id the event id (ignored on insert)
   * @param entityId the database entity
   * @param clusterEntityId the cluster entity the instance is a member of, or null
   * @param ts when it happened
   * @param type {@code role_change} or {@code plan_cost_change}
   * @param fromRole the previous role (role_change)
   * @param toRole the new role (role_change)
   * @param querySignature the query (plan_cost_change)
   * @param planSignature the new plan (plan_cost_change)
   * @param previousPlanSignature the cheapest known plan before (plan_cost_change)
   * @param cost the new plan's cost
   * @param previousCost the cheapest known cost before
   * @param costRatio cost / previous cost
   * @param database the database the statement ran in ('' when unknown)
   */
  public record EventRow(
      long id,
      long entityId,
      @Nullable Long clusterEntityId,
      Instant ts,
      String type,
      @Nullable String fromRole,
      @Nullable String toRole,
      @Nullable Long querySignature,
      @Nullable Long planSignature,
      @Nullable Long previousPlanSignature,
      @Nullable Double cost,
      @Nullable Double previousCost,
      @Nullable Double costRatio,
      String database,
      @Nullable String awsCategory,
      @Nullable String awsMessage) {

    /** An event of Argos itself (role and plan changes): no RDS event fields. */
    public EventRow(
        long id,
        long entityId,
        @Nullable Long clusterEntityId,
        Instant ts,
        String type,
        @Nullable String fromRole,
        @Nullable String toRole,
        @Nullable Long querySignature,
        @Nullable Long planSignature,
        @Nullable Long previousPlanSignature,
        @Nullable Double cost,
        @Nullable Double previousCost,
        @Nullable Double costRatio,
        String database) {
      this(
          id,
          entityId,
          clusterEntityId,
          ts,
          type,
          fromRole,
          toRole,
          querySignature,
          planSignature,
          previousPlanSignature,
          cost,
          previousCost,
          costRatio,
          database,
          null,
          null);
    }
  }

  /** Inserts one event ({@code id} is assigned). */
  public void insertEvent(EventRow e) {
    jdbc.update(
        "INSERT INTO argos.dbm_events (entity_id, cluster_entity_id, ts, type, from_role, to_role,"
            + " query_signature, plan_signature, previous_plan_signature, cost, previous_cost,"
            + " cost_ratio, database) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        ps -> {
          ps.setLong(1, e.entityId());
          setLong(ps, 2, e.clusterEntityId());
          ps.setTimestamp(3, Timestamp.from(e.ts()));
          ps.setString(4, e.type());
          ps.setString(5, e.fromRole());
          ps.setString(6, e.toRole());
          setLong(ps, 7, e.querySignature());
          setLong(ps, 8, e.planSignature());
          setLong(ps, 9, e.previousPlanSignature());
          setDouble(ps, 10, e.cost());
          setDouble(ps, 11, e.previousCost());
          setDouble(ps, 12, e.costRatio());
          ps.setString(13, e.database());
        });
  }

  /**
   * The events of {@code entityIds} (as the instance or as its cluster), newest first.
   *
   * @param type one type, or null for every type
   */
  public List<EventRow> events(
      Collection<Long> entityIds, @Nullable String type, Instant from, Instant to, int limit) {
    if (entityIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT id, entity_id, cluster_entity_id, ts, type, from_role, to_role,"
                      + " query_signature, plan_signature, previous_plan_signature, cost,"
                      + " previous_cost, cost_ratio, database, aws_category, aws_message"
                      + " FROM argos.dbm_events"
                      + " WHERE (entity_id = ANY (?) OR cluster_entity_id = ANY (?))"
                      + " AND (CAST(? AS text) IS NULL OR type = ?) AND ts >= ? AND ts < ?"
                      + " ORDER BY ts DESC, id DESC LIMIT ?");
          Array ids = con.createArrayOf("bigint", entityIds.toArray());
          ps.setArray(1, ids);
          ps.setArray(2, ids);
          ps.setString(3, type);
          ps.setString(4, type);
          ps.setTimestamp(5, Timestamp.from(from));
          ps.setTimestamp(6, Timestamp.from(to));
          ps.setInt(7, limit);
          return ps;
        },
        (rs, i) ->
            new EventRow(
                rs.getLong("id"),
                rs.getLong("entity_id"),
                longOrNull(rs, "cluster_entity_id"),
                rs.getTimestamp("ts").toInstant(),
                rs.getString("type"),
                rs.getString("from_role"),
                rs.getString("to_role"),
                longOrNull(rs, "query_signature"),
                longOrNull(rs, "plan_signature"),
                longOrNull(rs, "previous_plan_signature"),
                doubleOrNull(rs, "cost"),
                doubleOrNull(rs, "previous_cost"),
                doubleOrNull(rs, "cost_ratio"),
                rs.getString("database"),
                rs.getString("aws_category"),
                rs.getString("aws_message")));
  }

  /** Deletes events older than {@code before} (at most {@code batch} rows). */
  public int cleanupEvents(Instant before, int batch) {
    return jdbc.update(
        "DELETE FROM argos.dbm_events WHERE id IN (SELECT id FROM argos.dbm_events"
            + " WHERE ts < ? LIMIT ?)",
        Timestamp.from(before),
        batch);
  }

  /**
   * The last replication role of a database entity.
   *
   * @param entityId the database entity
   * @param role primary, replica, writer, reader, mixed or resolving
   * @param changedAt when it last changed, or null (never seen changing)
   * @param seenAt last read
   */
  public record RoleRow(long entityId, String role, @Nullable Instant changedAt, Instant seenAt) {}

  /** The last roles of {@code entityIds}. */
  public Map<Long, RoleRow> roles(Collection<Long> entityIds) {
    Map<Long, RoleRow> out = new HashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT entity_id, role, changed_at, seen_at FROM argos.dbm_roles"
                      + " WHERE entity_id = ANY (?)");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          return ps;
        },
        rs -> {
          Timestamp changed = rs.getTimestamp("changed_at");
          out.put(
              rs.getLong("entity_id"),
              new RoleRow(
                  rs.getLong("entity_id"),
                  rs.getString("role"),
                  changed == null ? null : changed.toInstant(),
                  rs.getTimestamp("seen_at").toInstant()));
        });
    return out;
  }

  /** Stores the last role of a database entity. */
  public void upsertRole(RoleRow r) {
    jdbc.update(
        "INSERT INTO argos.dbm_roles (entity_id, role, changed_at, seen_at) VALUES (?, ?, ?, ?)"
            + " ON CONFLICT (entity_id) DO UPDATE SET role = EXCLUDED.role,"
            + " changed_at = EXCLUDED.changed_at, seen_at = EXCLUDED.seen_at",
        r.entityId(),
        r.role(),
        r.changedAt() == null ? null : Timestamp.from(r.changedAt()),
        Timestamp.from(r.seenAt()));
  }

  /** Deletes roles not read since {@code before} (a target removed long ago). */
  public int cleanupRoles(Instant before) {
    return jdbc.update("DELETE FROM argos.dbm_roles WHERE seen_at < ?", Timestamp.from(before));
  }

  /**
   * The plan cost baseline of one query.
   *
   * @param querySignature the query
   * @param cheapestPlan the cheapest plan seen
   * @param cheapestCost its cost (positive)
   * @param plans the plans known for the query, oldest first (at most 32)
   * @param seenAt last written
   */
  public record BaselineRow(
      long querySignature,
      long cheapestPlan,
      double cheapestCost,
      List<Long> plans,
      Instant seenAt) {

    /** Copies. */
    public BaselineRow {
      plans = List.copyOf(plans);
    }
  }

  /** The plan cost baseline of a query, or null. */
  public @Nullable BaselineRow baseline(long entityId, long querySignature) {
    List<BaselineRow> rows =
        jdbc.query(
            "SELECT query_signature, cheapest_plan_signature, cheapest_cost, plan_signatures,"
                + " seen_at FROM argos.dbm_plan_baselines WHERE entity_id = ?"
                + " AND query_signature = ?",
            (rs, i) -> {
              List<Long> plans = new ArrayList<>();
              Array a = rs.getArray("plan_signatures");
              if (a != null) {
                for (Object o : (Object[]) a.getArray()) {
                  plans.add(((Number) o).longValue());
                }
              }
              return new BaselineRow(
                  rs.getLong("query_signature"),
                  rs.getLong("cheapest_plan_signature"),
                  rs.getDouble("cheapest_cost"),
                  plans,
                  rs.getTimestamp("seen_at").toInstant());
            },
            entityId,
            querySignature);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** Stores the plan cost baseline of a query. */
  public void upsertBaseline(long entityId, BaselineRow r) {
    jdbc.update(
        con -> {
          var ps =
              con.prepareStatement(
                  "INSERT INTO argos.dbm_plan_baselines (entity_id, query_signature,"
                      + " cheapest_plan_signature, cheapest_cost, plan_signatures, seen_at)"
                      + " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (entity_id, query_signature)"
                      + " DO UPDATE SET cheapest_plan_signature ="
                      + " EXCLUDED.cheapest_plan_signature, cheapest_cost = EXCLUDED.cheapest_cost,"
                      + " plan_signatures = EXCLUDED.plan_signatures, seen_at = EXCLUDED.seen_at");
          ps.setLong(1, entityId);
          ps.setLong(2, r.querySignature());
          ps.setLong(3, r.cheapestPlan());
          ps.setDouble(4, r.cheapestCost());
          ps.setArray(5, con.createArrayOf("bigint", r.plans().toArray()));
          ps.setTimestamp(6, Timestamp.from(r.seenAt()));
          return ps;
        });
  }

  /** Deletes baselines not written since {@code before} (at most {@code batch} rows). */
  public int cleanupBaselines(Instant before, int batch) {
    return jdbc.update(
        "DELETE FROM argos.dbm_plan_baselines WHERE ctid IN (SELECT ctid FROM"
            + " argos.dbm_plan_baselines WHERE seen_at < ? LIMIT ?)",
        Timestamp.from(before),
        batch);
  }

  /**
   * The scan statistics of one table as last read.
   *
   * @param database the database ('' for the connection's)
   * @param schema the schema
   * @param table the table
   * @param liveRows estimated live rows, or null
   * @param seqScans sequential scans since the statistics reset, or null
   * @param seqRowsRead rows read by sequential scans, or null
   * @param indexScans index scans, or null
   * @param sizeBytes table size, or null
   * @param readAt when it was read
   */
  public record TableStatRow(
      String database,
      String schema,
      String table,
      @Nullable Long liveRows,
      @Nullable Long seqScans,
      @Nullable Long seqRowsRead,
      @Nullable Long indexScans,
      @Nullable Long sizeBytes,
      Instant readAt) {}

  /** Replaces the table statistics of a database entity with {@code rows}. */
  public void replaceTableStats(long entityId, List<TableStatRow> rows) {
    tx.executeWithoutResult(
        status -> {
          jdbc.update("DELETE FROM argos.dbm_table_stats WHERE entity_id = ?", entityId);
          for (int from = 0; from < rows.size(); from += BATCH) {
            List<TableStatRow> part = rows.subList(from, Math.min(rows.size(), from + BATCH));
            jdbc.batchUpdate(
                "INSERT INTO argos.dbm_table_stats (entity_id, database, schema_name, table_name,"
                    + " live_rows, seq_scans, seq_rows_read, index_scans, size_bytes, read_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                part,
                part.size(),
                (ps, r) -> {
                  ps.setLong(1, entityId);
                  ps.setString(2, r.database());
                  ps.setString(3, r.schema());
                  ps.setString(4, r.table());
                  setLong(ps, 5, r.liveRows());
                  setLong(ps, 6, r.seqScans());
                  setLong(ps, 7, r.seqRowsRead());
                  setLong(ps, 8, r.indexScans());
                  setLong(ps, 9, r.sizeBytes());
                  ps.setTimestamp(10, Timestamp.from(r.readAt()));
                });
          }
        });
  }

  /** The table statistics of a database entity, most rows read by sequential scans first. */
  public List<TableStatRow> tableStats(long entityId, int limit) {
    return jdbc.query(
        "SELECT database, schema_name, table_name, live_rows, seq_scans, seq_rows_read,"
            + " index_scans, size_bytes, read_at FROM argos.dbm_table_stats WHERE entity_id = ?"
            + " ORDER BY seq_rows_read DESC NULLS LAST, schema_name, table_name LIMIT ?",
        (rs, i) ->
            new TableStatRow(
                rs.getString("database"),
                rs.getString("schema_name"),
                rs.getString("table_name"),
                longOrNull(rs, "live_rows"),
                longOrNull(rs, "seq_scans"),
                longOrNull(rs, "seq_rows_read"),
                longOrNull(rs, "index_scans"),
                longOrNull(rs, "size_bytes"),
                rs.getTimestamp("read_at").toInstant()),
        entityId,
        limit);
  }

  private static void setLong(PreparedStatement ps, int i, @Nullable Long v) throws SQLException {
    if (v == null) {
      ps.setNull(i, Types.BIGINT);
    } else {
      ps.setLong(i, v);
    }
  }

  private static void setDouble(PreparedStatement ps, int i, @Nullable Double v)
      throws SQLException {
    if (v == null || !Double.isFinite(v)) {
      ps.setNull(i, Types.DOUBLE);
    } else {
      ps.setDouble(i, v);
    }
  }

  private static @Nullable Long longOrNull(ResultSet rs, String column) throws SQLException {
    long v = rs.getLong(column);
    return rs.wasNull() ? null : v;
  }

  private static @Nullable Double doubleOrNull(ResultSet rs, String column) throws SQLException {
    double v = rs.getDouble(column);
    return rs.wasNull() ? null : v;
  }
}
