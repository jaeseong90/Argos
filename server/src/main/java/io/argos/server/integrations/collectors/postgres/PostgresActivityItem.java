/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.Points;
import io.argos.server.integrations.collectors.postgres.PostgresShared.PostgresTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.ActivitySnapshot;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * {@code pg_activity} (docs/21 section 3.1, "활성 세션"): one snapshot of {@code pg_stat_activity} per
 * run. It keeps client sessions that are not idle (and idle ones that hold a lock somebody waits
 * for), autovacuum and parallel workers, and active background workers; lock waiters come first,
 * then the oldest transactions, at most {@value #MAX_SESSIONS}. Lock waiters carry their blockers
 * ({@code pg_blocking_pids}, called only for them). Times are moved by the difference between the
 * Argos clock and the database clock when it is a second or more. Sessions the account may not see
 * ({@code <insufficient privilege>}) are counted, not kept. From 14 on a session's {@code query_id}
 * links it to its statement statistics row.
 */
public final class PostgresActivityItem extends PostgresItem {

  /** The item id. */
  public static final String ID = "pg_activity";

  /** Most sessions per snapshot. */
  public static final int MAX_SESSIONS = 2_000;

  /** Longest text kept. */
  public static final int MAX_TEXT = 16_384;

  private static final String HIDDEN = "<insufficient privilege>";

  // Columns: pid, datname, usename, application_name, client address, state, backend type, wait
  // event type, wait event, xact_start, query_start, state_change, usesysid, datid, query_id, text
  // (cut), text bytes, blockers, database clock, age(backend_xmin).
  private static final String COLUMNS_14 =
      "SELECT a.pid, a.datname::text, a.usename::text, a.application_name, host(a.client_addr),"
          + " a.state, a.backend_type, a.wait_event_type, a.wait_event, a.xact_start,"
          + " a.query_start, a.state_change, a.usesysid::bigint, a.datid::bigint, a.query_id,"
          + " left(a.query, 16384), octet_length(a.query), array_to_string(w.blockers, ','),"
          + " clock_timestamp(), age(a.backend_xmin)";

  private static final String COLUMNS_10 =
      "SELECT a.pid, a.datname::text, a.usename::text, a.application_name, host(a.client_addr),"
          + " a.state, a.backend_type, a.wait_event_type, a.wait_event, a.xact_start,"
          + " a.query_start, a.state_change, a.usesysid::bigint, a.datid::bigint, NULL::bigint,"
          + " left(a.query, 16384), octet_length(a.query), array_to_string(w.blockers, ','),"
          + " clock_timestamp(), age(a.backend_xmin)";

  private static final String COLUMNS_96 =
      "SELECT a.pid, a.datname::text, a.usename::text, a.application_name, host(a.client_addr),"
          + " a.state,"
          + " CASE WHEN a.query LIKE 'autovacuum:%' THEN 'autovacuum worker'"
          + " ELSE 'client backend' END,"
          + " a.wait_event_type, a.wait_event, a.xact_start,"
          + " a.query_start, a.state_change, a.usesysid::bigint, a.datid::bigint, NULL::bigint,"
          + " left(a.query, 16384), octet_length(a.query), array_to_string(w.blockers, ','),"
          + " clock_timestamp(), age(a.backend_xmin)";

  private static final String TAIL_10 =
      " FROM pg_stat_activity a LEFT JOIN w ON w.pid = a.pid"
          + " WHERE a.pid <> pg_backend_pid()"
          + " AND (a.backend_type IN ('client backend', 'autovacuum worker', 'parallel worker')"
          + " OR (a.backend_type = 'background worker' AND a.state = 'active')"
          // another user's session without pg_read_all_stats: only its user is shown (counted
          // as hidden)
          + " OR (a.backend_type IS NULL AND a.usesysid IS NOT NULL))"
          + " AND (a.state IS DISTINCT FROM 'idle'"
          + " OR a.pid IN (SELECT b FROM w, unnest(w.blockers) AS b))"
          + " ORDER BY (a.wait_event_type = 'Lock') DESC NULLS LAST, a.xact_start NULLS LAST"
          + " LIMIT 2001";

  private static final String WAITERS =
      "WITH w AS (SELECT pid, pg_blocking_pids(pid) AS blockers FROM pg_stat_activity"
          + " WHERE wait_event_type = 'Lock') ";

  private static final FixedSql SNAPSHOT_14 = FixedSql.of(WAITERS + COLUMNS_14 + TAIL_10);

  private static final FixedSql SNAPSHOT_10 = FixedSql.of(WAITERS + COLUMNS_10 + TAIL_10);

  private static final FixedSql SNAPSHOT_96 =
      FixedSql.of(
          WAITERS
              + COLUMNS_96
              + " FROM pg_stat_activity a LEFT JOIN w ON w.pid = a.pid"
              + " WHERE a.pid <> pg_backend_pid()"
              + " AND (a.state IS DISTINCT FROM 'idle'"
              + " OR a.pid IN (SELECT b FROM w, unnest(w.blockers) AS b))"
              + " ORDER BY (a.wait_event_type = 'Lock') DESC NULLS LAST, a.xact_start NULLS LAST"
              + " LIMIT 2001");

  private static final FixedSql SNAPSHOT_96_WRAPPER =
      FixedSql.of(
          "WITH w AS (SELECT pid, pg_blocking_pids(pid) AS blockers"
              + " FROM argos.pg_stat_activity() WHERE wait_event_type = 'Lock') "
              + COLUMNS_96
              + " FROM argos.pg_stat_activity() a LEFT JOIN w ON w.pid = a.pid"
              + " WHERE a.pid <> pg_backend_pid()"
              + " AND (a.state IS DISTINCT FROM 'idle'"
              + " OR a.pid IN (SELECT b FROM w, unnest(w.blockers) AS b))"
              + " ORDER BY (a.wait_event_type = 'Lock') DESC NULLS LAST, a.xact_start NULLS LAST"
              + " LIMIT 2001");

  /** Creates the item. */
  public PostgresActivityItem(PostgresShared shared) {
    super(shared);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(10);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(5);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  Capability capability(PostgresProbe p) {
    if (!p.seesAllSessions()) {
      return Capability.degraded(Reasons.PG_MONITOR_MISSING, PostgresHints.monitor(p));
    }
    if (p.trackActivityQuerySize() < PostgresProbe.RECOMMENDED_QUERY_SIZE) {
      return Capability.degraded(Reasons.PG_QUERY_SIZE_SMALL, PostgresHints.querySize(p));
    }
    return Capability.available();
  }

  /** The snapshot statement for the server. */
  static FixedSql snapshotSql(PostgresProbe p) {
    if (p.v96()) {
      return p.wrapper(PostgresProbe.ACTIVITY_96) ? SNAPSHOT_96_WRAPPER : SNAPSHOT_96;
    }
    return p.versionNum() >= 140_000 ? SNAPSHOT_14 : SNAPSHOT_10;
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, PostgresProbe probe, PostgresTargetState state)
      throws SQLException {
    Instant at = context.clock().instant();
    List<Row> rows = sql.query(snapshotSql(probe), MAX_SESSIONS + 1, PostgresActivityItem::row);
    boolean truncated = rows.size() > MAX_SESSIONS;
    if (truncated) {
      rows = rows.subList(0, MAX_SESSIONS);
    }
    Instant dbNow = rows.isEmpty() ? null : rows.get(0).dbNow();
    Duration skew = dbNow == null ? Duration.ZERO : Duration.between(dbNow, at);
    boolean shift = skew.abs().compareTo(Duration.ofSeconds(1)) >= 0;
    int cutAt = Math.max(1, probe.trackActivityQuerySize() - 1);

    List<SessionSample> sessions = new ArrayList<>(rows.size());
    int hidden = 0;
    int active = 0;
    int waitingLock = 0;
    int idleInTx = 0;
    int cut = 0;
    double oldestXact = -1;
    Long oldestXmin = null;
    for (Row r : rows) {
      if (HIDDEN.equals(r.text())) {
        hidden++;
        continue;
      }
      boolean background = !"client backend".equals(r.backendType());
      SessionState st = state(r.state(), background);
      WaitGroup group =
          st == SessionState.ACTIVE ? PostgresWaitGroups.of(r.waitType(), r.waitEvent()) : null;
      String waitEvent =
          r.waitType() == null || r.waitType().isEmpty()
              ? null
              : r.waitEvent() == null ? r.waitType() : r.waitType() + ":" + r.waitEvent();
      boolean textCut =
          r.text() != null && (r.textBytes() >= cutAt || r.text().length() >= MAX_TEXT);
      if (textCut) {
        cut++;
      }
      String sourceId =
          r.queryId() == null || r.queryId() == 0L
              ? null
              : PostgresQueryMetricsItem.key(r.userId(), r.dbId(), r.queryId());
      List<String> blockedBy = new ArrayList<>();
      if (r.blockers() != null && !r.blockers().isEmpty()) {
        for (String b : r.blockers().split(",", -1)) {
          if (!b.isBlank()) {
            blockedBy.add(b.strip());
          }
        }
      }
      sessions.add(
          new SessionSample(
              Integer.toString(r.pid()),
              r.database(),
              r.user(),
              blankToNull(r.application()),
              r.client(),
              st,
              background,
              group,
              waitEvent,
              shift(r.xactStart(), shift, skew),
              shift(r.queryStart(), shift, skew),
              shift(r.stateChange(), shift, skew),
              sourceId,
              PostgresShared.redact(blankToNull(r.text())),
              textCut,
              blockedBy));
      if (!background) {
        if (st == SessionState.ACTIVE) {
          active++;
        } else if (st == SessionState.IDLE_IN_TRANSACTION) {
          idleInTx++;
        }
        if ("Lock".equals(r.waitType())) {
          waitingLock++;
        }
        if (r.xactStart() != null && dbNow != null) {
          double age = Duration.between(r.xactStart(), dbNow).toMillis() / 1000.0;
          oldestXact = Math.max(oldestXact, age);
        }
      }
      if (r.xminAge() != null && (oldestXmin == null || r.xminAge() > oldestXmin)) {
        oldestXmin = r.xminAge();
      }
    }
    context.dbm().activity(context.target(), new ActivitySnapshot(at, sessions, truncated));

    Points points = new Points(context.target().entityId(), at, state.counters);
    points.gauge("postgresql_active_queries", "1", active);
    points.gauge("postgresql_waiting_queries", "1", waitingLock);
    points.gauge("postgresql_idle_in_transaction_sessions", "1", idleInTx);
    points.gauge("postgresql_activity_xact_start_age", "s", oldestXact < 0 ? 0 : oldestXact);
    points.gauge("postgresql_activity_backend_xmin_age", "1", oldestXmin == null ? 0 : oldestXmin);
    context.metrics().write(points.list());

    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("sessions", Integer.toString(sessions.size()));
    facts.put("active", Integer.toString(active));
    facts.put("blocked", Integer.toString(waitingLock));
    if (hidden > 0) {
      facts.put("hidden_sessions", Integer.toString(hidden));
    }
    if (cut > 0) {
      facts.put("texts_cut", Integer.toString(cut));
    }
    if (shift) {
      facts.put("clock_skew_ms", Long.toString(skew.toMillis()));
    }
    if (truncated) {
      facts.put("truncated", "true");
    }
    return ItemResult.ok(facts);
  }

  /** The common state of a {@code pg_stat_activity.state}. */
  static SessionState state(@Nullable String state, boolean background) {
    if (state == null) {
      return background ? SessionState.ACTIVE : SessionState.OTHER;
    }
    return switch (state) {
      case "active" -> SessionState.ACTIVE;
      case "idle in transaction", "idle in transaction (aborted)" ->
          SessionState.IDLE_IN_TRANSACTION;
      case "idle" -> SessionState.IDLE;
      default -> SessionState.OTHER;
    };
  }

  private static @Nullable Instant shift(@Nullable Instant t, boolean shift, Duration skew) {
    return t == null || !shift ? t : t.plus(skew);
  }

  private static @Nullable String blankToNull(@Nullable String s) {
    return s == null || s.isEmpty() ? null : s;
  }

  private static Row row(ResultSet r) throws SQLException {
    return new Row(
        r.getInt(1),
        r.getString(2),
        r.getString(3),
        r.getString(4),
        r.getString(5),
        r.getString(6),
        r.getString(7),
        r.getString(8),
        r.getString(9),
        Cols.instant(r, 10),
        Cols.instant(r, 11),
        Cols.instant(r, 12),
        r.getLong(13),
        r.getLong(14),
        Cols.longOrNull(r, 15),
        r.getString(16),
        r.getLong(17),
        r.getString(18),
        Cols.instant(r, 19),
        Cols.longOrNull(r, 20));
  }

  private record Row(
      int pid,
      @Nullable String database,
      @Nullable String user,
      @Nullable String application,
      @Nullable String client,
      @Nullable String state,
      @Nullable String backendType,
      @Nullable String waitType,
      @Nullable String waitEvent,
      @Nullable Instant xactStart,
      @Nullable Instant queryStart,
      @Nullable Instant stateChange,
      long userId,
      long dbId,
      @Nullable Long queryId,
      @Nullable String text,
      long textBytes,
      @Nullable String blockers,
      @Nullable Instant dbNow,
      @Nullable Long xminAge) {}
}
