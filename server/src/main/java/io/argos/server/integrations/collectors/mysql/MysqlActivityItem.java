/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * {@code mysql_activity} (docs/21 section 3.1, "활성 세션"): a snapshot of the client sessions every 10
 * seconds: the running ones and the ones idle in an open transaction (the classic cause of purge
 * lag and lock waits), with their wait group, transaction and statement age, the statement and its
 * digest, and who blocks whom.
 *
 * <ul>
 *   <li>Sessions: {@code performance_schema.threads} (foreground client threads; the event
 *       scheduler, replication and binlog dump threads are left out) with the {@code program_name}
 *       connection attribute, the current statement ({@code events_statements_current}: its digest
 *       links the session to the statement statistics, {@code schema:digest}) and the current wait
 *       ({@code events_waits_current}). Without the Performance Schema: {@code
 *       information_schema.PROCESSLIST} (no waits, no digests).
 *   <li>Transactions: {@code information_schema.INNODB_TRX} (PROCESS): start time, and {@code LOCK
 *       WAIT}, the InnoDB row lock wait the Performance Schema has no instrument for.
 *   <li>Blocking, only while some session waits: row locks from {@code
 *       performance_schema.data_lock_waits} (8.0+) or {@code information_schema.INNODB_LOCK_WAITS}
 *       (5.6, 5.7); metadata locks from {@code performance_schema.metadata_locks} (when its
 *       instrument is on: the default from 8.0).
 *   <li>The wait group: a row lock wait is LOCK; else the current wait event ({@link
 *       MysqlWaitGroups#of}); else what the thread state tells ({@link MysqlWaitGroups#ofState});
 *       else, with the waits consumer off, OTHER ({@link MysqlWaitGroups#NOT_INSTRUMENTED}), never
 *       a guessed CPU; else CPU.
 *   <li>Times use the database's own clock against Argos' (no clock skew): ages, not timestamps,
 *       are read.
 * </ul>
 */
final class MysqlActivityItem extends MysqlItem {

  /** The item id. */
  static final String ID = "mysql_activity";

  /** Most sessions in a snapshot. */
  static final int MAX_SESSIONS = 1_000;

  /** Longest statement text passed. */
  static final int MAX_TEXT = 16_384;

  private static final String BUSY =
      "t.PROCESSLIST_COMMAND NOT IN ('Sleep', 'Daemon', 'Binlog Dump', 'Binlog Dump GTID',"
          + " 'Register Slave')";

  private static final String BUSY_OR_TRX =
      "("
          + BUSY
          + " OR t.PROCESSLIST_ID IN (SELECT trx_mysql_thread_id FROM"
          + " information_schema.INNODB_TRX))";

  /** Sessions of the Performance Schema: busy ones, and idle ones in a transaction (PROCESS). */
  static final FixedSql THREADS_TRX =
      FixedSql.of(threadsColumns("s.NESTING_EVENT_LEVEL") + BUSY_OR_TRX);

  /** Sessions of the Performance Schema without PROCESS: the busy ones. */
  static final FixedSql THREADS = FixedSql.of(threadsColumns("s.NESTING_EVENT_LEVEL") + BUSY);

  /**
   * {@link #THREADS_TRX} for MySQL 5.6 and MariaDB before 10.5: no {@code NESTING_EVENT_LEVEL}
   * (5.7.3; their stored programs' statements are not instrumented, one row per thread).
   */
  static final FixedSql THREADS_TRX_FLAT = FixedSql.of(threadsColumns("0") + BUSY_OR_TRX);

  /** {@link #THREADS} for MySQL 5.6 and MariaDB before 10.5. */
  static final FixedSql THREADS_FLAT = FixedSql.of(threadsColumns("0") + BUSY);

  /** The session columns of the Performance Schema; {@code nesting} is the 16th column. */
  private static String threadsColumns(String nesting) {
    return "SELECT t.THREAD_ID, t.PROCESSLIST_ID, t.PROCESSLIST_USER, t.PROCESSLIST_HOST,"
        + " t.PROCESSLIST_DB, t.PROCESSLIST_COMMAND, t.PROCESSLIST_STATE, t.PROCESSLIST_TIME,"
        + " LEFT(t.PROCESSLIST_INFO, 16385), a.ATTR_VALUE, s.DIGEST, s.CURRENT_SCHEMA,"
        + " s.SQL_TEXT, s.END_EVENT_ID IS NULL, w.EVENT_NAME, "
        + nesting
        + " FROM performance_schema.threads t"
        + " LEFT JOIN performance_schema.session_connect_attrs a ON a.PROCESSLIST_ID ="
        + " t.PROCESSLIST_ID AND a.ATTR_NAME = 'program_name'"
        + " LEFT JOIN performance_schema.events_statements_current s ON s.THREAD_ID ="
        + " t.THREAD_ID"
        + " LEFT JOIN performance_schema.events_waits_current w ON w.THREAD_ID = t.THREAD_ID AND"
        + " w.END_EVENT_ID IS NULL"
        + " WHERE t.TYPE = 'FOREGROUND' AND t.PROCESSLIST_ID IS NOT NULL AND t.PROCESSLIST_ID <>"
        + " CONNECTION_ID() AND t.PROCESSLIST_USER IS NOT NULL AND t.PROCESSLIST_USER NOT IN"
        + " ('system user', 'event_scheduler') AND ";
  }

  /**
   * Whether {@code events_statements_current} has {@code NESTING_EVENT_LEVEL}: MySQL from 5.7.3,
   * MariaDB from 10.5 (its Performance Schema is MySQL 5.7's from there).
   */
  static boolean nestingColumn(MysqlVersion v) {
    return v.mariadb() ? v.atLeast(10, 5, 0) : v.atLeast(5, 7, 3);
  }

  private static final String PROCESSLIST_COLUMNS =
      "SELECT NULL, ID, USER, HOST, DB, COMMAND, STATE, TIME, LEFT(INFO, 16385), NULL, NULL, NULL,"
          + " NULL, NULL, NULL, NULL FROM information_schema.PROCESSLIST WHERE ID <> CONNECTION_ID()"
          + " AND USER NOT IN ('system user', 'event_scheduler') AND ";

  private static final String BUSY_PL =
      "COMMAND NOT IN ('Sleep', 'Daemon', 'Binlog Dump', 'Binlog Dump GTID', 'Register Slave')";

  /** Sessions without the Performance Schema (PROCESS shows all, else the account's own). */
  static final FixedSql PROCESSLIST_TRX =
      FixedSql.of(
          PROCESSLIST_COLUMNS
              + "("
              + BUSY_PL
              + " OR ID IN (SELECT trx_mysql_thread_id FROM information_schema.INNODB_TRX))");

  static final FixedSql PROCESSLIST = FixedSql.of(PROCESSLIST_COLUMNS + BUSY_PL);

  /** Open InnoDB transactions with their ages in seconds (database clock). */
  static final FixedSql TRANSACTIONS =
      FixedSql.of(
          "SELECT trx_mysql_thread_id, trx_state, UNIX_TIMESTAMP(NOW(6)) -"
              + " UNIX_TIMESTAMP(trx_started) FROM information_schema.INNODB_TRX");

  /** Row lock waits, 8.0+: waiting and blocking processlist ids. */
  static final FixedSql LOCK_WAITS_80 =
      FixedSql.of(
          "SELECT rt.PROCESSLIST_ID, bt.PROCESSLIST_ID FROM performance_schema.data_lock_waits w"
              + " JOIN performance_schema.threads rt ON rt.THREAD_ID = w.REQUESTING_THREAD_ID"
              + " JOIN performance_schema.threads bt ON bt.THREAD_ID = w.BLOCKING_THREAD_ID");

  /** Row lock waits, 5.6 and 5.7. */
  static final FixedSql LOCK_WAITS_57 =
      FixedSql.of(
          "SELECT r.trx_mysql_thread_id, b.trx_mysql_thread_id FROM"
              + " information_schema.INNODB_LOCK_WAITS w JOIN information_schema.INNODB_TRX r ON"
              + " r.trx_id = w.requesting_trx_id JOIN information_schema.INNODB_TRX b ON b.trx_id ="
              + " w.blocking_trx_id");

  /** Metadata lock waits: pending requests and the granted locks of the same object. */
  static final FixedSql MDL_WAITS =
      FixedSql.of(
          "SELECT pt.PROCESSLIST_ID, gt.PROCESSLIST_ID FROM performance_schema.metadata_locks p"
              + " JOIN performance_schema.metadata_locks g ON g.OBJECT_TYPE = p.OBJECT_TYPE AND"
              + " g.OBJECT_SCHEMA <=> p.OBJECT_SCHEMA AND g.OBJECT_NAME <=> p.OBJECT_NAME AND"
              + " g.LOCK_STATUS = 'GRANTED' AND g.OWNER_THREAD_ID <> p.OWNER_THREAD_ID"
              + " JOIN performance_schema.threads pt ON pt.THREAD_ID = p.OWNER_THREAD_ID"
              + " JOIN performance_schema.threads gt ON gt.THREAD_ID = g.OWNER_THREAD_ID"
              + " WHERE p.LOCK_STATUS = 'PENDING' AND pt.PROCESSLIST_ID IS NOT NULL AND"
              + " gt.PROCESSLIST_ID IS NOT NULL");

  MysqlActivityItem(MysqlTargets targets) {
    super(targets);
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
  Capability capability(MysqlProbe probe) {
    if (!probe.performanceSchema()) {
      return Capability.degraded(
          Reasons.MYSQL_PERFORMANCE_SCHEMA_OFF,
          MysqlHints.performanceSchemaOff(probe)
              + " Until then sessions come from information_schema.PROCESSLIST, without waits.");
    }
    if (!probe.performanceSchemaReadable()) {
      return Capability.degraded(
          Reasons.PRIVILEGE_MISSING, MysqlHints.performanceSchemaGrant(probe));
    }
    if (!probe.process()) {
      return Capability.degraded(Reasons.MYSQL_PROCESS_MISSING, MysqlHints.process(probe));
    }
    List<String> off =
        MysqlQueryMetricsItem.missing(
            probe, MysqlProbe.STATEMENTS_CURRENT, MysqlProbe.WAITS_CURRENT);
    if (!off.isEmpty()) {
      return Capability.degraded(Reasons.MYSQL_CONSUMER_DISABLED, MysqlHints.consumers(probe, off));
    }
    return Capability.available();
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, MysqlProbe probe, MysqlTargets.State state)
      throws SQLException {
    Instant at = context.clock().instant();
    boolean ps = probe.performanceSchemaUsable();
    boolean nested = nestingColumn(probe.version());
    FixedSql sessions;
    if (ps) {
      sessions =
          probe.process()
              ? (nested ? THREADS_TRX : THREADS_TRX_FLAT)
              : (nested ? THREADS : THREADS_FLAT);
    } else {
      sessions = probe.process() ? PROCESSLIST_TRX : PROCESSLIST;
    }
    List<ThreadRow> rows = sql.query(sessions, MAX_SESSIONS * 4, ThreadRow::read);

    // One row per session: the outermost statement of a stored program's nested ones.
    Map<String, ThreadRow> threads = new LinkedHashMap<>();
    for (ThreadRow t : rows) {
      ThreadRow prior = threads.get(t.id);
      if (prior == null || t.nesting < prior.nesting) {
        threads.put(t.id, t);
      }
    }
    boolean truncated = threads.size() > MAX_SESSIONS;

    Map<String, Trx> trx = new HashMap<>();
    if (probe.process()) {
      for (Trx x : sql.query(TRANSACTIONS, SqlSession.MAX_ROWS, Trx::read)) {
        trx.putIfAbsent(x.id, x);
      }
    }

    Map<String, Set<String>> blockedBy = new HashMap<>();
    boolean rowWaits = trx.values().stream().anyMatch(Trx::lockWait);
    if (rowWaits) {
      boolean v80 = probe.version().mysql80();
      if (!v80 || ps) {
        try {
          edges(sql, v80 ? LOCK_WAITS_80 : LOCK_WAITS_57, blockedBy);
        } catch (SQLException e) {
          MysqlProbe.rethrowBroken(e);
          if (!MysqlProbe.refusedOrMissing(e)) {
            throw e;
          }
        }
      }
    }
    boolean mdlWaits =
        ps
            && probe.instruments().contains(MysqlProbe.MDL_INSTRUMENT)
            && threads.values().stream().anyMatch(ThreadRow::metadataLockWait);
    if (mdlWaits) {
      edges(sql, MDL_WAITS, blockedBy);
    }

    boolean waitsOn = ps && probe.consumer(MysqlProbe.WAITS_CURRENT);
    List<SessionSample> out = new ArrayList<>(Math.min(threads.size(), MAX_SESSIONS));
    int active = 0;
    int idleInTrx = 0;
    int blocked = 0;
    for (ThreadRow t : threads.values()) {
      if (out.size() >= MAX_SESSIONS) {
        break;
      }
      Trx x = trx.get(t.id);
      SessionSample s = t.sample(at, x, blockedBy.get(t.id), waitsOn, probe);
      if (s.state() == SessionState.IDLE) {
        continue;
      }
      if (s.state() == SessionState.ACTIVE) {
        active++;
      } else if (s.state() == SessionState.IDLE_IN_TRANSACTION) {
        idleInTrx++;
      }
      if (!s.blockedBy().isEmpty()) {
        blocked++;
      }
      out.add(s);
    }
    context.dbm().activity(context.target(), new ActivitySnapshot(at, out, truncated));

    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("sessions", Integer.toString(out.size()));
    facts.put("active", Integer.toString(active));
    facts.put("idle_in_transaction", Integer.toString(idleInTrx));
    facts.put("blocked", Integer.toString(blocked));
    facts.put("source", ps ? "performance_schema" : "processlist");
    if (truncated) {
      facts.put("truncated", "true");
    }
    return ItemResult.ok(facts);
  }

  private static void edges(SqlSession sql, FixedSql statement, Map<String, Set<String>> out)
      throws SQLException {
    for (String[] e :
        sql.query(
            statement, SqlSession.MAX_ROWS, r -> new String[] {r.getString(1), r.getString(2)})) {
      if (e[0] != null && e[1] != null && !e[0].equals(e[1])) {
        out.computeIfAbsent(e[0], k -> new LinkedHashSet<>()).add(e[1]);
      }
    }
  }

  /** A row of {@link #TRANSACTIONS}. */
  record Trx(String id, @Nullable String state, @Nullable Double ageSeconds) {
    static Trx read(ResultSet rs) throws SQLException {
      return new Trx(rs.getString(1), rs.getString(2), Cols.doubleOrNull(rs, 3));
    }

    boolean lockWait() {
      return "LOCK WAIT".equalsIgnoreCase(state);
    }
  }

  /** A row of the session statements. */
  record ThreadRow(
      String id,
      @Nullable String user,
      @Nullable String host,
      @Nullable String db,
      @Nullable String command,
      @Nullable String state,
      @Nullable Long time,
      @Nullable String info,
      @Nullable String program,
      @Nullable String digest,
      @Nullable String currentSchema,
      @Nullable String sqlText,
      boolean statementRunning,
      @Nullable String waitEvent,
      long nesting,
      boolean processlist) {

    static ThreadRow read(ResultSet rs) throws SQLException {
      boolean pl = rs.getObject(1) == null;
      Long nesting = Cols.longOrNull(rs, 16);
      return new ThreadRow(
          rs.getString(2),
          rs.getString(3),
          rs.getString(4),
          rs.getString(5),
          rs.getString(6),
          rs.getString(7),
          Cols.longOrNull(rs, 8),
          rs.getString(9),
          rs.getString(10),
          rs.getString(11),
          rs.getString(12),
          rs.getString(13),
          rs.getBoolean(14),
          rs.getString(15),
          nesting == null ? 0 : nesting,
          pl);
    }

    boolean metadataLockWait() {
      return state != null && state.toLowerCase(Locale.ROOT).contains("metadata lock");
    }

    SessionSample sample(
        Instant at,
        @Nullable Trx trx,
        @Nullable Set<String> blockers,
        boolean waitsOn,
        MysqlProbe probe) {
      String cmd = command == null ? "" : command;
      boolean sleeping = cmd.equalsIgnoreCase("Sleep");
      SessionState st;
      if (sleeping) {
        st = trx == null ? SessionState.IDLE : SessionState.IDLE_IN_TRANSACTION;
      } else if (BUSY_COMMANDS.contains(cmd.toLowerCase(Locale.ROOT))) {
        st = SessionState.ACTIVE;
      } else {
        st = SessionState.OTHER;
      }
      Instant stateSince = time == null || time < 0 ? null : at.minusSeconds(time);
      Instant trxStart =
          trx == null || trx.ageSeconds() == null
              ? null
              : at.minusMillis(Math.round(Math.max(0, trx.ageSeconds()) * 1000));

      WaitGroup group = null;
      String event = null;
      if (st == SessionState.ACTIVE) {
        WaitGroup byState = MysqlWaitGroups.ofState(state);
        if (trx != null && trx.lockWait()) {
          group = WaitGroup.LOCK;
          event = MysqlWaitGroups.ROW_LOCK_WAIT;
        } else if (waitEvent != null) {
          group = MysqlWaitGroups.of(waitEvent);
          event = waitEvent;
        } else if (byState != null) {
          group = byState;
          event = state;
        } else if (!waitsOn) {
          group = WaitGroup.OTHER;
          event = MysqlWaitGroups.NOT_INSTRUMENTED;
        } else {
          group = WaitGroup.CPU;
        }
      }

      String text = info;
      boolean cut = false;
      if (text == null && sqlText != null) {
        // The last statement of an idle session (its open transaction ran it), as the Performance
        // Schema kept it (cut at performance_schema_max_sql_text_length bytes).
        text = sqlText;
        cut = MysqlQueryMetricsItem.cut(sqlText, probe.maxSqlTextLength());
      }
      text = MysqlPasswords.redact(text);
      if (text != null && text.length() > MAX_TEXT) {
        text = text.substring(0, MAX_TEXT);
        cut = true;
      }
      String sourceId = digest == null ? null : MysqlQueryMetricsItem.key(currentSchema, digest);
      return new SessionSample(
          id,
          db,
          user,
          program,
          processlist ? hostOnly(host) : host,
          st,
          false,
          group,
          event,
          trxStart,
          st == SessionState.ACTIVE ? stateSince : null,
          stateSince,
          sourceId,
          text,
          cut,
          blockers == null ? List.of() : List.copyOf(blockers));
    }

    /** {@code information_schema.PROCESSLIST} gives {@code host:port}; threads give the host. */
    static @Nullable String hostOnly(@Nullable String host) {
      if (host == null) {
        return null;
      }
      int colon = host.lastIndexOf(':');
      if (colon > 0 && host.indexOf(':') == colon && host.substring(colon + 1).matches("\\d+")) {
        return host.substring(0, colon);
      }
      return host;
    }
  }

  /** Commands of a session that works for its client. */
  static final Set<String> BUSY_COMMANDS =
      Set.of(
          "query",
          "execute",
          "fetch",
          "prepare",
          "long data",
          "close stmt",
          "reset stmt",
          "set option",
          "field list",
          "init db",
          "statistics",
          "change user",
          "processlist",
          "refresh",
          "binlog dump",
          "table dump");
}
