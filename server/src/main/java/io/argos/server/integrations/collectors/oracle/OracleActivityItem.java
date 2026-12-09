/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.collectors.Cols;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The Oracle item {@value #ID} (docs/21 sections 2 and 3.1, "활성 세션"): a sample of {@code V$SESSION}
 * every 10 seconds. Active Session History is not used (Diagnostics Pack, C-298): the collector
 * takes its own samples.
 *
 * <ul>
 *   <li>Sampled: user sessions running a call, user sessions holding a transaction between calls
 *       ({@code TADDR} set: idle in transaction, with the transaction's start from {@code
 *       V$TRANSACTION}), and every session that blocks another (also a background one); the
 *       collector's own session is left out. At most {@value #MAX_SESSIONS} sessions, active ones
 *       first.
 *   <li>Session id {@code SID,SERIAL#}; the blocker ({@code BLOCKING_SESSION}) the same way when it
 *       is on this instance (RAC: a blocker on another instance shows as its SID).
 *   <li>Wait: a session not in {@code WAITING} state is on CPU; otherwise its {@code WAIT_CLASS}
 *       and {@code EVENT} give the wait group ({@link OracleWaitGroups}).
 *   <li>Statement: the current statement, or the previous one between calls ({@code PREV_SQL_ID}),
 *       its text from {@code V$SQL} (cut at {@value OracleSql#SESSION_TEXT_LIMIT} characters) and
 *       its statistics row ({@code sql_id:plan_hash_value[:con_id]}).
 *   <li>Times are ages read from the database ({@code SYSDATE} minus the time, {@code
 *       LAST_CALL_ET}) subtracted from the collector's clock.
 * </ul>
 */
public final class OracleActivityItem extends OracleItem {

  /** The item id. */
  public static final String ID = "oracle_activity";

  /** Sessions per snapshot at most. */
  static final int MAX_SESSIONS = 1_000;

  /** A new item on {@code shared}. */
  public OracleActivityItem(OracleShared shared) {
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
  List<String> views() {
    return List.of("V$SESSION", "V$SQL", "V$TRANSACTION");
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    OracleProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    SqlSession sql = metered(context);
    Instant now = context.clock().instant();
    List<SessionSample> sessions =
        sql.query(
            probe.containerColumns() ? OracleSql.ACTIVITY_12 : OracleSql.ACTIVITY_11,
            MAX_SESSIONS,
            r -> sample(r, now, probe),
            MAX_SESSIONS);
    boolean truncated = sessions.size() >= MAX_SESSIONS;
    context.dbm().activity(context.target(), new ActivitySnapshot(now, sessions, truncated));
    int active = 0;
    int blocked = 0;
    int idleInTransaction = 0;
    for (SessionSample s : sessions) {
      if (s.state() == SessionState.ACTIVE) {
        active++;
      } else if (s.state() == SessionState.IDLE_IN_TRANSACTION) {
        idleInTransaction++;
      }
      if (!s.blockedBy().isEmpty()) {
        blocked++;
      }
    }
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("sessions", Integer.toString(sessions.size()));
    facts.put("active", Integer.toString(active));
    facts.put("blocked", Integer.toString(blocked));
    facts.put("idle_in_transaction", Integer.toString(idleInTransaction));
    if (truncated) {
      facts.put("truncated", "true");
    }
    return ItemResult.ok(facts);
  }

  /** One row of the activity statement as a sample. */
  static SessionSample sample(ResultSet r, Instant now, OracleProbe probe) throws SQLException {
    long sid = r.getLong(1);
    long serial = r.getLong(2);
    String type = r.getString(3);
    String status = r.getString(4);
    String program = r.getString(6);
    String module = r.getString(7);
    String event = r.getString(9);
    String waitClass = r.getString(10);
    String waitState = r.getString(11);
    Long blocker = Cols.longOrNull(r, 12);
    Long blockerSerial = Cols.longOrNull(r, 13);
    Long execAge = Cols.longOrNull(r, 14);
    Long lastCall = Cols.longOrNull(r, 15);
    Long txAge = Cols.longOrNull(r, 16);
    String sqlId = r.getString(17);
    Long plan = Cols.longOrNull(r, 18);
    String text = r.getString(19);
    String taddr = r.getString(20);
    Long con = Cols.longOrNull(r, 22);
    Integer conId = con == null ? null : con.intValue();

    SessionState state = state(status, taddr != null);
    boolean active = state == SessionState.ACTIVE;
    WaitGroup group = null;
    String waitEvent = null;
    if (active) {
      if ("WAITING".equals(waitState)) {
        group =
            OracleWaitGroups.idle(waitClass)
                ? WaitGroup.OTHER
                : OracleWaitGroups.of(waitClass, event);
        waitEvent = event;
      } else {
        group = WaitGroup.CPU;
      }
    }
    Instant stateSince = ago(now, lastCall);
    Instant statementStart = active ? (execAge != null ? ago(now, execAge) : stateSince) : null;
    List<String> blockedBy =
        blocker == null
            ? List.of()
            : List.of(
                blockerSerial == null ? Long.toString(blocker) : blocker + "," + blockerSerial);
    return new SessionSample(
        sid + "," + serial,
        probe.container(conId),
        r.getString(5),
        program != null ? program : module,
        r.getString(8),
        state,
        "BACKGROUND".equals(type),
        group,
        waitEvent,
        ago(now, txAge),
        statementStart,
        stateSince,
        plan == null ? null : sourceId(sqlId, plan, conId),
        cut(text, OracleSql.SESSION_TEXT_LIMIT),
        wasCut(text, OracleSql.SESSION_TEXT_LIMIT),
        blockedBy);
  }

  /** The common state of a {@code V$SESSION.STATUS}. */
  static SessionState state(@Nullable String status, boolean transaction) {
    if ("ACTIVE".equals(status)) {
      return SessionState.ACTIVE;
    }
    if ("INACTIVE".equals(status)) {
      return transaction ? SessionState.IDLE_IN_TRANSACTION : SessionState.IDLE;
    }
    return SessionState.OTHER;
  }

  private static @Nullable Instant ago(Instant now, @Nullable Long seconds) {
    return seconds == null || seconds < 0 ? null : now.minusSeconds(seconds);
  }
}
