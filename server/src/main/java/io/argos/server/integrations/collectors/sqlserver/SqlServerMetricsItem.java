/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.CounterDeltas;
import io.argos.server.integrations.collectors.Points;
import io.argos.server.integrations.collectors.sqlserver.SqlServerShared.SqlServerTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.metricstore.api.MetricSink.WriteResult;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * The SQL Server item {@value #ID} (docs/21 section 2, "DB 상태 메트릭"): generic metrics {@code
 * sqlserver_*} of the instance every 15 seconds, in groups that fail on their own (a failed group
 * is named in the {@code metrics_partial} warning, the others are kept).
 *
 * <ul>
 *   <li>{@code counters}: performance counters ({@code sys.dm_os_performance_counters}) of batch
 *       requests, compilations, connections, blocked processes, buffer cache, page life expectancy,
 *       locks and deadlocks, memory, access methods, transactions and log per database, the version
 *       store and tempdb.
 *   <li>{@code instance}: the connection limit, uptime, CPUs and memory.
 *   <li>{@code databases}: the state of each database (no server state needed).
 *   <li>{@code replication}: whether each replicated database (published, merge published or the
 *       distribution database) keeps its log until a backup ({@code
 *       sqlserver_database_sync_with_backup}); other databases have no such series.
 *   <li>{@code backups}: the age of the newest full, differential and log backup per database
 *       ({@code msdb.dbo.backupset}, when the login may read it).
 *   <li>{@code availability}: Always On (2012 and later, when enabled) per availability group,
 *       replica and database: synchronization state and health, log send and redo queues and rates
 *       and (2016 and later) the secondary lag ({@code sqlserver_ao_*}); per group its
 *       synchronization health ({@code sqlserver_ao_ag_sync_health}) and per replica whether it is
 *       the primary ({@code sqlserver_ao_is_primary_replica}); the fact {@code db_role} is the role
 *       of the local replicas ({@code primary}, {@code secondary}, {@code resolving}, or {@code
 *       mixed} when the local replicas of several groups differ), absent without Always On.
 *   <li>{@code waits}: cumulative wait time per wait group (benign waits left out).
 *   <li>{@code file_io}: cumulative IO per database and file type (data, log).
 * </ul>
 *
 * <p>Besides the engine's names the item writes the common gauges {@code db_connections_used},
 * {@code db_connections_max}, {@code db_connection_usage} (used over max, 0 to 1, when both are
 * known), {@code db_replication_lag_seconds} (a secondary replica) and the common counter {@code
 * db_deadlocks} the DBM core's database list and alert templates read. Per-database series are kept
 * for the first {@value #MAX_DATABASES} databases (by id), the availability rows for the first
 * {@value #MAX_AVAILABILITY_ROWS}.
 */
public final class SqlServerMetricsItem extends SqlServerItem {

  /** The item id. */
  public static final String ID = "sqlserver_metrics";

  /** Databases with their own series at most. */
  static final int MAX_DATABASES = 25;

  /** Availability database rows with their own series at most. */
  static final int MAX_AVAILABILITY_ROWS = 100;

  private static final String[] STATE_NAMES = {
    "online", "restoring", "recovering", "recovery_pending", "suspect", "emergency", "offline"
  };

  /** A new item on {@code shared}. */
  public SqlServerMetricsItem(SqlServerShared shared) {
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
  Capability capability(SqlServerProbe probe) {
    if (!probe.serverState()) {
      return Capability.degraded(
          Reasons.SQLSERVER_SERVER_STATE_MISSING,
          Reasons.hint(Reasons.SQLSERVER_SERVER_STATE_MISSING) + " " + probe.serverStateGrant());
    }
    return Capability.available();
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    SqlServerProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    SqlServerTargetState st = shared.state(context.target());
    SqlSession sql = metered(context);
    Instant now = context.clock().instant();
    CounterDeltas counters = st.counters;
    Points points = new Points(context.target().entityId(), now, counters);
    List<String> failed = new ArrayList<>();
    Map<String, String> facts = new LinkedHashMap<>();

    Set<String> kept = new LinkedHashSet<>();
    try {
      databases(sql, points, kept, facts);
    } catch (SQLException e) {
      failed.add("databases");
    }
    group("replication", failed, () -> syncWithBackup(sql, points));
    if (probe.serverState()) {
      long[] connections = {-1, -1};
      group("counters", failed, () -> counters(sql, points, kept, connections));
      group("instance", failed, () -> instance(sql, points, connections));
      if (connections[0] >= 0 && connections[1] > 0) {
        points.gauge("db_connection_usage", "1", (double) connections[0] / connections[1]);
      }
      group("waits", failed, () -> waits(sql, points));
      group("file_io", failed, () -> fileIo(sql, points, kept));
      if (probe.hadr()) {
        group("availability", failed, () -> availability(sql, probe, points, facts));
        group("availability_groups", failed, () -> availabilityGroups(sql, points, facts));
      }
    }
    if (probe.msdbBackups()) {
      group("backups", failed, () -> backups(sql, points, kept));
    }
    counters.endPoll();

    WriteResult written = context.metrics().write(points.list());
    facts.put("points", Integer.toString(points.size()));
    facts.put("accepted", Integer.toString(written.accepted()));
    if (written.droppedByCap() > 0) {
      facts.put("dropped_by_cap", Integer.toString(written.droppedByCap()));
    }
    if (!probe.msdbBackups()) {
      facts.put("backups", "msdb.dbo.backupset not readable");
    }
    if (!failed.isEmpty()) {
      facts.put("failed_groups", String.join(",", failed));
      return ItemResult.warning(
          Reasons.METRICS_PARTIAL,
          Reasons.hint(Reasons.METRICS_PARTIAL),
          "failed groups: " + String.join(", ", failed),
          facts);
    }
    if (!probe.serverState()) {
      return ItemResult.warning(
          Reasons.SQLSERVER_SERVER_STATE_MISSING,
          Reasons.hint(Reasons.SQLSERVER_SERVER_STATE_MISSING) + " " + probe.serverStateGrant(),
          null,
          facts);
    }
    return ItemResult.ok(facts);
  }

  /** A metric group: a failure is noted, the others go on. */
  private static void group(String name, List<String> failed, Group g) {
    try {
      g.run();
    } catch (SQLException e) {
      failed.add(name);
    }
  }

  @FunctionalInterface
  private interface Group {
    void run() throws SQLException;
  }

  // ---------------------------------------------------------------- databases

  private static void databases(
      SqlSession sql, Points points, Set<String> kept, Map<String, String> facts)
      throws SQLException {
    record Db(String name, int state, boolean readOnly) {}
    List<Db> dbs =
        sql.query(
            SqlServerSql.DATABASE_STATES,
            1_000,
            r -> new Db(r.getString(1), r.getInt(2), r.getBoolean(3)));
    int[] byState = new int[STATE_NAMES.length];
    int other = 0;
    for (Db d : dbs) {
      if (d.name == null) {
        continue;
      }
      if (d.state >= 0 && d.state < STATE_NAMES.length) {
        byState[d.state]++;
      } else {
        other++;
      }
      if (kept.size() < MAX_DATABASES) {
        kept.add(d.name);
        points.gauge("sqlserver_database_state", "1", d.state, "db", d.name);
        points.gauge("sqlserver_database_read_only", "1", d.readOnly ? 1 : 0, "db", d.name);
      }
    }
    for (int i = 0; i < STATE_NAMES.length; i++) {
      points.gauge("sqlserver_databases", "1", byState[i], "state", STATE_NAMES[i]);
    }
    points.gauge("sqlserver_databases", "1", other, "state", "other");
    if (dbs.size() > MAX_DATABASES) {
      facts.put("databases_capped", dbs.size() + ">" + MAX_DATABASES);
    }
  }

  // ---------------------------------------------------------------- counters

  /** The performance counters; {@code connections[0]} gets the user connections. */
  private static void counters(SqlSession sql, Points points, Set<String> kept, long[] connections)
      throws SQLException {
    record Counter(String object, String counter, String instance, long value) {}
    List<Counter> rows =
        sql.query(
            SqlServerSql.PERFORMANCE_COUNTERS,
            SqlSession.MAX_ROWS,
            r ->
                new Counter(
                    nz(r.getString(1)), nz(r.getString(2)), nz(r.getString(3)), r.getLong(4)));
    Long hit = null;
    Long hitBase = null;
    for (Counter c : rows) {
      String object = c.object;
      String counter = c.counter;
      long v = c.value;
      switch (object) {
        case "SQL Statistics" -> {
          switch (counter) {
            case "Batch Requests/sec" -> points.counter("sqlserver_batch_requests", "1", v);
            case "SQL Compilations/sec" -> points.counter("sqlserver_sql_compilations", "1", v);
            case "SQL Re-Compilations/sec" ->
                points.counter("sqlserver_sql_recompilations", "1", v);
            case "Failed Auto-Params/sec" ->
                points.counter("sqlserver_failed_auto_param_attempts", "1", v);
            default -> {}
          }
        }
        case "General Statistics" -> {
          switch (counter) {
            case "User Connections" -> {
              points.gauge("sqlserver_user_connections", "1", v);
              points.gauge("db_connections_used", "1", v);
              connections[0] = v;
            }
            case "Processes blocked" -> points.gauge("sqlserver_processes_blocked", "1", v);
            case "Logins/sec" -> points.counter("sqlserver_logins", "1", v);
            default -> {}
          }
        }
        case "Buffer Manager" -> {
          switch (counter) {
            case "Buffer cache hit ratio" -> hit = v;
            case "Buffer cache hit ratio base" -> hitBase = v;
            case "Page life expectancy" ->
                points.gauge("sqlserver_page_life_expectancy_seconds", "s", v);
            case "Page reads/sec" -> points.counter("sqlserver_page_reads", "1", v);
            case "Page writes/sec" -> points.counter("sqlserver_page_writes", "1", v);
            case "Checkpoint pages/sec" -> points.counter("sqlserver_checkpoint_pages", "1", v);
            case "Lazy writes/sec" -> points.counter("sqlserver_lazy_writes", "1", v);
            default -> {}
          }
        }
        case "Locks" -> {
          switch (counter) {
            case "Lock Waits/sec" -> points.counter("sqlserver_lock_waits", "1", v);
            case "Lock Timeouts/sec" -> points.counter("sqlserver_lock_timeouts", "1", v);
            case "Lock Requests/sec" -> points.counter("sqlserver_lock_requests", "1", v);
            case "Lock Wait Time (ms)" -> points.counter("sqlserver_lock_wait_time_ms", "ms", v);
            case "Number of Deadlocks/sec" -> {
              points.counter("sqlserver_deadlocks", "1", v);
              points.counter("db_deadlocks", "1", v);
            }
            default -> {}
          }
        }
        case "Memory Manager" -> {
          switch (counter) {
            case "Memory Grants Pending" -> points.gauge("sqlserver_memory_grants_pending", "1", v);
            case "Total Server Memory (KB)" ->
                points.gauge("sqlserver_memory_total_bytes", "bytes", v * 1024);
            case "Target Server Memory (KB)" ->
                points.gauge("sqlserver_memory_target_bytes", "bytes", v * 1024);
            default -> {}
          }
        }
        case "Access Methods" -> {
          switch (counter) {
            case "Full Scans/sec" -> points.counter("sqlserver_full_scans", "1", v);
            case "Page Splits/sec" -> points.counter("sqlserver_page_splits", "1", v);
            case "Index Searches/sec" -> points.counter("sqlserver_index_searches", "1", v);
            default -> {}
          }
        }
        case "Databases" -> database(points, c.instance, counter, v, kept);
        case "Transactions" -> {
          switch (counter) {
            case "Longest Transaction Running Time" ->
                points.gauge("sqlserver_longest_transaction_seconds", "s", v);
            case "Version Store Size (KB)" ->
                points.gauge("sqlserver_version_store_bytes", "bytes", v * 1024);
            case "Free Space in tempdb (KB)" ->
                points.gauge("sqlserver_tempdb_free_bytes", "bytes", v * 1024);
            default -> {}
          }
        }
        default -> {}
      }
    }
    Double ratio = hitRatio(hit, hitBase);
    points.gauge("sqlserver_buffer_cache_hit_ratio", "percent", ratio);
  }

  /** The buffer cache hit ratio in percent, or null without a base. */
  static @Nullable Double hitRatio(@Nullable Long value, @Nullable Long base) {
    if (value == null || base == null || base <= 0) {
      return null;
    }
    return Math.min(100.0, 100.0 * value / base);
  }

  private static void database(
      Points points, String instance, String counter, long v, Set<String> kept) {
    if (instance.equals("_Total")) {
      switch (counter) {
        case "Transactions/sec" -> points.counter("sqlserver_transactions", "1", v);
        case "Write Transactions/sec" -> points.counter("sqlserver_write_transactions", "1", v);
        case "Log Flushes/sec" -> points.counter("sqlserver_log_flushes", "1", v);
        case "Log Bytes Flushed/sec" -> points.counter("sqlserver_log_bytes_flushed", "bytes", v);
        case "Log Flush Wait Time" -> points.counter("sqlserver_log_flush_wait_time_ms", "ms", v);
        case "Active Transactions" -> points.gauge("sqlserver_active_transactions", "1", v);
        default -> {}
      }
      return;
    }
    if (!kept.contains(instance)) {
      return;
    }
    switch (counter) {
      case "Transactions/sec" ->
          points.counter("sqlserver_database_transactions", "1", v, "db", instance);
      case "Write Transactions/sec" ->
          points.counter("sqlserver_database_write_transactions", "1", v, "db", instance);
      case "Log Bytes Flushed/sec" ->
          points.counter("sqlserver_database_log_bytes_flushed", "bytes", v, "db", instance);
      case "Percent Log Used" ->
          points.gauge("sqlserver_database_log_used_percent", "percent", v, "db", instance);
      case "Log File(s) Used Size (KB)" ->
          points.gauge("sqlserver_database_log_used_bytes", "bytes", v * 1024, "db", instance);
      case "Log File(s) Size (KB)" ->
          points.gauge("sqlserver_database_log_size_bytes", "bytes", v * 1024, "db", instance);
      case "Data File(s) Size (KB)" ->
          points.gauge("sqlserver_database_data_size_bytes", "bytes", v * 1024, "db", instance);
      case "Active Transactions" ->
          points.gauge("sqlserver_database_active_transactions", "1", v, "db", instance);
      default -> {}
    }
  }

  // ---------------------------------------------------------------- instance

  /** The instance limits; {@code connections[1]} gets the connection limit. */
  private static void instance(SqlSession sql, Points points, long[] connections)
      throws SQLException {
    List<long[]> rows =
        sql.query(
            SqlServerSql.INSTANCE,
            1,
            r -> new long[] {r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)});
    if (rows.isEmpty()) {
      return;
    }
    long[] i = rows.get(0);
    points.gauge("sqlserver_max_connections", "1", i[0]);
    points.gauge("db_connections_max", "1", i[0]);
    connections[1] = i[0];
    points.gauge("sqlserver_uptime_seconds", "s", i[1]);
    points.gauge("sqlserver_cpu_count", "1", i[2]);
    points.gauge("sqlserver_physical_memory_bytes", "bytes", i[3] * 1024);
  }

  // ---------------------------------------------------------------- waits

  private static void waits(SqlSession sql, Points points) throws SQLException {
    record Wait(String type, long tasks, long timeMs, long signalMs) {}
    List<Wait> rows =
        sql.query(
            SqlServerSql.WAIT_STATS,
            SqlSession.MAX_ROWS,
            r -> new Wait(nz(r.getString(1)), r.getLong(2), r.getLong(3), r.getLong(4)));
    Map<WaitGroup, long[]> byGroup = new EnumMap<>(WaitGroup.class);
    for (Wait w : rows) {
      if (SqlServerWaitGroups.benign(w.type)) {
        continue;
      }
      long[] sum = byGroup.computeIfAbsent(SqlServerWaitGroups.of(w.type), g -> new long[3]);
      sum[0] += w.tasks;
      sum[1] += w.timeMs;
      sum[2] += w.signalMs;
    }
    for (WaitGroup g : WaitGroup.values()) {
      long[] sum = byGroup.getOrDefault(g, new long[3]);
      String label = g.name().toLowerCase(Locale.ROOT);
      points.counter("sqlserver_waiting_tasks", "1", sum[0], "wait_group", label);
      points.counter("sqlserver_wait_time_ms", "ms", sum[1], "wait_group", label);
      points.counter("sqlserver_signal_wait_time_ms", "ms", sum[2], "wait_group", label);
    }
  }

  // ---------------------------------------------------------------- file io

  private static void fileIo(SqlSession sql, Points points, Set<String> kept) throws SQLException {
    List<Object[]> rows =
        sql.query(
            SqlServerSql.FILE_IO,
            SqlSession.MAX_ROWS,
            r ->
                new Object[] {
                  r.getString(1),
                  r.getInt(2),
                  r.getLong(3),
                  r.getLong(4),
                  r.getLong(5),
                  r.getLong(6),
                  r.getLong(7),
                  r.getLong(8)
                });
    for (Object[] r : rows) {
      String db = (String) r[0];
      if (db == null || !kept.contains(db)) {
        continue;
      }
      String type = ((Integer) r[1]) == 1 ? "log" : "data";
      points.counter("sqlserver_file_reads", "1", (Long) r[2], "db", db, "file_type", type);
      points.counter(
          "sqlserver_file_read_bytes", "bytes", (Long) r[3], "db", db, "file_type", type);
      points.counter(
          "sqlserver_file_read_stall_ms", "ms", (Long) r[4], "db", db, "file_type", type);
      points.counter("sqlserver_file_writes", "1", (Long) r[5], "db", db, "file_type", type);
      points.counter(
          "sqlserver_file_written_bytes", "bytes", (Long) r[6], "db", db, "file_type", type);
      points.counter(
          "sqlserver_file_write_stall_ms", "ms", (Long) r[7], "db", db, "file_type", type);
    }
  }

  // ---------------------------------------------------------------- backups

  private static void backups(SqlSession sql, Points points, Set<String> kept) throws SQLException {
    record Backup(
        String db, @Nullable Long full, @Nullable Long diff, @Nullable Long log, int model) {}
    List<Backup> rows =
        sql.query(
            SqlServerSql.BACKUP_AGE,
            1_000,
            r ->
                new Backup(
                    r.getString(1),
                    Cols.longOrNull(r, 2),
                    Cols.longOrNull(r, 3),
                    Cols.longOrNull(r, 4),
                    r.getInt(5)));
    int withoutFull = 0;
    int fullRecoveryWithoutLog = 0;
    for (Backup b : rows) {
      if (b.db == null) {
        continue;
      }
      if (b.full == null) {
        withoutFull++;
      }
      // recovery_model 1 = FULL, 2 = BULK_LOGGED: the log grows until it is backed up.
      if (b.model != 3 && b.log == null) {
        fullRecoveryWithoutLog++;
      }
      if (!kept.contains(b.db)) {
        continue;
      }
      points.gauge("sqlserver_backup_age_seconds", "s", b.full, "db", b.db, "type", "full");
      points.gauge("sqlserver_backup_age_seconds", "s", b.diff, "db", b.db, "type", "diff");
      points.gauge("sqlserver_backup_age_seconds", "s", b.log, "db", b.db, "type", "log");
    }
    points.gauge("sqlserver_databases_without_full_backup", "1", withoutFull);
    points.gauge("sqlserver_databases_without_log_backup", "1", fullRecoveryWithoutLog);
  }

  // ---------------------------------------------------------------- availability

  private static void availability(
      SqlSession sql, SqlServerProbe probe, Points points, Map<String, String> facts)
      throws SQLException {
    record Replica(
        String ag,
        String replica,
        String db,
        boolean local,
        @Nullable Long role,
        @Nullable Long connected,
        @Nullable Long syncState,
        @Nullable Long syncHealth,
        @Nullable Long sendQueueKb,
        @Nullable Long sendRateKb,
        @Nullable Long redoQueueKb,
        @Nullable Long redoRateKb,
        @Nullable Long lagSeconds) {}
    List<Replica> rows =
        sql.query(
            probe.lagColumn() ? SqlServerSql.AVAILABILITY_LAG : SqlServerSql.AVAILABILITY_2012,
            500,
            r ->
                new Replica(
                    nz(r.getString(1)),
                    nz(r.getString(2)),
                    nz(r.getString(3)),
                    r.getBoolean(4),
                    Cols.longOrNull(r, 5),
                    Cols.longOrNull(r, 6),
                    Cols.longOrNull(r, 7),
                    Cols.longOrNull(r, 8),
                    Cols.longOrNull(r, 9),
                    Cols.longOrNull(r, 10),
                    Cols.longOrNull(r, 11),
                    Cols.longOrNull(r, 12),
                    Cols.longOrNull(r, 13)));
    Long localLag = null;
    int n = 0;
    for (Replica r : rows) {
      if (r.local && r.role != null && r.role == 2 && r.lagSeconds != null) {
        localLag = localLag == null ? r.lagSeconds : Math.max(localLag, r.lagSeconds);
      }
      if (n++ >= MAX_AVAILABILITY_ROWS) {
        continue;
      }
      String role =
          r.role == null
              ? "unknown"
              : r.role == 1 ? "primary" : r.role == 2 ? "secondary" : "resolving";
      String[] l = {"ag", r.ag, "replica", r.replica, "db", r.db, "role", role};
      points.gauge("sqlserver_ao_synchronization_state", "1", r.syncState, l);
      points.gauge("sqlserver_ao_synchronization_health", "1", r.syncHealth, l);
      points.gauge(
          "sqlserver_ao_replica_connected",
          "1",
          r.connected == null ? null : (r.connected == 1 ? 1 : 0),
          l);
      points.gauge("sqlserver_ao_log_send_queue_bytes", "bytes", kib(r.sendQueueKb), l);
      points.gauge("sqlserver_ao_log_send_rate_bytes", "bytes", kib(r.sendRateKb), l);
      points.gauge("sqlserver_ao_redo_queue_bytes", "bytes", kib(r.redoQueueKb), l);
      points.gauge("sqlserver_ao_redo_rate_bytes", "bytes", kib(r.redoRateKb), l);
      points.gauge("sqlserver_ao_secondary_lag_seconds", "s", r.lagSeconds, l);
    }
    if (localLag != null) {
      points.gauge("db_replication_lag_seconds", "s", localLag);
    }
    facts.put("availability_rows", Integer.toString(rows.size()));
  }

  /** The health of each availability group and the role of each replica the instance knows. */
  private static void availabilityGroups(SqlSession sql, Points points, Map<String, String> facts)
      throws SQLException {
    for (Object[] g :
        sql.query(
            SqlServerSql.AVAILABILITY_GROUPS,
            100,
            r -> new Object[] {r.getString(1), Cols.longOrNull(r, 2)})) {
      String ag = (String) g[0];
      if (ag != null) {
        points.gauge("sqlserver_ao_ag_sync_health", "1", (Long) g[1], "ag", ag);
      }
    }
    record ReplicaRole(String ag, String replica, @Nullable Long role, boolean local) {}
    List<ReplicaRole> replicas =
        sql.query(
            SqlServerSql.AVAILABILITY_REPLICAS,
            500,
            r ->
                new ReplicaRole(
                    nz(r.getString(1)),
                    nz(r.getString(2)),
                    Cols.longOrNull(r, 3),
                    r.getBoolean(4)));
    List<@Nullable Long> localRoles = new ArrayList<>();
    for (ReplicaRole r : replicas) {
      if (r.role != null) {
        points.gauge(
            "sqlserver_ao_is_primary_replica",
            "1",
            r.role == 1 ? 1 : 0,
            "ag",
            r.ag,
            "replica",
            r.replica);
      }
      if (r.local) {
        localRoles.add(r.role);
      }
    }
    String role = dbRole(localRoles);
    if (role != null) {
      facts.put("db_role", role);
    }
  }

  /**
   * The role of the instance from the roles of its local availability replicas (1 primary, 2
   * secondary, anything else or null resolving): one role for all, {@code mixed} when they differ,
   * null without a local replica.
   */
  static @Nullable String dbRole(List<@Nullable Long> localRoles) {
    Set<String> roles = new TreeSet<>();
    for (Long r : localRoles) {
      roles.add(r == null ? "resolving" : r == 1 ? "primary" : r == 2 ? "secondary" : "resolving");
    }
    if (roles.isEmpty()) {
      return null;
    }
    return roles.size() == 1 ? roles.iterator().next() : "mixed";
  }

  // ---------------------------------------------------------------- replication

  /**
   * {@code sqlserver_database_sync_with_backup} (1 or 0) of each replicated database: a published
   * database (or the distribution database) not marked {@code sync with backup} can lose
   * transactions the subscribers have not received when it is restored from a backup.
   */
  private static void syncWithBackup(SqlSession sql, Points points) throws SQLException {
    for (Object[] d :
        sql.query(
            SqlServerSql.SYNC_WITH_BACKUP, 100, r -> new Object[] {r.getString(1), r.getInt(2)})) {
      if (d[0] != null) {
        points.gauge(
            "sqlserver_database_sync_with_backup", "1", (Integer) d[1], "db", (String) d[0]);
      }
    }
  }

  private static @Nullable Long kib(@Nullable Long kb) {
    return kb == null ? null : kb * 1024;
  }

  private static String nz(@Nullable String s) {
    return s == null ? "" : s;
  }
}
