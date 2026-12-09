/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.CounterDeltas;
import io.argos.server.integrations.collectors.Points;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink.WriteResult;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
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
 * {@code mysql_metrics} (docs/21 sections 2 and 3.1, "상태 메트릭"): the server's state every 15 seconds
 * as generic metrics ({@code mysql_*}, counters as increases), plus the common gauges the DB list
 * and the alert templates read ({@code db_connections_used}, {@code db_connections_max}, {@code
 * db_replication_lag_seconds}) and the common counter {@code db_deadlocks}.
 *
 * <p>Groups (a failed group is noted, the others go on): {@code SHOW GLOBAL STATUS} and {@code SHOW
 * GLOBAL VARIABLES} (no privilege), {@code information_schema.INNODB_METRICS} (PROCESS: deadlocks,
 * lock timeouts, history list length), the replica status (REPLICATION CLIENT; one series per
 * channel), and on Aurora MySQL the instance's replica lag ({@code
 * information_schema.REPLICA_HOST_STATUS}).
 *
 * <p>The fact {@code db_role}: on Aurora MySQL {@code writer} or {@code reader} (the row of {@code
 * REPLICA_HOST_STATUS} for {@code @@aurora_server_id}; the writer's session is {@code
 * MASTER_SESSION_ID}); elsewhere {@code replica} when the replica status has a row and {@code
 * primary} when it has none. Without REPLICATION CLIENT (or when the read fails) there is no fact.
 *
 * <p>Deadlocks ({@code db_deadlocks}) by version: MySQL 8.0+ counts every deadlock in {@code
 * lock_deadlocks}. MySQL 5.6 and 5.7 leave out the deadlocks whose victim is the transaction that
 * closed the cycle (the usual case), so there a new "LATEST DETECTED DEADLOCK" time in {@code SHOW
 * ENGINE INNODB STATUS} also counts one ({@link DeadlockCount}; only that time line is read, the
 * rest of the output, with the statements of the transactions, is dropped at once). MariaDB counts
 * every deadlock in the {@code Innodb_deadlocks} status variable (its {@code INNODB_METRICS} has no
 * {@code STATUS} column; the history list length is {@code Innodb_history_list_length}).
 */
final class MysqlMetricsItem extends MysqlItem {

  /** The item id. */
  static final String ID = "mysql_metrics";

  static final FixedSql STATUS =
      FixedSql.of(
          "SHOW GLOBAL STATUS WHERE Variable_name IN ('Aborted_clients', 'Aborted_connects',"
              + " 'Bytes_received', 'Bytes_sent', 'Com_commit', 'Com_delete', 'Com_insert',"
              + " 'Com_replace', 'Com_rollback', 'Com_select', 'Com_update', 'Connections',"
              + " 'Created_tmp_disk_tables', 'Created_tmp_tables', 'Innodb_buffer_pool_pages_dirty',"
              + " 'Innodb_buffer_pool_pages_free', 'Innodb_buffer_pool_pages_total',"
              + " 'Innodb_buffer_pool_read_requests', 'Innodb_buffer_pool_reads',"
              + " 'Innodb_buffer_pool_wait_free', 'Innodb_data_fsyncs', 'Innodb_data_read',"
              + " 'Innodb_data_reads', 'Innodb_data_writes', 'Innodb_data_written', 'Innodb_log_waits',"
              + " 'Innodb_os_log_written', 'Innodb_row_lock_current_waits', 'Innodb_row_lock_time',"
              + " 'Innodb_row_lock_waits', 'Innodb_rows_deleted', 'Innodb_rows_inserted',"
              + " 'Innodb_rows_read', 'Innodb_rows_updated', 'Max_used_connections', 'Open_tables',"
              + " 'Opened_tables', 'Performance_schema_digest_lost', 'Prepared_stmt_count',"
              + " 'Queries', 'Questions', 'Select_full_join', 'Select_scan', 'Slow_queries',"
              + " 'Sort_merge_passes', 'Table_locks_waited', 'Threads_connected',"
              + " 'Threads_created', 'Threads_running', 'Uptime', 'Innodb_deadlocks',"
              + " 'Innodb_history_list_length')");

  static final FixedSql VARIABLES =
      FixedSql.of(
          "SHOW GLOBAL VARIABLES WHERE Variable_name IN ('max_connections',"
              + " 'innodb_buffer_pool_size', 'innodb_page_size', 'read_only', 'super_read_only')");

  static final FixedSql INNODB_METRICS =
      FixedSql.of(
          "SELECT NAME, COUNT, STATUS FROM information_schema.INNODB_METRICS WHERE NAME IN"
              + " ('lock_deadlocks', 'lock_timeouts', 'trx_rseg_history_len')");

  /**
   * InnoDB's monitor output, read on MySQL before 8.0 for the time of the latest deadlock only
   * ({@link #latestDeadlock}).
   */
  static final FixedSql INNODB_STATUS = FixedSql.of("SHOW ENGINE INNODB STATUS");

  /** The first line of the latest deadlock: its time and the detecting thread. */
  private static final Pattern LATEST_DEADLOCK =
      Pattern.compile(
          "\\nLATEST DETECTED DEADLOCK\\n-+\\n"
              + "(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}[ 0-9a-fA-Fx]{0,24})");

  /** The instance's own row of the Aurora cluster: replica lag and session (the writer's). */
  static final FixedSql AURORA_LAG =
      FixedSql.of(
          "SELECT REPLICA_LAG_IN_MILLISECONDS, SESSION_ID FROM"
              + " information_schema.REPLICA_HOST_STATUS WHERE SERVER_ID = @@aurora_server_id");

  /** The {@code SESSION_ID} of the Aurora writer in {@code REPLICA_HOST_STATUS}. */
  static final String AURORA_WRITER_SESSION = "MASTER_SESSION_ID";

  /** Status counters: variable, metric, unit, label key and value (or null). */
  private static final String[][] COUNTERS = {
    {"Aborted_clients", "mysql_aborted_clients", "1", null, null},
    {"Aborted_connects", "mysql_aborted_connects", "1", null, null},
    {"Bytes_received", "mysql_bytes_received", "bytes", null, null},
    {"Bytes_sent", "mysql_bytes_sent", "bytes", null, null},
    {"Com_select", "mysql_commands", "1", "command", "select"},
    {"Com_insert", "mysql_commands", "1", "command", "insert"},
    {"Com_update", "mysql_commands", "1", "command", "update"},
    {"Com_delete", "mysql_commands", "1", "command", "delete"},
    {"Com_replace", "mysql_commands", "1", "command", "replace"},
    {"Com_commit", "mysql_commands", "1", "command", "commit"},
    {"Com_rollback", "mysql_commands", "1", "command", "rollback"},
    {"Connections", "mysql_connections", "1", null, null},
    {"Created_tmp_disk_tables", "mysql_created_tmp_disk_tables", "1", null, null},
    {"Created_tmp_tables", "mysql_created_tmp_tables", "1", null, null},
    {"Innodb_buffer_pool_read_requests", "mysql_innodb_buffer_pool_read_requests", "1", null, null},
    {"Innodb_buffer_pool_reads", "mysql_innodb_buffer_pool_reads", "1", null, null},
    {"Innodb_buffer_pool_wait_free", "mysql_innodb_buffer_pool_wait_free", "1", null, null},
    {"Innodb_data_fsyncs", "mysql_innodb_data_fsyncs", "1", null, null},
    {"Innodb_data_read", "mysql_innodb_data_read_bytes", "bytes", null, null},
    {"Innodb_data_reads", "mysql_innodb_data_reads", "1", null, null},
    {"Innodb_data_writes", "mysql_innodb_data_writes", "1", null, null},
    {"Innodb_data_written", "mysql_innodb_data_written_bytes", "bytes", null, null},
    {"Innodb_log_waits", "mysql_innodb_log_waits", "1", null, null},
    {"Innodb_os_log_written", "mysql_innodb_os_log_written_bytes", "bytes", null, null},
    {"Innodb_row_lock_time", "mysql_innodb_row_lock_time_ms", "ms", null, null},
    {"Innodb_row_lock_waits", "mysql_innodb_row_lock_waits", "1", null, null},
    {"Innodb_rows_read", "mysql_innodb_rows", "1", "operation", "read"},
    {"Innodb_rows_inserted", "mysql_innodb_rows", "1", "operation", "inserted"},
    {"Innodb_rows_updated", "mysql_innodb_rows", "1", "operation", "updated"},
    {"Innodb_rows_deleted", "mysql_innodb_rows", "1", "operation", "deleted"},
    {"Opened_tables", "mysql_opened_tables", "1", null, null},
    {"Performance_schema_digest_lost", "mysql_performance_schema_digest_lost", "1", null, null},
    {"Queries", "mysql_queries", "1", null, null},
    {"Questions", "mysql_questions", "1", null, null},
    {"Select_full_join", "mysql_select_full_join", "1", null, null},
    {"Select_scan", "mysql_select_scan", "1", null, null},
    {"Slow_queries", "mysql_slow_queries", "1", null, null},
    {"Sort_merge_passes", "mysql_sort_merge_passes", "1", null, null},
    {"Table_locks_waited", "mysql_table_locks_waited", "1", null, null},
    {"Threads_created", "mysql_threads_created", "1", null, null},
  };

  /** Status gauges: variable, metric, unit. */
  private static final String[][] GAUGES = {
    {"Innodb_buffer_pool_pages_dirty", "mysql_innodb_buffer_pool_pages_dirty", "1"},
    {"Innodb_buffer_pool_pages_free", "mysql_innodb_buffer_pool_pages_free", "1"},
    {"Innodb_buffer_pool_pages_total", "mysql_innodb_buffer_pool_pages_total", "1"},
    {"Innodb_row_lock_current_waits", "mysql_innodb_row_lock_current_waits", "1"},
    {"Max_used_connections", "mysql_max_used_connections", "1"},
    {"Open_tables", "mysql_open_tables", "1"},
    {"Prepared_stmt_count", "mysql_prepared_stmt_count", "1"},
    {"Threads_connected", "mysql_threads_connected", "1"},
    {"Threads_running", "mysql_threads_running", "1"},
    {"Uptime", "mysql_uptime_seconds", "s"},
  };

  MysqlMetricsItem(MysqlTargets targets) {
    super(targets);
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
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  Capability capability(MysqlProbe probe) {
    if (!probe.process()) {
      return Capability.degraded(Reasons.MYSQL_PROCESS_MISSING, MysqlHints.process(probe));
    }
    if (!probe.replicationClient()) {
      return Capability.degraded(Reasons.PRIVILEGE_MISSING, MysqlHints.replication(probe));
    }
    return Capability.available();
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, MysqlProbe probe, MysqlTargets.State state)
      throws SQLException {
    Instant at = context.clock().instant();
    CounterDeltas counters = state.counters;
    Points points = new Points(context.target().entityId(), at, counters);
    List<String> failed = new ArrayList<>();
    Map<String, String> facts = new LinkedHashMap<>();

    MysqlVersion version = probe.version();
    group("status", failed, () -> status(sql, points, version.mariadb()));
    group("variables", failed, () -> variables(sql, points));
    if (probe.process() && !version.mariadb()) {
      Innodb read = new Innodb();
      group("innodb", failed, () -> innodb(sql, points, version.mysql80(), read));
      if (!version.mysql80()) {
        group("innodb_status", failed, () -> read.latestDeadlock(sql));
        Long total = state.deadlocks.add(read.lockDeadlocks, read.stampRead, read.stamp);
        if (total != null) {
          points.counter("db_deadlocks", "1", total.doubleValue());
        }
      }
    }
    if (probe.replicationClient()) {
      group("replica", failed, () -> replica(sql, probe, points, facts));
    }
    if (probe.version().isAurora()) {
      group("aurora", failed, () -> aurora(sql, points, facts));
    }
    // The alert templates watch one metric: the share of the connection limit in use (0 to 1).
    Double used = value(points, "db_connections_used");
    Double max = value(points, "db_connections_max");
    if (used != null && max != null && max > 0) {
      points.gauge("db_connection_usage", "1", used / max);
    }
    counters.endPoll();

    WriteResult written = context.metrics().write(points.list());
    facts.put("points", Integer.toString(points.size()));
    facts.put("accepted", Integer.toString(written.accepted()));
    if (written.droppedByCap() > 0) {
      facts.put("dropped_by_cap", Integer.toString(written.droppedByCap()));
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

  private static @Nullable Double value(Points points, String name) {
    for (MetricPoint p : points.list()) {
      if (p.name().equals(name)) {
        return p.value();
      }
    }
    return null;
  }

  private static void status(SqlSession sql, Points points, boolean mariadb) throws SQLException {
    Map<String, Double> v = values(sql, STATUS);
    if (mariadb) {
      Double deadlocks = v.get("innodb_deadlocks");
      points.counter("mysql_innodb_deadlocks", "1", deadlocks);
      points.counter("db_deadlocks", "1", deadlocks);
      points.gauge("mysql_innodb_history_list_length", "1", v.get("innodb_history_list_length"));
    }
    for (String[] c : COUNTERS) {
      Double value = v.get(c[0].toLowerCase(Locale.ROOT));
      if (c[3] == null) {
        points.counter(c[1], c[2], value);
      } else {
        points.counter(c[1], c[2], value, c[3], c[4]);
      }
    }
    for (String[] g : GAUGES) {
      points.gauge(g[1], g[2], v.get(g[0].toLowerCase(Locale.ROOT)));
    }
    points.gauge("db_connections_used", "1", v.get("threads_connected"));
    Double total = v.get("innodb_buffer_pool_pages_total");
    Double free = v.get("innodb_buffer_pool_pages_free");
    if (total != null && free != null && total > 0) {
      points.gauge(
          "mysql_innodb_buffer_pool_usage_percent", "percent", 100.0 * (total - free) / total);
    }
    // The buffer pool hit ratio of a window comes from the increases of
    // mysql_innodb_buffer_pool_read_requests and mysql_innodb_buffer_pool_reads (a ratio of the
    // cumulative values would describe the time since the start).
  }

  private static void variables(SqlSession sql, Points points) throws SQLException {
    Map<String, String> v = new HashMap<>();
    for (String[] row :
        sql.query(VARIABLES, 16, r -> new String[] {r.getString(1), r.getString(2)})) {
      if (row[0] != null) {
        v.put(row[0].toLowerCase(Locale.ROOT), row[1]);
      }
    }
    points.gauge("db_connections_max", "1", number(v.get("max_connections")));
    points.gauge("mysql_max_connections", "1", number(v.get("max_connections")));
    points.gauge(
        "mysql_innodb_buffer_pool_size_bytes", "bytes", number(v.get("innodb_buffer_pool_size")));
    String ro = v.get("read_only");
    if (ro != null) {
      points.gauge("mysql_read_only", "1", on(ro) || on(v.get("super_read_only")) ? 1 : 0);
    }
  }

  private static void innodb(SqlSession sql, Points points, boolean mysql80, Innodb read)
      throws SQLException {
    for (Object[] row :
        sql.query(
            INNODB_METRICS,
            16,
            r -> new Object[] {r.getString(1), r.getDouble(2), r.getString(3)})) {
      String name = (String) row[0];
      double count = (Double) row[1];
      boolean enabled = "enabled".equalsIgnoreCase((String) row[2]);
      if (name == null || !enabled) {
        continue;
      }
      switch (name) {
        case "lock_deadlocks" -> {
          points.counter("mysql_innodb_deadlocks", "1", count);
          if (mysql80) {
            points.counter("db_deadlocks", "1", count);
          } else {
            read.lockDeadlocks = count;
          }
        }
        case "lock_timeouts" -> points.counter("mysql_innodb_lock_timeouts", "1", count);
        case "trx_rseg_history_len" -> points.gauge("mysql_innodb_history_list_length", "1", count);
        default -> {}
      }
    }
  }

  private static void replica(
      SqlSession sql, MysqlProbe probe, Points points, Map<String, String> facts)
      throws SQLException {
    List<Map<String, String>> rows =
        sql.query(
            probe.version().replicaStatus() ? MysqlProbe.REPLICA_STATUS : MysqlProbe.SLAVE_STATUS,
            64,
            MysqlMetricsItem::columns);
    boolean aurora = probe.version().isAurora();
    if (rows.isEmpty()) {
      facts.put("replica", "false");
      if (!aurora) {
        facts.put("db_role", "primary");
      }
      return;
    }
    facts.put("replica", "true");
    if (!aurora) {
      facts.put("db_role", "replica");
    }
    Double worst = null;
    boolean stopped = false;
    for (Map<String, String> r : rows) {
      String channel = first(r, "channel_name");
      String lagText = first(r, "seconds_behind_source", "seconds_behind_master");
      Double lag = number(lagText);
      boolean io = "yes".equalsIgnoreCase(first(r, "replica_io_running", "slave_io_running"));
      boolean sqlRunning =
          "yes".equalsIgnoreCase(first(r, "replica_sql_running", "slave_sql_running"));
      // The default channel is named '' (8.0) or has no name (5.6, 5.7): no label.
      String ch = channel == null || channel.isBlank() ? null : channel;
      points.gauge("mysql_replica_lag_seconds", "s", lag, "channel", ch);
      points.gauge("mysql_replica_io_running", "1", io ? 1 : 0, "channel", ch);
      points.gauge("mysql_replica_sql_running", "1", sqlRunning ? 1 : 0, "channel", ch);
      if (!io || !sqlRunning) {
        stopped = true;
      }
      if (lag != null && (worst == null || lag > worst)) {
        worst = lag;
      }
    }
    // NULL Seconds_Behind_Source (a stopped thread) has no lag value: the running gauges say it.
    points.gauge("db_replication_lag_seconds", "s", worst);
    if (stopped) {
      facts.put("replication_stopped", "true");
    }
  }

  private static void aurora(SqlSession sql, Points points, Map<String, String> facts)
      throws SQLException {
    List<Object[]> rows =
        sql.query(AURORA_LAG, 1, r -> new Object[] {Cols.doubleOrNull(r, 1), r.getString(2)});
    if (rows.isEmpty()) {
      return;
    }
    Double lag = (Double) rows.get(0)[0];
    if (lag != null) {
      points.gauge("db_replication_lag_seconds", "s", lag / 1000.0);
      points.gauge("mysql_aurora_replica_lag_seconds", "s", lag / 1000.0);
    }
    facts.put("db_role", auroraRole((String) rows.get(0)[1]));
  }

  /** {@code writer} for the writer's session id, else {@code reader}. */
  static String auroraRole(@Nullable String sessionId) {
    return sessionId != null && AURORA_WRITER_SESSION.equalsIgnoreCase(sessionId.strip())
        ? "writer"
        : "reader";
  }

  /** All columns of a row by lower-case label (the replica status has 50 to 60). */
  static Map<String, String> columns(ResultSet rs) throws SQLException {
    ResultSetMetaData md = rs.getMetaData();
    Map<String, String> out = new HashMap<>();
    for (int i = 1; i <= md.getColumnCount(); i++) {
      out.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getString(i));
    }
    return out;
  }

  private static @Nullable String first(Map<String, String> row, String... names) {
    for (String n : names) {
      if (row.containsKey(n)) {
        return row.get(n);
      }
    }
    return null;
  }

  private static Map<String, Double> values(SqlSession sql, FixedSql statement)
      throws SQLException {
    Map<String, Double> out = new HashMap<>();
    for (String[] row :
        sql.query(statement, 256, r -> new String[] {r.getString(1), r.getString(2)})) {
      Double n = number(row[1]);
      if (row[0] != null && n != null) {
        out.put(row[0].toLowerCase(Locale.ROOT), n);
      }
    }
    return out;
  }

  static @Nullable Double number(@Nullable String s) {
    if (s == null || s.isBlank()) {
      return null;
    }
    try {
      return Double.parseDouble(s.strip());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static boolean on(@Nullable String s) {
    return s != null && ("ON".equalsIgnoreCase(s.strip()) || "1".equals(s.strip()));
  }

  /**
   * The time line of the latest deadlock in {@code SHOW ENGINE INNODB STATUS} ({@code 2026-12-08
   * 10:11:12 0x7f3a...}), or "" when the output has none (no deadlock since the start). Nothing
   * else of the output is kept.
   */
  static String latestDeadlock(@Nullable String innodbStatus) {
    if (innodbStatus == null) {
      return "";
    }
    Matcher m = LATEST_DEADLOCK.matcher(innodbStatus);
    return m.find() ? m.group(1).strip() : "";
  }

  /** What the InnoDB groups of one poll read (MySQL before 8.0 counts deadlocks from both). */
  private static final class Innodb {
    @Nullable Double lockDeadlocks;
    boolean stampRead;
    @Nullable String stamp;

    void latestDeadlock(SqlSession sql) throws SQLException {
      List<String> rows =
          sql.query(INNODB_STATUS, 1, r -> MysqlMetricsItem.latestDeadlock(r.getString(3)));
      stamp = rows.isEmpty() || rows.get(0).isEmpty() ? null : rows.get(0);
      stampRead = true;
    }
  }

  /**
   * The deadlocks of a MySQL 5.6 or 5.7 server as a cumulative count of Argos (per target, new on a
   * version change). Per poll it adds the increase of {@code lock_deadlocks}, or one when that is
   * zero but the latest deadlock's time changed: the server's counter misses the deadlocks whose
   * victim closed the cycle, and the monitor output shows only the latest deadlock, so the count is
   * a lower bound when several deadlocks of the missed kind fall into one poll.
   */
  static final class DeadlockCount {
    private long total;
    private @Nullable Double lastCount;
    private @Nullable String lastStamp;
    private boolean stampSeen;

    /**
     * Adds a poll.
     *
     * @param count {@code lock_deadlocks} (null when disabled or not read)
     * @param stampRead whether the monitor output was read
     * @param stamp the latest deadlock's time line (null when there was none)
     * @return the cumulative count, or null when neither source was read
     */
    synchronized @Nullable Long add(
        @Nullable Double count, boolean stampRead, @Nullable String stamp) {
      long byCounter = 0;
      if (count != null) {
        if (lastCount != null && count >= lastCount) {
          byCounter = Math.round(count - lastCount);
        }
        lastCount = count;
      }
      boolean newDeadlock = false;
      if (stampRead) {
        newDeadlock = stampSeen && stamp != null && !stamp.equals(lastStamp);
        lastStamp = stamp;
        stampSeen = true;
      }
      if (count == null && !stampRead) {
        return null;
      }
      total += Math.max(byCounter, newDeadlock ? 1 : 0);
      return total;
    }
  }

  /** A metric group: a failure is noted, the others go on. */
  private static void group(String name, List<String> failed, Group g) throws SQLException {
    try {
      g.run();
    } catch (SQLException e) {
      MysqlProbe.rethrowBroken(e);
      failed.add(name);
    }
  }

  @FunctionalInterface
  private interface Group {
    void run() throws SQLException;
  }
}
