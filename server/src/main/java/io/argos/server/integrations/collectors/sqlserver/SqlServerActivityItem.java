/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The SQL Server item {@value #ID} (docs/21 sections 3.1 and 3.4): a snapshot of the sessions every
 * 10 seconds from {@code sys.dm_exec_sessions}, {@code sys.dm_exec_requests}, {@code
 * sys.dm_exec_connections}, {@code sys.dm_os_waiting_tasks} and the transaction views.
 *
 * <ul>
 *   <li>Sampled: user sessions running a request (state ACTIVE, wait group from {@link
 *       SqlServerWaitGroups}, CPU while running or runnable), user sessions holding an open
 *       transaction between requests (IDLE_IN_TRANSACTION: they keep their locks), and any session
 *       that blocks another, also an idle one or a system task (then {@code background}). Sleeping
 *       sessions without a transaction are left out, and so is the monitoring session itself.
 *   <li>Blockers: {@code blocking_session_id} of the request and every blocker of its waiting tasks
 *       (a parallel request waits for several); negative ids (orphaned distributed transactions,
 *       recovery) are left out.
 *   <li>The text is the running statement (the slice of the batch at the request's offsets) or, for
 *       an idle session, its last batch, at most {@value SqlServerSql#SESSION_TEXT_LIMIT}
 *       characters; {@code sourceId} points at the statistics row of the running statement.
 *   <li>At most {@value #MAX_SESSIONS} sessions, requests first.
 * </ul>
 *
 * <p>Without the server state permission SQL Server shows only the login's own session, without an
 * error, so the item is unavailable then (the probe checks it explicitly, docs/21 section 5.2).
 */
public final class SqlServerActivityItem extends SqlServerItem {

  /** The item id. */
  public static final String ID = "sqlserver_activity";

  /** Sessions sampled at most. */
  static final int MAX_SESSIONS = 1_000;

  /** A new item on {@code shared}. */
  public SqlServerActivityItem(SqlServerShared shared) {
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
  Capability capability(SqlServerProbe probe) {
    return probe.serverState() ? Capability.available() : noServerState(probe);
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    SqlSession sql = metered(context);
    Instant at = context.clock().instant();
    List<SessionSample> sessions =
        sql.query(SqlServerSql.ACTIVITY, MAX_SESSIONS, SqlServerActivityItem::sample, MAX_SESSIONS);
    boolean truncated = sessions.size() >= MAX_SESSIONS;
    context.dbm().activity(context.target(), new ActivitySnapshot(at, sessions, truncated));
    int active = 0;
    int blocked = 0;
    for (SessionSample s : sessions) {
      if (s.state() == SessionState.ACTIVE) {
        active++;
      }
      if (!s.blockedBy().isEmpty()) {
        blocked++;
      }
    }
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("sessions", Integer.toString(sessions.size()));
    facts.put("active", Integer.toString(active));
    facts.put("blocked", Integer.toString(blocked));
    if (truncated) {
      facts.put("truncated", "true");
    }
    return ItemResult.ok(facts);
  }

  /** One session row of {@link SqlServerSql#ACTIVITY}. */
  static SessionSample sample(ResultSet r) throws SQLException {
    String sessionId = Integer.toString(r.getInt(1));
    boolean user = r.getBoolean(2);
    String requestStatus = r.getString(4);
    int openTransactions = r.getInt(15);
    boolean request = requestStatus != null;
    String status = request ? requestStatus.strip().toLowerCase(Locale.ROOT) : "";
    SessionState state;
    if (request) {
      state =
          switch (status) {
            case "running", "runnable", "suspended", "pending" -> SessionState.ACTIVE;
            default -> SessionState.OTHER;
          };
    } else {
      state = openTransactions > 0 ? SessionState.IDLE_IN_TRANSACTION : SessionState.IDLE;
    }
    String waitType = r.getString(9);
    if (waitType != null && waitType.isBlank()) {
      waitType = null;
    }
    WaitGroup group = null;
    String event = null;
    if (state == SessionState.ACTIVE) {
      if ("suspended".equals(status) && waitType != null) {
        group = SqlServerWaitGroups.of(waitType);
        event = waitType;
      } else {
        group = WaitGroup.CPU;
      }
    }
    Instant requestStart = SqlServerRows.utc(r, 12);
    Instant lastStart = SqlServerRows.utc(r, 13);
    Instant lastEnd = SqlServerRows.utc(r, 14);
    Instant transactionStart = SqlServerRows.utc(r, 16);
    String sourceId =
        request ? SqlServerRows.sourceId(r.getBytes(17), r.getBytes(18), r.getInt(19)) : null;
    String text = r.getString(21);
    boolean cut = SqlServerRows.wasCut(text, SqlServerSql.SESSION_TEXT_LIMIT);
    return new SessionSample(
        sessionId,
        r.getString(5),
        r.getString(6),
        blankToNull(r.getString(7)),
        blankToNull(r.getString(8)),
        state,
        !user,
        group,
        event,
        transactionStart,
        request ? requestStart : lastStart,
        request ? requestStart : lastEnd,
        sourceId,
        SqlServerRows.cut(text, SqlServerSql.SESSION_TEXT_LIMIT),
        cut,
        blockers(sessionId, Cols.longOrNull(r, 11), r.getString(20)));
  }

  /**
   * The blockers of a session: the request's and those of its waiting tasks, positive, not itself.
   */
  static List<String> blockers(String self, @Nullable Long requestBlocker, @Nullable String tasks) {
    Set<String> out = new LinkedHashSet<>();
    if (requestBlocker != null && requestBlocker > 0) {
      out.add(Long.toString(requestBlocker));
    }
    if (tasks != null) {
      for (String part : tasks.split(",", -1)) {
        String p = part.strip();
        if (!p.isEmpty() && p.chars().allMatch(Character::isDigit) && !p.equals("0")) {
          out.add(p);
        }
      }
    }
    out.remove(self);
    return new ArrayList<>(out);
  }

  private static @Nullable String blankToNull(@Nullable String s) {
    return s == null || s.isBlank() ? null : s.strip();
  }
}
