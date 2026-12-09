/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.CounterDeltas;
import io.argos.server.integrations.collectors.Points;
import io.argos.server.integrations.collectors.oracle.OracleShared.OracleTargetState;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.metricstore.api.MetricSink.WriteResult;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The Oracle item {@value #ID} (docs/21 section 2, "DB 상태 메트릭"): generic metrics {@code oracle_*}
 * of the instance every 15 seconds, from the base views only (no metric views, no AWR; C-298), in
 * groups that fail on their own ({@code metrics_partial}) and are skipped when their view is not
 * granted ({@code skipped_groups} fact).
 *
 * <ul>
 *   <li>{@code sysstat}: commits, rollbacks, logical and physical reads and writes, executions,
 *       parses (hard, failed), user calls, redo, sorts, long table scans, CPU and DB time,
 *       deadlocks and enqueue waits, logons, network bytes ({@code V$SYSSTAT}); the buffer cache
 *       hit ratio over the interval from the increases.
 *   <li>{@code waits}: wait time and waits per wait class ({@code V$SYSTEM_WAIT_CLASS}, idle left
 *       out).
 *   <li>{@code limits}: sessions, processes and transactions against their limits.
 *   <li>{@code sessions}: user sessions, active, blocked, idle in transaction.
 *   <li>{@code instance}: uptime, open mode, role; SGA and PGA. The fact {@code db_role} is {@code
 *       V$DATABASE.DATABASE_ROLE} in lower case with underscores ({@code primary}, {@code
 *       physical_standby}, ...).
 *   <li>{@code tablespaces}: used and total bytes and percent of the 50 fullest.
 *   <li>{@code dataguard}: transport and apply lag on a standby.
 * </ul>
 *
 * <p>Common names for the DBM core: {@code db_connections_used} and {@code db_connections_max}
 * (sessions and their limit), {@code db_connection_usage} (used over limit, 0 to 1, when the limit
 * is a number), {@code db_deadlocks} (counter) and {@code db_replication_lag_seconds} (apply lag on
 * a standby).
 */
public final class OracleMetricsItem extends OracleItem {

  /** The item id. */
  public static final String ID = "oracle_metrics";

  private static final Pattern INTERVAL =
      Pattern.compile("([+-])?(\\d+)\\s+(\\d+):(\\d+):(\\d+)(?:\\.(\\d+))?");

  /** {@code V$SYSSTAT} names to metric names, units and scale (centiseconds to ms). */
  private static final Map<String, Stat> STATS = stats();

  private record Stat(String metric, String unit, double scale) {}

  private static Map<String, Stat> stats() {
    Map<String, Stat> m = new HashMap<>();
    m.put("user commits", new Stat("oracle_user_commits", "1", 1));
    m.put("user rollbacks", new Stat("oracle_user_rollbacks", "1", 1));
    m.put("transaction rollbacks", new Stat("oracle_transaction_rollbacks", "1", 1));
    m.put("session logical reads", new Stat("oracle_logical_reads", "1", 1));
    m.put("physical reads", new Stat("oracle_physical_reads", "1", 1));
    m.put("physical writes", new Stat("oracle_physical_writes", "1", 1));
    m.put("physical read total bytes", new Stat("oracle_physical_read_bytes", "bytes", 1));
    m.put("physical write total bytes", new Stat("oracle_physical_write_bytes", "bytes", 1));
    m.put("execute count", new Stat("oracle_executions", "1", 1));
    m.put("parse count (total)", new Stat("oracle_parses", "1", 1));
    m.put("parse count (hard)", new Stat("oracle_hard_parses", "1", 1));
    m.put("parse count (failures)", new Stat("oracle_parse_failures", "1", 1));
    m.put("user calls", new Stat("oracle_user_calls", "1", 1));
    m.put("redo size", new Stat("oracle_redo_bytes", "bytes", 1));
    m.put("redo log space requests", new Stat("oracle_redo_log_space_requests", "1", 1));
    m.put("sorts (disk)", new Stat("oracle_disk_sorts", "1", 1));
    m.put("sorts (memory)", new Stat("oracle_memory_sorts", "1", 1));
    m.put("table scans (long tables)", new Stat("oracle_long_table_scans", "1", 1));
    m.put("CPU used by this session", new Stat("oracle_cpu_time_ms", "ms", 10));
    m.put("DB time", new Stat("oracle_db_time_ms", "ms", 10));
    m.put("enqueue deadlocks", new Stat("oracle_enqueue_deadlocks", "1", 1));
    m.put("enqueue waits", new Stat("oracle_enqueue_waits", "1", 1));
    m.put("logons cumulative", new Stat("oracle_logons", "1", 1));
    m.put("bytes sent via SQL*Net to client", new Stat("oracle_network_sent_bytes", "bytes", 1));
    m.put(
        "bytes received via SQL*Net from client",
        new Stat("oracle_network_received_bytes", "bytes", 1));
    m.put("leaf node splits", new Stat("oracle_leaf_node_splits", "1", 1));
    return Map.copyOf(m);
  }

  /** A new item on {@code shared}. */
  public OracleMetricsItem(OracleShared shared) {
    super(shared);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(15);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(10);
  }

  @Override
  List<String> views() {
    return List.of("V$SYSSTAT", "V$INSTANCE", "V$DATABASE");
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    OracleProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    OracleTargetState st = shared.state(context.target());
    SqlSession sql = metered(context);
    CounterDeltas counters = st.counters;
    Points points = new Points(context.target().entityId(), context.clock().instant(), counters);
    List<String> failed = new ArrayList<>();
    List<String> skippedGroups = new ArrayList<>();
    Map<String, String> facts = new LinkedHashMap<>();

    group("sysstat", failed, () -> sysstat(sql, points, counters));
    group("instance", failed, () -> instance(sql, probe, points, skippedGroups, facts));
    run(probe, "waits", "V$SYSTEM_WAIT_CLASS", failed, skippedGroups, () -> waits(sql, points));
    run(
        probe,
        "limits",
        "V$RESOURCE_LIMIT",
        failed,
        skippedGroups,
        () -> limits(sql, points, probe.canRead("V$SESSION") && probe.canRead("V$PARAMETER")));
    run(probe, "sessions", "V$SESSION", failed, skippedGroups, () -> sessions(sql, points));
    run(
        probe,
        "tablespaces",
        "DBA_TABLESPACE_USAGE_METRICS",
        failed,
        skippedGroups,
        () -> tablespaces(sql, points));
    String role = probe.role();
    if (role != null && role.contains("STANDBY")) {
      run(
          probe,
          "dataguard",
          "V$DATAGUARD_STATS",
          failed,
          skippedGroups,
          () -> dataguard(sql, points));
    }
    counters.endPoll();

    WriteResult written = context.metrics().write(points.list());
    facts.put("points", Integer.toString(points.size()));
    facts.put("accepted", Integer.toString(written.accepted()));
    if (written.droppedByCap() > 0) {
      facts.put("dropped_by_cap", Integer.toString(written.droppedByCap()));
    }
    if (!skippedGroups.isEmpty()) {
      facts.put("skipped_groups", String.join(",", skippedGroups));
    }
    if (!failed.isEmpty()) {
      facts.put("failed_groups", String.join(",", failed));
      return ItemResult.warning(
          Reasons.METRICS_PARTIAL,
          Reasons.hint(Reasons.METRICS_PARTIAL),
          "failed groups: " + String.join(", ", failed),
          facts);
    }
    return ItemResult.ok(facts);
  }

  @FunctionalInterface
  private interface Group {
    void run() throws SQLException;
  }

  private static void group(String name, List<String> failed, Group g) {
    try {
      g.run();
    } catch (SQLException e) {
      failed.add(name);
    }
  }

  private static void run(
      OracleProbe probe,
      String name,
      String view,
      List<String> failed,
      List<String> skipped,
      Group g) {
    if (!probe.canRead(view)) {
      skipped.add(name);
      return;
    }
    group(name, failed, g);
  }

  private static void sysstat(SqlSession sql, Points points, CounterDeltas counters)
      throws SQLException {
    Map<String, Double> values = new HashMap<>();
    for (Object[] r :
        sql.query(OracleSql.SYSSTAT, 100, x -> new Object[] {x.getString(1), x.getDouble(2)})) {
      if (r[0] != null) {
        values.put((String) r[0], (Double) r[1]);
      }
    }
    for (Map.Entry<String, Double> e : values.entrySet()) {
      Stat s = STATS.get(e.getKey());
      if (s != null) {
        points.counter(s.metric, s.unit, e.getValue() * s.scale);
      }
    }
    Double deadlocks = values.get("enqueue deadlocks");
    points.counter("db_deadlocks", "1", deadlocks);
    // The buffer cache hit ratio of the interval, from the increases of its three statistics.
    Double physical = increase(counters, "#hit:physical", values.get("physical reads cache"));
    Double consistent =
        increase(counters, "#hit:consistent", values.get("consistent gets from cache"));
    Double block = increase(counters, "#hit:block", values.get("db block gets from cache"));
    points.gauge("oracle_buffer_cache_hit_ratio", "percent", hitRatio(physical, consistent, block));
  }

  private static @Nullable Double increase(
      CounterDeltas counters, String key, @Nullable Double value) {
    return value == null ? null : counters.increase(key, value);
  }

  /** The hit ratio in percent of an interval, or null without gets. */
  static @Nullable Double hitRatio(
      @Nullable Double physicalReads, @Nullable Double consistentGets, @Nullable Double blockGets) {
    if (physicalReads == null || consistentGets == null || blockGets == null) {
      return null;
    }
    double gets = consistentGets + blockGets;
    if (gets <= 0) {
      return null;
    }
    return Math.max(0.0, Math.min(100.0, 100.0 * (1.0 - physicalReads / gets)));
  }

  private static void instance(
      SqlSession sql,
      OracleProbe probe,
      Points points,
      List<String> skipped,
      Map<String, String> facts)
      throws SQLException {
    List<Object[]> rows =
        sql.query(
            OracleSql.INSTANCE,
            1,
            r -> new Object[] {r.getLong(1), r.getString(2), r.getString(3), r.getString(4)});
    if (!rows.isEmpty()) {
      Object[] i = rows.get(0);
      points.gauge("oracle_uptime_seconds", "s", (Long) i[0]);
      points.gauge("oracle_instance_open", "1", "OPEN".equals(i[1]) ? 1 : 0);
      String openMode = (String) i[3];
      points.gauge(
          "oracle_database_read_write",
          "1",
          openMode != null && openMode.startsWith("READ WRITE") ? 1 : 0);
      String role = dbRole((String) i[2]);
      if (role != null) {
        facts.put("db_role", role);
      }
    }
    if (probe.canRead("V$SGA") && probe.canRead("V$PGASTAT")) {
      List<Object[]> memory =
          sql.query(
              OracleSql.MEMORY,
              1,
              r -> new Object[] {Cols.doubleOrNull(r, 1), Cols.doubleOrNull(r, 2)});
      if (!memory.isEmpty()) {
        points.gauge("oracle_sga_bytes", "bytes", (Double) memory.get(0)[0]);
        points.gauge("oracle_pga_allocated_bytes", "bytes", (Double) memory.get(0)[1]);
      }
    } else {
      skipped.add("memory");
    }
  }

  /**
   * The fact {@code db_role}: {@code V$DATABASE.DATABASE_ROLE} in lower case with underscores
   * ({@code primary}, {@code physical_standby}, {@code logical_standby}, {@code snapshot_standby},
   * {@code far_sync}), or null when it is not known.
   */
  static @Nullable String dbRole(@Nullable String databaseRole) {
    if (databaseRole == null || databaseRole.isBlank()) {
      return null;
    }
    return databaseRole.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", "_");
  }

  private static void waits(SqlSession sql, Points points) throws SQLException {
    for (Object[] r :
        sql.query(
            OracleSql.WAIT_CLASSES,
            50,
            x -> new Object[] {x.getString(1), x.getDouble(2), x.getDouble(3)})) {
      String waitClass = (String) r[0];
      if (waitClass == null || OracleWaitGroups.idle(waitClass)) {
        continue;
      }
      String label = waitClass.toLowerCase(Locale.ROOT).replace(' ', '_').replace("/", "");
      points.counter("oracle_waits", "1", (Double) r[1], "wait_class", label);
      points.counter("oracle_wait_time_ms", "ms", ((Double) r[2]) * 10, "wait_class", label);
    }
  }

  /**
   * Sessions, processes and transactions against their limits; in a pluggable database, which shows
   * no {@code V$RESOURCE_LIMIT} rows, the sessions of the container against its {@code SESSIONS}
   * parameter when {@code byParameter}.
   */
  private static void limits(SqlSession sql, Points points, boolean byParameter)
      throws SQLException {
    boolean sessions = false;
    for (Object[] r :
        sql.query(
            OracleSql.RESOURCE_LIMITS,
            10,
            x -> new Object[] {x.getString(1), x.getLong(2), x.getLong(3), x.getString(4)})) {
      String name = (String) r[0];
      if (name == null) {
        continue;
      }
      Long limit = limit((String) r[3]);
      String metric = "oracle_" + name.strip().toLowerCase(Locale.ROOT);
      points.gauge(metric, "1", (Long) r[1]);
      points.gauge(metric + "_max_used", "1", (Long) r[2]);
      points.gauge(metric + "_limit", "1", limit);
      if (name.strip().equals("sessions")) {
        sessions = true;
        connections(points, (Long) r[1], limit);
      }
    }
    if (!sessions && byParameter) {
      for (Object[] r :
          sql.query(
              OracleSql.SESSIONS_AND_PARAMETER,
              1,
              x -> new Object[] {x.getLong(1), x.getString(2)})) {
        Long limit = limit((String) r[1]);
        points.gauge("oracle_sessions", "1", (Long) r[0]);
        points.gauge("oracle_sessions_limit", "1", limit);
        connections(points, (Long) r[0], limit);
      }
    }
  }

  private static void connections(Points points, @Nullable Long used, @Nullable Long limit) {
    points.gauge("db_connections_used", "1", used);
    points.gauge("db_connections_max", "1", limit);
    if (used != null && limit != null && limit > 0) {
      points.gauge("db_connection_usage", "1", used.doubleValue() / limit);
    }
  }

  /** A {@code LIMIT_VALUE} as a number, null for {@code UNLIMITED}. */
  static @Nullable Long limit(@Nullable String value) {
    if (value == null) {
      return null;
    }
    try {
      return Long.parseLong(value.strip());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static void sessions(SqlSession sql, Points points) throws SQLException {
    List<long[]> rows =
        sql.query(
            OracleSql.SESSION_COUNTS,
            1,
            r -> new long[] {r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)});
    if (rows.isEmpty()) {
      return;
    }
    long[] s = rows.get(0);
    points.gauge("oracle_user_sessions", "1", s[0]);
    points.gauge("oracle_active_sessions", "1", s[1]);
    points.gauge("oracle_blocked_sessions", "1", s[2]);
    points.gauge("oracle_idle_in_transaction_sessions", "1", s[3]);
  }

  private static void tablespaces(SqlSession sql, Points points) throws SQLException {
    for (Object[] r :
        sql.query(
            OracleSql.TABLESPACES,
            50,
            x ->
                new Object[] {
                  x.getString(1),
                  Cols.doubleOrNull(x, 2),
                  Cols.doubleOrNull(x, 3),
                  Cols.doubleOrNull(x, 4),
                  x.getString(5)
                })) {
      String ts = (String) r[0];
      if (ts == null) {
        continue;
      }
      String contents = r[4] == null ? "permanent" : ((String) r[4]).toLowerCase(Locale.ROOT);
      points.gauge(
          "oracle_tablespace_used_bytes",
          "bytes",
          (Double) r[1],
          "tablespace",
          ts,
          "contents",
          contents);
      points.gauge(
          "oracle_tablespace_size_bytes",
          "bytes",
          (Double) r[2],
          "tablespace",
          ts,
          "contents",
          contents);
      points.gauge(
          "oracle_tablespace_used_percent",
          "percent",
          (Double) r[3],
          "tablespace",
          ts,
          "contents",
          contents);
    }
  }

  private static void dataguard(SqlSession sql, Points points) throws SQLException {
    for (String[] r :
        sql.query(OracleSql.DATAGUARD, 10, x -> new String[] {x.getString(1), x.getString(2)})) {
      Double seconds = intervalSeconds(r[1]);
      if ("transport lag".equals(r[0])) {
        points.gauge("oracle_dataguard_transport_lag_seconds", "s", seconds);
      } else if ("apply lag".equals(r[0])) {
        points.gauge("oracle_dataguard_apply_lag_seconds", "s", seconds);
        points.gauge("db_replication_lag_seconds", "s", seconds);
      }
    }
  }

  /** An interval text of {@code V$DATAGUARD_STATS} ({@code +00 00:00:05}) in seconds, or null. */
  static @Nullable Double intervalSeconds(@Nullable String value) {
    if (value == null) {
      return null;
    }
    Matcher m = INTERVAL.matcher(value.strip());
    if (!m.matches()) {
      return null;
    }
    double s =
        Long.parseLong(m.group(2)) * 86400.0
            + Long.parseLong(m.group(3)) * 3600.0
            + Long.parseLong(m.group(4)) * 60.0
            + Long.parseLong(m.group(5));
    if (m.group(6) != null) {
      s += Double.parseDouble("0." + m.group(6));
    }
    return "-".equals(m.group(1)) ? -s : s;
  }
}
