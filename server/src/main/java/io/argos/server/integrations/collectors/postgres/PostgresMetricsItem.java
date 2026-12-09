/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.CounterDeltas;
import io.argos.server.integrations.collectors.Points;
import io.argos.server.integrations.collectors.postgres.PostgresShared.PostgresTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * {@code pg_metrics} (docs/21 sections 3.1 and 3.2, "범용 메트릭"): the server's statistics views as
 * metric points of the database entity, named after the Datadog PostgreSQL integration with {@code
 * .} as {@code _} ({@code postgresql_commits}, {@code postgresql_bgwriter_buffers_clean} ...), plus
 * the common {@code db_connections_used}, {@code db_connections_max}, {@code db_connection_usage}
 * (used / max), {@code db_replication_lag_seconds} and {@code db_deadlocks}. Each group is read by
 * its own statement: a group the account may not read is left out and the run ends with {@code
 * metrics_partial}, the others are kept. Cumulative counters become increases ({@link
 * CounterDeltas}); a database whose {@code stats_reset} moved starts again from a new baseline.
 *
 * <p>Groups: databases (the {@value #MAX_DATABASES} busiest, by transactions), database sizes
 * (every 5 minutes), connections and uptime, background writer and checkpointer, WAL (14+ {@code
 * pg_stat_wal}, before: the WAL position on a primary), WAL directory (10+, with pg_monitor, not
 * Aurora, every minute), replication (primary: per standby; standby: delay and receiver; Aurora:
 * {@code aurora_replica_status()}), replication slots, locks by mode, archiver, and the {@value
 * #MAX_TABLES} tables of the connected database with the most dead rows (every minute). No bloat
 * estimate: it needs {@code pg_stats} of every table or a scan.
 */
public final class PostgresMetricsItem extends PostgresItem {

  /** The item id. */
  public static final String ID = "pg_metrics";

  /** Databases with their own series. */
  public static final int MAX_DATABASES = 40;

  /** Tables with their own series. */
  public static final int MAX_TABLES = 20;

  /** Standbys and slots with their own series. */
  public static final int MAX_REPLICAS = 50;

  static final Duration SIZES_EVERY = Duration.ofMinutes(5);

  static final Duration TABLES_EVERY = Duration.ofMinutes(1);

  static final Duration WAL_DIR_EVERY = Duration.ofMinutes(1);

  private static final double WRAPAROUND = 2_147_483_648.0;

  private static final String DB_COLUMNS =
      "SELECT d.datname::text, d.numbackends, d.xact_commit, d.xact_rollback, d.blks_read,"
          + " d.blks_hit, d.tup_returned, d.tup_fetched, d.tup_inserted, d.tup_updated,"
          + " d.tup_deleted, d.conflicts, d.temp_files, d.temp_bytes, d.deadlocks,"
          + " d.blk_read_time, d.blk_write_time, d.stats_reset::text, age(b.datfrozenxid),"
          + " mxid_age(b.datminmxid), ";

  private static final String DB_TAIL =
      ", count(*) OVER (), sum(d.deadlocks) OVER ()"
          + " FROM pg_stat_database d JOIN pg_database b ON b.oid = d.datid"
          + " WHERE b.datallowconn AND NOT b.datistemplate"
          + " ORDER BY d.xact_commit + d.xact_rollback DESC, d.datname LIMIT 40";

  private static final FixedSql DATABASES_96 =
      FixedSql.of(
          DB_COLUMNS
              + "NULL::bigint, NULL::float8, NULL::float8, NULL::float8, NULL::bigint,"
              + " NULL::bigint, NULL::bigint, NULL::bigint"
              + DB_TAIL);

  private static final FixedSql DATABASES_12 =
      FixedSql.of(
          DB_COLUMNS
              + "d.checksum_failures, NULL::float8, NULL::float8, NULL::float8, NULL::bigint,"
              + " NULL::bigint, NULL::bigint, NULL::bigint"
              + DB_TAIL);

  private static final FixedSql DATABASES_14 =
      FixedSql.of(
          DB_COLUMNS
              + "d.checksum_failures, d.session_time, d.active_time, d.idle_in_transaction_time,"
              + " d.sessions, d.sessions_abandoned, d.sessions_fatal, d.sessions_killed"
              + DB_TAIL);

  private static final FixedSql SIZES =
      FixedSql.of(
          "SELECT datname::text, pg_database_size(oid) FROM pg_database"
              + " WHERE datallowconn AND NOT datistemplate AND has_database_privilege(oid, 'CONNECT')"
              + " ORDER BY datname LIMIT 200");

  private static final FixedSql INSTANCE_10 =
      FixedSql.of(
          "SELECT current_setting('max_connections')::int,"
              + " current_setting('superuser_reserved_connections')::int,"
              + " (SELECT count(*) FROM pg_stat_activity WHERE backend_type = 'client backend'),"
              + " extract(epoch FROM clock_timestamp() - pg_postmaster_start_time())::float8");

  private static final FixedSql INSTANCE_96 =
      FixedSql.of(
          "SELECT current_setting('max_connections')::int,"
              + " current_setting('superuser_reserved_connections')::int,"
              + " (SELECT count(*) FROM pg_stat_activity),"
              + " extract(epoch FROM clock_timestamp() - pg_postmaster_start_time())::float8");

  private static final FixedSql BGWRITER =
      FixedSql.of(
          "SELECT checkpoints_timed, checkpoints_req, checkpoint_write_time, checkpoint_sync_time,"
              + " buffers_checkpoint, buffers_clean, maxwritten_clean, buffers_backend,"
              + " buffers_backend_fsync, buffers_alloc FROM pg_stat_bgwriter");

  private static final FixedSql BGWRITER_17 =
      FixedSql.of(
          "SELECT c.num_timed, c.num_requested, c.write_time, c.sync_time, c.buffers_written,"
              + " b.buffers_clean, b.maxwritten_clean, NULL::bigint, NULL::bigint, b.buffers_alloc"
              + " FROM pg_stat_checkpointer c CROSS JOIN pg_stat_bgwriter b");

  private static final FixedSql WAL_14 =
      FixedSql.of(
          "SELECT wal_records, wal_fpi, wal_bytes::float8, wal_buffers_full FROM pg_stat_wal");

  private static final FixedSql WAL_LSN_10 =
      FixedSql.of("SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), '0/0')::float8");

  private static final FixedSql WAL_LSN_96 =
      FixedSql.of("SELECT pg_xlog_location_diff(pg_current_xlog_location(), '0/0')::float8");

  private static final FixedSql WAL_DIR =
      FixedSql.of("SELECT count(*), COALESCE(sum(size), 0)::float8 FROM pg_ls_waldir()");

  private static final FixedSql STANDBYS_10 =
      FixedSql.of(
          "SELECT application_name, pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)::float8,"
              + " extract(epoch FROM write_lag)::float8, extract(epoch FROM flush_lag)::float8,"
              + " extract(epoch FROM replay_lag)::float8"
              + " FROM pg_stat_replication ORDER BY application_name, pid LIMIT 50");

  private static final FixedSql STANDBYS_96 =
      FixedSql.of(
          "SELECT application_name,"
              + " pg_xlog_location_diff(pg_current_xlog_location(), replay_location)::float8,"
              + " NULL::float8, NULL::float8, NULL::float8"
              + " FROM pg_stat_replication ORDER BY application_name, pid LIMIT 50");

  private static final FixedSql RECEIVER_10 =
      FixedSql.of(
          "SELECT CASE WHEN pg_last_wal_receive_lsn() = pg_last_wal_replay_lsn() THEN 0"
              + " ELSE GREATEST(0, extract(epoch FROM clock_timestamp()"
              + " - pg_last_xact_replay_timestamp())) END::float8,"
              + " pg_wal_lsn_diff(pg_last_wal_receive_lsn(), pg_last_wal_replay_lsn())::float8,"
              + " (SELECT count(*) FROM pg_stat_wal_receiver WHERE status = 'streaming'),"
              + " (SELECT extract(epoch FROM clock_timestamp() - last_msg_receipt_time)::float8"
              + " FROM pg_stat_wal_receiver LIMIT 1)");

  private static final FixedSql RECEIVER_96 =
      FixedSql.of(
          "SELECT CASE WHEN pg_last_xlog_receive_location() = pg_last_xlog_replay_location()"
              + " THEN 0 ELSE GREATEST(0, extract(epoch FROM clock_timestamp()"
              + " - pg_last_xact_replay_timestamp())) END::float8,"
              + " pg_xlog_location_diff(pg_last_xlog_receive_location(),"
              + " pg_last_xlog_replay_location())::float8,"
              + " (SELECT count(*) FROM pg_stat_wal_receiver WHERE status = 'streaming'),"
              + " (SELECT extract(epoch FROM clock_timestamp() - last_msg_receipt_time)::float8"
              + " FROM pg_stat_wal_receiver LIMIT 1)");

  private static final FixedSql SLOTS_10 =
      FixedSql.of(
          "SELECT slot_name::text, slot_type, active::int,"
              + " pg_wal_lsn_diff(CASE WHEN pg_is_in_recovery() THEN pg_last_wal_receive_lsn()"
              + " ELSE pg_current_wal_lsn() END, restart_lsn)::float8,"
              + " age(xmin), age(catalog_xmin)"
              + " FROM pg_replication_slots ORDER BY slot_name LIMIT 50");

  private static final FixedSql SLOTS_96 =
      FixedSql.of(
          "SELECT slot_name::text, slot_type, active::int,"
              + " pg_xlog_location_diff(CASE WHEN pg_is_in_recovery()"
              + " THEN pg_last_xlog_receive_location() ELSE pg_current_xlog_location() END,"
              + " restart_lsn)::float8,"
              + " age(xmin), age(catalog_xmin)"
              + " FROM pg_replication_slots ORDER BY slot_name LIMIT 50");

  private static final FixedSql AURORA =
      FixedSql.of(
          "SELECT server_id, session_id = 'MASTER_SESSION_ID', replica_lag_in_msec::float8,"
              + " server_id = aurora_db_instance_identifier()"
              + " FROM aurora_replica_status() ORDER BY server_id LIMIT 50");

  private static final FixedSql LOCKS =
      FixedSql.of("SELECT mode, granted, count(*) FROM pg_locks GROUP BY mode, granted");

  private static final FixedSql ARCHIVER =
      FixedSql.of("SELECT archived_count, failed_count FROM pg_stat_archiver");

  private static final FixedSql TABLES =
      FixedSql.of(
          "SELECT schemaname::text, relname::text, n_live_tup, n_dead_tup,"
              + " extract(epoch FROM clock_timestamp() - last_vacuum)::float8,"
              + " extract(epoch FROM clock_timestamp() - last_autovacuum)::float8,"
              + " extract(epoch FROM clock_timestamp() - last_analyze)::float8,"
              + " extract(epoch FROM clock_timestamp() - last_autoanalyze)::float8,"
              + " pg_total_relation_size(relid)"
              + " FROM pg_stat_user_tables ORDER BY n_dead_tup DESC, relid LIMIT 20");

  /** The per-database counters (their baselines restart when the database's stats are reset). */
  static final List<String> DATABASE_COUNTERS =
      List.of(
          "postgresql_commits",
          "postgresql_rollbacks",
          "postgresql_disk_read",
          "postgresql_buffer_hit",
          "postgresql_rows_returned",
          "postgresql_rows_fetched",
          "postgresql_rows_inserted",
          "postgresql_rows_updated",
          "postgresql_rows_deleted",
          "postgresql_conflicts",
          "postgresql_temp_files",
          "postgresql_temp_bytes",
          "postgresql_deadlocks",
          "postgresql_blk_read_time",
          "postgresql_blk_write_time",
          "postgresql_checksums_failures",
          "postgresql_sessions_session_time",
          "postgresql_sessions_active_time",
          "postgresql_sessions_idle_in_transaction_time",
          "postgresql_sessions_count",
          "postgresql_sessions_abandoned",
          "postgresql_sessions_fatal",
          "postgresql_sessions_killed");

  /** Creates the item. */
  public PostgresMetricsItem(PostgresShared shared) {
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
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  Capability capability(PostgresProbe p) {
    if (!p.v96() && !p.superuser() && !p.monitor()) {
      return Capability.degraded(Reasons.PG_MONITOR_MISSING, PostgresHints.monitor(p));
    }
    return Capability.available();
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, PostgresProbe probe, PostgresTargetState state)
      throws SQLException {
    Instant at = context.clock().instant();
    Run run = new Run(sql, new Points(context.target().entityId(), at, state.counters));

    run.group("databases", () -> databases(run, probe, state));
    if (due(state.sizesAt, at, SIZES_EVERY)) {
      run.group("database_sizes", () -> sizes(run));
      state.sizesAt = at;
    }
    run.group("connections", () -> instance(run, probe));
    run.group("bgwriter", () -> bgwriter(run, probe));
    if (probe.versionNum() >= 140_000) {
      run.group("wal", () -> wal14(run));
    } else if (!probe.inRecovery()) {
      run.group("wal", () -> walPosition(run, probe));
    }
    if (!probe.v96()
        && !probe.aurora()
        && (probe.superuser() || probe.monitor())
        && due(state.walDirAt, at, WAL_DIR_EVERY)) {
      run.group("wal_directory", () -> walDirectory(run));
      state.walDirAt = at;
    }
    if (probe.aurora()) {
      if (probe.auroraStatus()) {
        run.group("aurora_replicas", () -> aurora(run));
      }
    } else if (probe.inRecovery()) {
      run.group("replication", () -> receiver(run, probe));
    } else {
      run.group("replication", () -> standbys(run, probe));
    }
    run.group("replication_slots", () -> slots(run, probe));
    run.group("locks", () -> locks(run));
    if (!probe.aurora()) {
      run.group("archiver", () -> archiver(run));
    }
    if (due(state.tablesAt, at, TABLES_EVERY)) {
      run.group("tables", () -> tables(run, probe));
      state.tablesAt = at;
    }

    if (run.points.size() > 0) {
      context.metrics().write(run.points.list());
    }
    state.counters.endPoll();

    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("series", Integer.toString(run.points.size()));
    facts.put("groups", Integer.toString(run.ok));
    facts.putAll(run.facts);
    if (run.failed.isEmpty()) {
      return ItemResult.ok(facts);
    }
    facts.put("failed_groups", String.join(",", run.failed));
    String hint =
        run.denied ? PostgresHints.privilege(probe) : Reasons.hint(Reasons.METRICS_PARTIAL);
    return ItemResult.warning(
        Reasons.METRICS_PARTIAL, hint, "SQLSTATE " + String.join(",", run.states), facts);
  }

  private static boolean due(@Nullable Instant last, Instant now, Duration every) {
    return last == null || !now.isBefore(last.plus(every));
  }

  private static void databases(Run run, PostgresProbe probe, PostgresTargetState state)
      throws SQLException {
    FixedSql q =
        probe.versionNum() >= 140_000
            ? DATABASES_14
            : probe.versionNum() >= 120_000 ? DATABASES_12 : DATABASES_96;
    List<Db> rows = run.sql.query(q, MAX_DATABASES, PostgresMetricsItem::db);
    Points p = run.points;
    long all = 0;
    for (Db d : rows) {
      all = d.databases();
      String reset = d.statsReset() == null ? "" : d.statsReset();
      String previous = state.databaseResets.put(d.name(), reset);
      if (previous != null && !previous.equals(reset)) {
        for (String name : DATABASE_COUNTERS) {
          state.counters.reset(Points.key(name, Map.of("database", d.name())));
        }
      }
      String[] l = {"database", d.name()};
      double[] v = d.values().stream().mapToDouble(Double::doubleValue).toArray();
      p.gauge("postgresql_connections", "1", v[0], l);
      p.counter("postgresql_commits", "1", v[1], l);
      p.counter("postgresql_rollbacks", "1", v[2], l);
      p.counter("postgresql_disk_read", "1", v[3], l);
      p.counter("postgresql_buffer_hit", "1", v[4], l);
      p.counter("postgresql_rows_returned", "1", v[5], l);
      p.counter("postgresql_rows_fetched", "1", v[6], l);
      p.counter("postgresql_rows_inserted", "1", v[7], l);
      p.counter("postgresql_rows_updated", "1", v[8], l);
      p.counter("postgresql_rows_deleted", "1", v[9], l);
      p.counter("postgresql_conflicts", "1", v[10], l);
      p.counter("postgresql_temp_files", "1", v[11], l);
      p.counter("postgresql_temp_bytes", "bytes", v[12], l);
      p.counter("postgresql_deadlocks", "1", v[13], l);
      p.counter("postgresql_blk_read_time", "ms", v[14], l);
      p.counter("postgresql_blk_write_time", "ms", v[15], l);
      p.gauge("postgresql_before_xid_wraparound", "1", WRAPAROUND - v[16], l);
      p.gauge("postgresql_before_multixact_wraparound", "1", WRAPAROUND - v[17], l);
      p.counter("postgresql_checksums_failures", "1", d.checksumFailures(), l);
      p.counter("postgresql_sessions_session_time", "ms", d.sessionTime(), l);
      p.counter("postgresql_sessions_active_time", "ms", d.activeTime(), l);
      p.counter("postgresql_sessions_idle_in_transaction_time", "ms", d.idleInTxTime(), l);
      p.counter("postgresql_sessions_count", "1", d.sessions(), l);
      p.counter("postgresql_sessions_abandoned", "1", d.abandoned(), l);
      p.counter("postgresql_sessions_fatal", "1", d.fatal(), l);
      p.counter("postgresql_sessions_killed", "1", d.killed(), l);
    }
    if (!rows.isEmpty()) {
      p.counter("db_deadlocks", "1", rows.get(0).allDeadlocks());
      p.gauge("postgresql_databases", "1", all);
      if (all > rows.size()) {
        run.facts.put("databases_without_series", Long.toString(all - rows.size()));
      }
    }
  }

  private static void sizes(Run run) throws SQLException {
    for (Object[] r :
        run.sql.query(SIZES, 200, rs -> new Object[] {rs.getString(1), Cols.longOrNull(rs, 2)})) {
      if (r[0] != null) {
        run.points.gauge(
            "postgresql_database_size", "bytes", (Long) r[1], "database", (String) r[0]);
      }
    }
  }

  private static void instance(Run run, PostgresProbe probe) throws SQLException {
    List<double[]> rows =
        run.sql.query(
            probe.v96() ? INSTANCE_96 : INSTANCE_10,
            1,
            rs -> new double[] {rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getDouble(4)});
    if (rows.isEmpty()) {
      return;
    }
    double[] r = rows.get(0);
    Points p = run.points;
    p.gauge("postgresql_max_connections", "1", r[0]);
    p.gauge("postgresql_superuser_reserved_connections", "1", r[1]);
    p.gauge("postgresql_connections_total", "1", r[2]);
    p.gauge("postgresql_percent_usage_connections", "1", r[0] > 0 ? r[2] / r[0] : null);
    p.gauge("postgresql_uptime", "s", r[3]);
    p.gauge("db_connections_used", "1", r[2]);
    p.gauge("db_connections_max", "1", r[0]);
    p.gauge("db_connection_usage", "1", r[0] > 0 ? r[2] / r[0] : null);
  }

  private static void bgwriter(Run run, PostgresProbe probe) throws SQLException {
    List<Double[]> rows =
        run.sql.query(
            probe.versionNum() >= 170_000 ? BGWRITER_17 : BGWRITER,
            1,
            rs -> {
              Double[] v = new Double[10];
              for (int i = 0; i < v.length; i++) {
                v[i] = Cols.doubleOrNull(rs, i + 1);
              }
              return v;
            });
    if (rows.isEmpty()) {
      return;
    }
    Double[] v = rows.get(0);
    Points p = run.points;
    p.counter("postgresql_bgwriter_checkpoints_timed", "1", v[0]);
    p.counter("postgresql_bgwriter_checkpoints_requested", "1", v[1]);
    p.counter("postgresql_bgwriter_write_time", "ms", v[2]);
    p.counter("postgresql_bgwriter_sync_time", "ms", v[3]);
    p.counter("postgresql_bgwriter_buffers_checkpoint", "1", v[4]);
    p.counter("postgresql_bgwriter_buffers_clean", "1", v[5]);
    p.counter("postgresql_bgwriter_maxwritten_clean", "1", v[6]);
    p.counter("postgresql_bgwriter_buffers_backend", "1", v[7]);
    p.counter("postgresql_bgwriter_buffers_backend_fsync", "1", v[8]);
    p.counter("postgresql_bgwriter_buffers_alloc", "1", v[9]);
  }

  private static void wal14(Run run) throws SQLException {
    List<Double[]> rows =
        run.sql.query(
            WAL_14,
            1,
            rs ->
                new Double[] {
                  Cols.doubleOrNull(rs, 1),
                  Cols.doubleOrNull(rs, 2),
                  Cols.doubleOrNull(rs, 3),
                  Cols.doubleOrNull(rs, 4)
                });
    if (rows.isEmpty()) {
      return;
    }
    Double[] v = rows.get(0);
    run.points.counter("postgresql_wal_records", "1", v[0]);
    run.points.counter("postgresql_wal_full_page_images", "1", v[1]);
    run.points.counter("postgresql_wal_bytes", "bytes", v[2]);
    run.points.counter("postgresql_wal_buffers_full", "1", v[3]);
  }

  private static void walPosition(Run run, PostgresProbe probe) throws SQLException {
    List<Double> rows =
        run.sql.query(probe.v96() ? WAL_LSN_96 : WAL_LSN_10, 1, rs -> Cols.doubleOrNull(rs, 1));
    if (!rows.isEmpty()) {
      run.points.counter("postgresql_wal_bytes", "bytes", rows.get(0));
    }
  }

  private static void walDirectory(Run run) throws SQLException {
    List<double[]> rows =
        run.sql.query(WAL_DIR, 1, rs -> new double[] {rs.getLong(1), rs.getDouble(2)});
    if (!rows.isEmpty()) {
      run.points.gauge("postgresql_wal_count", "1", rows.get(0)[0]);
      run.points.gauge("postgresql_wal_size", "bytes", rows.get(0)[1]);
    }
  }

  private static void standbys(Run run, PostgresProbe probe) throws SQLException {
    List<Object[]> rows =
        run.sql.query(
            probe.v96() ? STANDBYS_96 : STANDBYS_10,
            MAX_REPLICAS,
            rs ->
                new Object[] {
                  rs.getString(1),
                  Cols.doubleOrNull(rs, 2),
                  Cols.doubleOrNull(rs, 3),
                  Cols.doubleOrNull(rs, 4),
                  Cols.doubleOrNull(rs, 5)
                });
    Points p = run.points;
    p.gauge("postgresql_replication_standbys", "1", rows.size());
    for (Object[] r : rows) {
      String app = r[0] == null || ((String) r[0]).isEmpty() ? "unnamed" : (String) r[0];
      p.gauge(
          "postgresql_replication_replay_delay_bytes",
          "bytes",
          (Double) r[1],
          "application_name",
          app);
      p.gauge("postgresql_replication_wal_write_lag", "s", (Double) r[2], "application_name", app);
      p.gauge("postgresql_replication_wal_flush_lag", "s", (Double) r[3], "application_name", app);
      p.gauge("postgresql_replication_wal_replay_lag", "s", (Double) r[4], "application_name", app);
    }
    run.facts.put("db_role", "primary");
  }

  private static void receiver(Run run, PostgresProbe probe) throws SQLException {
    List<Double[]> rows =
        run.sql.query(
            probe.v96() ? RECEIVER_96 : RECEIVER_10,
            1,
            rs ->
                new Double[] {
                  Cols.doubleOrNull(rs, 1),
                  Cols.doubleOrNull(rs, 2),
                  Cols.doubleOrNull(rs, 3),
                  Cols.doubleOrNull(rs, 4)
                });
    run.facts.put("db_role", "standby");
    if (rows.isEmpty()) {
      return;
    }
    Double[] v = rows.get(0);
    Points p = run.points;
    p.gauge("postgresql_replication_delay", "s", v[0]);
    p.gauge("postgresql_replication_delay_bytes", "bytes", v[1]);
    p.gauge("postgresql_wal_receiver_connected", "1", v[2] == null ? null : Math.min(1.0, v[2]));
    p.gauge("postgresql_wal_receiver_last_msg_receipt_age", "s", v[3]);
    p.gauge("db_replication_lag_seconds", "s", v[0]);
  }

  private static void aurora(Run run) throws SQLException {
    List<Object[]> rows =
        run.sql.query(
            AURORA,
            MAX_REPLICAS,
            rs ->
                new Object[] {
                  rs.getString(1), rs.getBoolean(2), Cols.doubleOrNull(rs, 3), rs.getBoolean(4)
                });
    Points p = run.points;
    String role = "unknown";
    int replicas = 0;
    for (Object[] r : rows) {
      boolean writer = (Boolean) r[1];
      boolean self = (Boolean) r[3];
      Double lagMs = (Double) r[2];
      if (self) {
        role = writer ? "writer" : "reader";
        if (!writer && lagMs != null) {
          p.gauge("db_replication_lag_seconds", "s", lagMs / 1000.0);
        }
      }
      if (!writer) {
        replicas++;
        if (r[0] != null && lagMs != null) {
          p.gauge("postgresql_aurora_replica_lag", "s", lagMs / 1000.0, "server_id", (String) r[0]);
        }
      }
    }
    p.gauge("postgresql_aurora_replicas", "1", replicas);
    run.facts.put("db_role", role);
  }

  private static void slots(Run run, PostgresProbe probe) throws SQLException {
    List<Object[]> rows =
        run.sql.query(
            probe.v96() ? SLOTS_96 : SLOTS_10,
            MAX_REPLICAS,
            rs ->
                new Object[] {
                  rs.getString(1),
                  rs.getString(2),
                  rs.getInt(3),
                  Cols.doubleOrNull(rs, 4),
                  Cols.longOrNull(rs, 5),
                  Cols.longOrNull(rs, 6)
                });
    Points p = run.points;
    for (Object[] r : rows) {
      if (r[0] == null) {
        continue;
      }
      String[] l = {"slot_name", (String) r[0], "slot_type", (String) r[1]};
      p.gauge("postgresql_replication_slot_active", "1", (Integer) r[2], l);
      p.gauge("postgresql_replication_slot_restart_delay_bytes", "bytes", (Double) r[3], l);
      p.gauge("postgresql_replication_slot_xmin_age", "1", (Long) r[4], l);
      p.gauge("postgresql_replication_slot_catalog_xmin_age", "1", (Long) r[5], l);
    }
  }

  private static void locks(Run run) throws SQLException {
    for (Object[] r :
        run.sql.query(
            LOCKS, 64, rs -> new Object[] {rs.getString(1), rs.getBoolean(2), rs.getLong(3)})) {
      if (r[0] != null) {
        run.points.gauge(
            "postgresql_locks",
            "1",
            (Long) r[2],
            "lock_mode",
            (String) r[0],
            "granted",
            Boolean.toString((Boolean) r[1]));
      }
    }
  }

  private static void archiver(Run run) throws SQLException {
    List<long[]> rows = run.sql.query(ARCHIVER, 1, rs -> new long[] {rs.getLong(1), rs.getLong(2)});
    if (!rows.isEmpty()) {
      run.points.counter("postgresql_archiver_archived_count", "1", rows.get(0)[0]);
      run.points.counter("postgresql_archiver_failed_count", "1", rows.get(0)[1]);
    }
  }

  private static void tables(Run run, PostgresProbe probe) throws SQLException {
    Points p = run.points;
    for (Object[] r :
        run.sql.query(
            TABLES,
            MAX_TABLES,
            rs ->
                new Object[] {
                  rs.getString(1),
                  rs.getString(2),
                  Cols.longOrNull(rs, 3),
                  Cols.longOrNull(rs, 4),
                  Cols.doubleOrNull(rs, 5),
                  Cols.doubleOrNull(rs, 6),
                  Cols.doubleOrNull(rs, 7),
                  Cols.doubleOrNull(rs, 8),
                  Cols.longOrNull(rs, 9)
                })) {
      if (r[0] == null || r[1] == null) {
        continue;
      }
      String[] l = {"database", probe.database(), "schema", (String) r[0], "table", (String) r[1]};
      p.gauge("postgresql_live_rows", "1", (Long) r[2], l);
      p.gauge("postgresql_dead_rows", "1", (Long) r[3], l);
      p.gauge("postgresql_last_vacuum_age", "s", (Double) r[4], l);
      p.gauge("postgresql_last_autovacuum_age", "s", (Double) r[5], l);
      p.gauge("postgresql_last_analyze_age", "s", (Double) r[6], l);
      p.gauge("postgresql_last_autoanalyze_age", "s", (Double) r[7], l);
      p.gauge("postgresql_total_size", "bytes", (Long) r[8], l);
    }
  }

  private static Db db(ResultSet r) throws SQLException {
    List<Double> v = new ArrayList<>(18);
    for (int i = 0; i < 16; i++) {
      v.add(Cols.doubleOrZero(r, i + 2));
    }
    // columns 19 and 20: the ages of the oldest unfrozen transaction id and multixact id
    v.add(Cols.doubleOrZero(r, 19));
    v.add(Cols.doubleOrZero(r, 20));
    return new Db(
        Objects.requireNonNullElse(r.getString(1), ""),
        v,
        r.getString(18),
        Cols.longOrNull(r, 21),
        Cols.doubleOrNull(r, 22),
        Cols.doubleOrNull(r, 23),
        Cols.doubleOrNull(r, 24),
        Cols.longOrNull(r, 25),
        Cols.longOrNull(r, 26),
        Cols.longOrNull(r, 27),
        Cols.longOrNull(r, 28),
        r.getLong(29),
        Cols.doubleOrNull(r, 30));
  }

  /**
   * One row of pg_stat_database: values 0 to 15 are numbackends to blk_write_time in column order,
   * 16 and 17 the transaction id and multixact ages.
   */
  private record Db(
      String name,
      List<Double> values,
      @Nullable String statsReset,
      @Nullable Long checksumFailures,
      @Nullable Double sessionTime,
      @Nullable Double activeTime,
      @Nullable Double idleInTxTime,
      @Nullable Long sessions,
      @Nullable Long abandoned,
      @Nullable Long fatal,
      @Nullable Long killed,
      long databases,
      @Nullable Double allDeadlocks) {}

  @FunctionalInterface
  private interface Group {
    void read() throws SQLException;
  }

  /** One run: the session, the points, and which groups failed. */
  private static final class Run {
    final SqlSession sql;
    final Points points;
    final List<String> failed = new ArrayList<>();
    final List<String> states = new ArrayList<>();
    final Map<String, String> facts = new LinkedHashMap<>();
    int ok;
    boolean denied;

    Run(SqlSession sql, Points points) {
      this.sql = sql;
      this.points = points;
    }

    /** Reads one group; a failure other than a lost connection only leaves the group out. */
    void group(String name, Group group) throws SQLException {
      try {
        group.read();
        ok++;
      } catch (SQLException e) {
        if (PostgresProbe.broken(e) || "57014".equals(e.getSQLState())) {
          // the connection is gone, or the run's deadline cancelled the statement
          throw e;
        }
        failed.add(name);
        String state = e.getSQLState() == null ? "unknown" : e.getSQLState();
        if (!states.contains(state)) {
          states.add(state);
        }
        denied |= "42501".equals(state);
      }
    }
  }
}
