/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.metricstore;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The series dictionary of the generic metric store (PostgreSQL V029 {@code metric_names}, {@code
 * metric_series}; ADR-0011 C-290, 13 §3.8, §6.5). The metric store writes it from its writer thread
 * (new names and series, the hourly {@code last_seen}, the nightly cleanup) and reads it to resolve
 * a query's series before ClickHouse is read. Who may see which series is decided by the caller
 * (entity ids it passes); every statement is bounded by an explicit {@code LIMIT} or an id list.
 */
@Repository
public class MetricSeriesRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** Rows per batch statement. */
  static final int BATCH = 1_000;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final TypeReference<TreeMap<String, String>> LABELS = new TypeReference<>() {};

  private final JdbcTemplate jdbc;

  public MetricSeriesRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * A metric name.
   *
   * @param name the name
   * @param kind {@code gauge} or {@code counter}
   * @param unit the unit, or null
   */
  public record NameRow(String name, String kind, @Nullable String unit) {}

  /**
   * An active series as the store keeps it in memory.
   *
   * @param seriesId the series id (64 bits)
   * @param entityId the entity id (64 bits)
   * @param entityKind the entity kind key
   * @param name the metric name
   * @param lastSeen the persisted last time
   */
  public record ActiveRow(
      long seriesId, long entityId, String entityKind, String name, Instant lastSeen) {}

  /**
   * A new series (or one seen again after it was inactive).
   *
   * @param seriesId the series id
   * @param entityId the entity id
   * @param entityKind the entity kind key
   * @param name the metric name
   * @param labels the labels
   * @param firstSeen the time of its point ({@code first_seen})
   * @param lastSeen the time the store accepted it ({@code last_seen}, the server clock)
   */
  public record NewSeries(
      long seriesId,
      long entityId,
      String entityKind,
      String name,
      Map<String, String> labels,
      Instant firstSeen,
      Instant lastSeen) {}

  /**
   * A series a query reads.
   *
   * @param seriesId the series id
   * @param entityId the entity id
   * @param labels the labels
   */
  public record SeriesRow(long seriesId, long entityId, Map<String, String> labels) {}

  /**
   * A name of the catalog with its series count.
   *
   * @param name the name
   * @param kind {@code gauge} or {@code counter}
   * @param unit the unit, or null
   * @param entityKind the entity kind of its series (the most common one)
   * @param series the number of series (of the given entities)
   */
  public record NameCount(
      String name, String kind, @Nullable String unit, String entityKind, long series) {}

  // --- writer ----------------------------------------------------------------------------------

  /** Every metric name (at most {@code limit}). */
  public List<NameRow> names(int limit) {
    return jdbc.query(
        "SELECT name, kind, unit FROM argos.metric_names ORDER BY name LIMIT ?",
        (rs, i) -> new NameRow(rs.getString(1), rs.getString(2), rs.getString(3)),
        limit);
  }

  /** The series seen since {@code since} (at most {@code limit}, most recent first). */
  public List<ActiveRow> active(Instant since, int limit) {
    return jdbc.query(
        "SELECT series_id, entity_id, entity_kind, name, last_seen FROM argos.metric_series"
            + " WHERE last_seen >= ? ORDER BY last_seen DESC LIMIT ?",
        (rs, i) ->
            new ActiveRow(
                rs.getLong(1),
                rs.getLong(2),
                rs.getString(3),
                rs.getString(4),
                rs.getTimestamp(5).toInstant()),
        Timestamp.from(since),
        limit);
  }

  /** Inserts names that do not exist yet (an existing name keeps its kind and unit). */
  public void insertNames(Collection<NameRow> names) {
    if (names.isEmpty()) {
      return;
    }
    List<NameRow> list = List.copyOf(names);
    for (int from = 0; from < list.size(); from += BATCH) {
      List<NameRow> part = list.subList(from, Math.min(list.size(), from + BATCH));
      jdbc.batchUpdate(
          "INSERT INTO argos.metric_names (name, kind, unit) VALUES (?, ?, ?)"
              + " ON CONFLICT (name) DO NOTHING",
          part,
          part.size(),
          (ps, n) -> {
            ps.setString(1, n.name());
            ps.setString(2, n.kind());
            ps.setString(3, n.unit());
          });
    }
  }

  /**
   * Inserts series; an existing series (seen again after a pause, or by a second server) keeps its
   * {@code first_seen} and gets the later {@code last_seen}.
   */
  public void upsertSeries(Collection<NewSeries> series) {
    if (series.isEmpty()) {
      return;
    }
    List<NewSeries> list = List.copyOf(series);
    for (int from = 0; from < list.size(); from += BATCH) {
      List<NewSeries> part = list.subList(from, Math.min(list.size(), from + BATCH));
      jdbc.batchUpdate(
          "INSERT INTO argos.metric_series"
              + " (series_id, entity_id, entity_kind, name, labels, first_seen, last_seen)"
              + " VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, ?)"
              + " ON CONFLICT (series_id) DO UPDATE"
              + " SET first_seen = LEAST(argos.metric_series.first_seen, EXCLUDED.first_seen),"
              + " last_seen = GREATEST(argos.metric_series.last_seen, EXCLUDED.last_seen)",
          part,
          part.size(),
          (ps, s) -> {
            ps.setLong(1, s.seriesId());
            ps.setLong(2, s.entityId());
            ps.setString(3, s.entityKind());
            ps.setString(4, s.name());
            ps.setString(5, JSON.writeValueAsString(new TreeMap<>(s.labels())));
            ps.setTimestamp(6, Timestamp.from(s.firstSeen()));
            ps.setTimestamp(7, Timestamp.from(s.lastSeen()));
          });
    }
  }

  /** Moves {@code last_seen} of the series forward to {@code seen}. */
  public void touch(Collection<Long> seriesIds, Instant seen) {
    if (seriesIds.isEmpty()) {
      return;
    }
    List<Long> list = List.copyOf(seriesIds);
    Timestamp t = Timestamp.from(seen);
    for (int from = 0; from < list.size(); from += BATCH) {
      List<Long> part = list.subList(from, Math.min(list.size(), from + BATCH));
      jdbc.update(
          con -> {
            PreparedStatement ps =
                con.prepareStatement(
                    "UPDATE argos.metric_series SET last_seen = GREATEST(last_seen, ?)"
                        + " WHERE series_id = ANY(?)");
            ps.setTimestamp(1, t);
            ps.setArray(2, longs(con, part));
            return ps;
          });
    }
  }

  /**
   * Deletes series last seen before {@code before} and names without series created before it.
   *
   * @return the number of deleted series
   */
  public int cleanup(Instant before, int limit) {
    Timestamp t = Timestamp.from(before);
    int series =
        jdbc.update(
            "DELETE FROM argos.metric_series WHERE series_id IN (SELECT series_id FROM"
                + " argos.metric_series WHERE last_seen < ? LIMIT ?)",
            t,
            limit);
    jdbc.update(
        "DELETE FROM argos.metric_names n WHERE n.created_at < ? AND NOT EXISTS (SELECT 1 FROM"
            + " argos.metric_series s WHERE s.name = n.name)",
        t);
    return series;
  }

  // --- queries ---------------------------------------------------------------------------------

  /** One name, if it exists. */
  public Optional<NameRow> name(String name) {
    List<NameRow> rows =
        jdbc.query(
            "SELECT name, kind, unit FROM argos.metric_names WHERE name = ?",
            (rs, i) -> new NameRow(rs.getString(1), rs.getString(2), rs.getString(3)),
            name);
    return rows.stream().findFirst();
  }

  /** The distinct entities with series of {@code name} (at most {@code limit}). */
  public List<Long> entitiesOf(String name, int limit) {
    return jdbc.queryForList(
        "SELECT DISTINCT entity_id FROM argos.metric_series WHERE name = ? LIMIT ?",
        Long.class,
        name,
        limit);
  }

  /** The distinct entities with series of any name (at most {@code limit}). */
  public List<Long> entities(int limit) {
    return jdbc.queryForList(
        "SELECT DISTINCT entity_id FROM argos.metric_series LIMIT ?", Long.class, limit);
  }

  /**
   * The series of {@code name} of the given entities whose labels match every filter (a key to its
   * accepted values) and that may have points in {@code [from, to)} (first seen before {@code to},
   * last seen at or after {@code activeSince}), at most {@code limit}.
   *
   * @param entityIds the entities, or null for every entity
   */
  public List<SeriesRow> resolve(
      String name,
      @Nullable Collection<Long> entityIds,
      Map<String, List<String>> labelFilters,
      Instant activeSince,
      Instant to,
      int limit) {
    StringBuilder sql =
        new StringBuilder(
            "SELECT series_id, entity_id, labels::text FROM argos.metric_series WHERE name = ?"
                + " AND last_seen >= ? AND first_seen < ?");
    if (entityIds != null) {
      sql.append(" AND entity_id = ANY(?)");
    }
    for (int i = 0; i < labelFilters.size(); i++) {
      sql.append(" AND labels ->> ? = ANY(?)");
    }
    sql.append(" ORDER BY series_id LIMIT ?");
    List<Map.Entry<String, List<String>>> filters = new ArrayList<>(labelFilters.entrySet());
    return jdbc.query(
        con -> {
          PreparedStatement ps = con.prepareStatement(sql.toString());
          int i = 1;
          ps.setString(i++, name);
          ps.setTimestamp(i++, Timestamp.from(activeSince));
          ps.setTimestamp(i++, Timestamp.from(to));
          if (entityIds != null) {
            ps.setArray(i++, longs(con, entityIds));
          }
          for (Map.Entry<String, List<String>> f : filters) {
            ps.setString(i++, f.getKey());
            ps.setArray(i++, con.createArrayOf("text", f.getValue().toArray()));
          }
          ps.setInt(i, limit);
          return ps;
        },
        (rs, n) -> new SeriesRow(rs.getLong(1), rs.getLong(2), labels(rs.getString(3))));
  }

  /**
   * Names starting with {@code prefix} with their series counts (of the given entities), sorted by
   * name, at most {@code limit}.
   *
   * @param entityIds the entities, or null for every entity
   * @param entityKind only series of entities of this kind, or null
   */
  public List<NameCount> nameCounts(
      String prefix, @Nullable String entityKind, @Nullable Collection<Long> entityIds, int limit) {
    StringBuilder sql =
        new StringBuilder(
            "SELECT n.name, n.kind, n.unit, mode() WITHIN GROUP (ORDER BY s.entity_kind),"
                + " count(*) FROM argos.metric_names n JOIN argos.metric_series s ON s.name ="
                + " n.name WHERE starts_with(n.name, ?)");
    if (entityKind != null) {
      sql.append(" AND s.entity_kind = ?");
    }
    if (entityIds != null) {
      sql.append(" AND s.entity_id = ANY(?)");
    }
    sql.append(" GROUP BY n.name, n.kind, n.unit ORDER BY n.name LIMIT ?");
    return jdbc.query(
        con -> {
          PreparedStatement ps = con.prepareStatement(sql.toString());
          int i = 1;
          ps.setString(i++, prefix);
          if (entityKind != null) {
            ps.setString(i++, entityKind);
          }
          if (entityIds != null) {
            ps.setArray(i++, longs(con, entityIds));
          }
          ps.setInt(i, limit);
          return ps;
        },
        (rs, n) ->
            new NameCount(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5)));
  }

  /** The label keys of the series of {@code name} (of the given entities), sorted. */
  public List<String> labelKeys(String name, @Nullable Collection<Long> entityIds, int limit) {
    String sql =
        "SELECT DISTINCT k FROM argos.metric_series, jsonb_object_keys(labels) AS k WHERE name = ?"
            + (entityIds != null ? " AND entity_id = ANY(?)" : "")
            + " ORDER BY k LIMIT ?";
    return jdbc.query(
        con -> {
          PreparedStatement ps = con.prepareStatement(sql);
          int i = 1;
          ps.setString(i++, name);
          if (entityIds != null) {
            ps.setArray(i++, longs(con, entityIds));
          }
          ps.setInt(i, limit);
          return ps;
        },
        (rs, n) -> rs.getString(1));
  }

  /**
   * The values of label {@code key} starting with {@code prefix}, sorted, at most {@code limit}.
   */
  public List<String> labelValues(
      String name, String key, String prefix, @Nullable Collection<Long> entityIds, int limit) {
    // The JSONB "?" operator would clash with the JDBC placeholder: jsonb_exists instead.
    String sql =
        "SELECT DISTINCT labels ->> ? AS v FROM argos.metric_series WHERE name = ?"
            + " AND jsonb_exists(labels, ?) AND starts_with(labels ->> ?, ?)"
            + (entityIds != null ? " AND entity_id = ANY(?)" : "")
            + " ORDER BY v LIMIT ?";
    return jdbc.query(
        con -> {
          PreparedStatement ps = con.prepareStatement(sql);
          int i = 1;
          ps.setString(i++, key);
          ps.setString(i++, name);
          ps.setString(i++, key);
          ps.setString(i++, key);
          ps.setString(i++, prefix);
          if (entityIds != null) {
            ps.setArray(i++, longs(con, entityIds));
          }
          ps.setInt(i, limit);
          return ps;
        },
        (rs, n) -> rs.getString(1));
  }

  private static Array longs(Connection con, Collection<Long> ids) throws SQLException {
    return con.createArrayOf("bigint", ids.toArray());
  }

  private static Map<String, String> labels(String json) {
    if (json == null || json.isEmpty()) {
      return Map.of();
    }
    return JSON.readValue(json, LABELS);
  }
}
