/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.ConnTrack;
import io.argos.agent.bootstrap.DictKind;
import io.argos.agent.bootstrap.FetchState;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.SqlState;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.trace.Dictionary;
import io.argos.agent.core.trace.StepBuffer;
import io.argos.agent.core.trace.TraceClock;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.Transaction;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The JDBC resource tracker against the real tracer (10 §20.1, ADR-0011 C-309 to C-312): the
 * judgments of the six kinds through the core API the JDBC helper calls, the registry and per
 * transaction bounds, the {@code argos-watch} sweep under a fake clock, the acquisition stacks and
 * their guards, the metrics and the kill switch. The advice side is {@code ConnTrackTest} (jdbc
 * module) and {@code JdbcResourcePoolTest} (pool module, real pools over H2).
 */
@Tag("req:F-A03")
@Tag("req:C-309")
class JdbcLeakTrackerTest {
  private final List<Transaction> ended =
      Collections.synchronizedList(new ArrayList<Transaction>());
  private final Dictionary dictionary = new Dictionary();
  private final FakeClock clock = new FakeClock();
  private final List<String> events = new ArrayList<String>();
  private TracerImpl core;
  private JdbcLeakTracker tracker;
  private long poolId;

  /** A clock the test moves; wall time follows it. */
  static final class FakeClock implements TraceClock {
    final AtomicLong nanos = new AtomicLong(TimeUnit.HOURS.toNanos(1));

    @Override
    public long nanoTime() {
      return nanos.get();
    }

    @Override
    public long currentTimeMillis() {
      return 1_765_000_000_000L + TimeUnit.NANOSECONDS.toMillis(nanos.get());
    }

    void advance(long millis) {
      nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    }
  }

  @BeforeEach
  void setUp() {
    core =
        TracerImpl.builder()
            .dictionary(dictionary)
            .sink(
                new TracerImpl.Sink() {
                  @Override
                  public void accept(Transaction tx) {
                    ended.add(tx);
                  }
                })
            .clock(clock)
            // No random profiles: the forced profiles of C-310 are counted exactly.
            .sampler(
                new io.argos.agent.core.trace.Sampler(
                    1_000, Collections.<String, Integer>emptyMap(), 0.0))
            .retainSteps(true)
            .maxSteps(1000)
            .errorThreshold(100)
            .build();
    tracker = core.jdbcLeaks();
    poolId = dictionary.id(DictKind.POOL, "HikariPool-orders");
  }

  @AfterEach
  void restoreFlags() {
    TraceContext leftover = core.current();
    if (leftover != null) {
      core.end(leftover, 0, null, null, null, clock.nanoTime());
    }
    ConnTrack.enabled = true;
    ConnTrack.fetchExcessRows = JdbcLeakSettings.DEFAULTS.fetchExcessRows();
  }

  private TraceContext begin() {
    return core.begin(Kind.HTTP, "GET /api/orders", clock.nanoTime());
  }

  private Transaction end(TraceContext ctx) {
    int before = ended.size();
    core.end(ctx, 200, null, null, null, clock.nanoTime());
    assertThat(ended).hasSize(before + 1);
    return ended.get(before);
  }

  private ConnTrack borrow(TraceContext ctx, Object connection) {
    return core.jdbcBorrow(ctx, "dataSource", connection, poolId, 0L, -1, clock.nanoTime());
  }

  private static List<Integer> issueKinds(Transaction tx) {
    List<Integer> kinds = new ArrayList<Integer>();
    StepBuffer steps = tx.steps();
    for (int i = 0; i < steps.size(); i++) {
      if (steps.type(i) == StepType.JDBC_ISSUE) {
        kinds.add(steps.status(i));
      }
    }
    return kinds;
  }

  private static int issueIndex(Transaction tx, int kind) {
    StepBuffer steps = tx.steps();
    for (int i = 0; i < steps.size(); i++) {
      if (steps.type(i) == StepType.JDBC_ISSUE && steps.status(i) == kind) {
        return i;
      }
    }
    return -1;
  }

  private static SqlState statement(ConnTrack track, long sqlId) {
    SqlState state = new SqlState();
    state.sqlId = sqlId;
    state.execSqlId = sqlId;
    state.txId = track.txId;
    state.seq = -1;
    track.statementOpened(state, Thread.currentThread().getId());
    return state;
  }

  // --- CONNECTION_NOT_CLOSED (T-AG-100) -------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-100a a borrow open at the end of its transaction: one CONNECTION_NOT_CLOSED step"
          + " (name = POOL, start = borrow, elapsed = held), its flag bit and the pool counter")
  void notClosedAtEnd() {
    TraceContext ctx = begin();
    Object connection = new Object();
    ConnTrack track = borrow(ctx, connection);
    assertThat(track).isNotNull();
    assertThat(track.txId).isEqualTo(ctx.txId);
    clock.advance(250);
    Transaction tx = end(ctx);
    assertThat(issueKinds(tx)).containsExactly(ConnTrack.CONNECTION_NOT_CLOSED);
    int i = issueIndex(tx, ConnTrack.CONNECTION_NOT_CLOSED);
    assertThat(tx.steps().nameId(i)).isEqualTo(poolId);
    assertThat(tx.steps().elapsedNanos(i)).isEqualTo(TimeUnit.MILLISECONDS.toNanos(250));
    assertThat(tx.jdbcIssueFlags()).isEqualTo(ConnTrack.bit(ConnTrack.CONNECTION_NOT_CLOSED));
    assertThat(tracker.issues("HikariPool-orders", ConnTrack.CONNECTION_NOT_CLOSED)).isOne();
    assertThat(track.isOpen()).as("still lent: the registry keeps it").isTrue();
    assertThat(tracker.tracked()).isOne();
    // The later close judges nothing again (its transaction ended).
    core.jdbcReturn(track);
    assertThat(tracker.tracked()).isZero();
    assertThat(tracker.issues("HikariPool-orders", ConnTrack.CONNECTION_NOT_CLOSED)).isOne();
  }

  @Test
  @DisplayName("T-AG-100b a returned borrow: no step, no flag, the registry slot is free")
  void returnedIsClean() {
    TraceContext ctx = begin();
    ConnTrack track = borrow(ctx, new Object());
    core.jdbcReturn(track);
    core.jdbcReturn(track);
    Transaction tx = end(ctx);
    assertThat(issueKinds(tx)).isEmpty();
    assertThat(tx.jdbcIssueFlags()).isZero();
    assertThat(tracker.tracked()).isZero();
    assertThat(tracker.metrics())
        .doesNotContainKey(
            "jdbc_resource_issues_total{kind=\"connection_not_closed\",pool=\"HikariPool-orders\"}");
  }

  @Test
  @DisplayName(
      "T-AG-100c a borrow of another thread of the transaction, or one handed to another thread,"
          + " is not reported at the end")
  void otherThreadsAreExcluded() throws Exception {
    final TraceContext ctx = begin();
    final ConnTrack[] fromWorker = new ConnTrack[1];
    final Object workerConnection = new Object();
    Thread worker =
        new Thread(
            new Runnable() {
              @Override
              public void run() {
                fromWorker[0] = borrow(ctx, workerConnection);
              }
            });
    worker.start();
    worker.join();
    ConnTrack handed = borrow(ctx, new Object());
    SqlState used = new SqlState();
    handed.statementOpened(used, worker.getId());
    assertThat(handed.handedOff).isTrue();
    Transaction tx = end(ctx);
    assertThat(fromWorker[0]).isNotNull();
    assertThat(issueKinds(tx)).isEmpty();
    assertThat(tx.jdbcIssueFlags()).isZero();
  }

  // --- STATEMENT / RESULTSET (T-AG-101) -------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-101a/b/c open statements of this borrow at its return: STATEMENT_NOT_CLOSED with their"
          + " count; an open result set of an open statement: RESULTSET_NOT_CLOSED; a closed"
          + " statement counts neither")
  void statementsAtReturn() {
    TraceContext ctx = begin();
    ConnTrack track = borrow(ctx, new Object());
    long select = core.sqlId("select * from orders", 0L);
    SqlState open = statement(track, select);
    SqlState withRows = statement(track, select);
    FetchState fetch = new FetchState(-1, ctx.txId);
    withRows.fetch = fetch;
    SqlState closed = statement(track, select);
    closed.closed = true;
    track.statementClosed(closed);
    ConnTrack other = borrow(ctx, new Object());
    statement(other, select);
    core.jdbcReturn(track);
    Transaction tx = end(ctx);
    int s = issueIndex(tx, ConnTrack.STATEMENT_NOT_CLOSED);
    int r = issueIndex(tx, ConnTrack.RESULTSET_NOT_CLOSED);
    assertThat(s).isNotNegative();
    assertThat(r).isNotNegative();
    assertThat(tx.steps().rows(s)).as("open statements of this borrow").isEqualTo(2);
    assertThat(tx.steps().rows(r)).isOne();
    assertThat(dictionary.text(tx.steps().nameId(s))).isEqualTo("select * from orders");
    assertThat(open.closed).isFalse();
    // The other borrow is open at the end: its own issue, not a statement issue of the first.
    assertThat(issueKinds(tx))
        .containsExactlyInAnyOrder(
            ConnTrack.STATEMENT_NOT_CLOSED,
            ConnTrack.RESULTSET_NOT_CLOSED,
            ConnTrack.CONNECTION_NOT_CLOSED);
  }

  // --- COMMIT_MISSING (T-AG-102) ----------------------------------------------------------------

  private ConnTrack dirtyBorrow(TraceContext ctx, Object dataSource) {
    ConnTrack track =
        core.jdbcBorrow(ctx, dataSource, new Object(), poolId, 0L, -1, clock.nanoTime());
    track.autoCommitSet(false);
    SqlState insert = statement(track, core.sqlId("insert into t values (?)", 0L));
    core.jdbcExecuted(insert, 3);
    insert.closed = true;
    track.statementClosed(insert);
    return track;
  }

  @Test
  @DisplayName(
      "T-AG-102a/b/c/d auto-commit off + a write + return: COMMIT_MISSING (parent = the write);"
          + " reads only, commit, rollback or setAutoCommit(true) afterwards: none")
  void commitMissing() {
    TraceContext ctx = begin();
    ConnTrack missing = dirtyBorrow(ctx, "dataSource");
    assertThat(missing.dirty).isTrue();
    assertThat(missing.dirtySeq).isEqualTo(3);
    core.jdbcReturn(missing);

    ConnTrack reads = borrow(ctx, new Object());
    reads.autoCommitSet(false);
    SqlState select = statement(reads, core.sqlId("select id from t", 0L));
    core.jdbcExecuted(select, 4);
    assertThat(reads.dirty).as("a read").isFalse();
    select.closed = true;
    reads.statementClosed(select);
    core.jdbcReturn(reads);

    ConnTrack committed = dirtyBorrow(ctx, "dataSource");
    committed.clean();
    core.jdbcReturn(committed);

    ConnTrack switchedOn = dirtyBorrow(ctx, "dataSource");
    switchedOn.autoCommitSet(true);
    core.jdbcReturn(switchedOn);

    Transaction tx = end(ctx);
    assertThat(issueKinds(tx)).containsExactly(ConnTrack.COMMIT_MISSING);
    int i = issueIndex(tx, ConnTrack.COMMIT_MISSING);
    assertThat(tx.steps().nameId(i)).isEqualTo(poolId);
    assertThat(tracker.issues("HikariPool-orders", ConnTrack.COMMIT_MISSING)).isOne();
  }

  @Test
  @DisplayName(
      "T-AG-102e/f/g/h pool default auto-commit unknown: no judgment; XA/JTA data sources (the"
          + " six prefixes, javax.sql.XADataSource), ignore-pools and commit-missing.enabled=false"
          + " exclude it")
  void commitMissingExclusions() {
    assertThat(JdbcLeakTracker.XA_DATA_SOURCES).hasSize(7);
    for (String prefix : JdbcLeakTracker.XA_DATA_SOURCES) {
      assertThat(JdbcLeakTracker.xaClassName(prefix + "jdbc.AtomikosDataSourceBean"))
          .as(prefix)
          .isTrue();
    }
    assertThat(JdbcLeakTracker.isXa(new Xa())).isTrue();
    assertThat(JdbcLeakTracker.isXa("com.zaxxer.hikari.HikariDataSource")).isFalse();

    TraceContext ctx = begin();
    ConnTrack unknown = borrow(ctx, new Object());
    assertThat(unknown.autoCommit).isEqualTo(ConnTrack.AUTOCOMMIT_UNKNOWN);
    SqlState write = statement(unknown, core.sqlId("update t set a = 1", 0L));
    core.jdbcExecuted(write, 2);
    assertThat(unknown.dirty).as("auto-commit not observed off").isFalse();
    write.closed = true;
    unknown.statementClosed(write);
    core.jdbcReturn(unknown);
    // A known XA data source class: the first borrow of its own pool caches the fact.
    long xaPool = dictionary.id(DictKind.POOL, "xa-pool");
    ConnTrack xa = core.jdbcBorrow(ctx, new Xa(), new Object(), xaPool, 0L, -1, clock.nanoTime());
    assertThat(xa.noCommitCheck).isTrue();
    xa.autoCommitSet(false);
    SqlState xaWrite = statement(xa, core.sqlId("delete from t", 0L));
    core.jdbcExecuted(xaWrite, 2);
    xaWrite.closed = true;
    xa.statementClosed(xaWrite);
    core.jdbcReturn(xa);
    Transaction tx = end(ctx);
    assertThat(issueKinds(tx)).isEmpty();

    tracker.settings(
        new JdbcLeakSettings(
            true, 60_000, 1, true, Arrays.asList("HikariPool-orders"), 60, 10_000));
    TraceContext ignored = begin();
    core.jdbcReturn(dirtyBorrow(ignored, "dataSource"));
    assertThat(issueKinds(end(ignored))).isEmpty();

    tracker.settings(
        new JdbcLeakSettings(true, 60_000, 1, false, Collections.<String>emptyList(), 60, 10_000));
    TraceContext off = begin();
    core.jdbcReturn(dirtyBorrow(off, "dataSource"));
    assertThat(issueKinds(end(off))).isEmpty();
  }

  /** An XA data source (the interface only). */
  private static final class Xa implements javax.sql.XADataSource {
    @Override
    public javax.sql.XAConnection getXAConnection() {
      return null;
    }

    @Override
    public javax.sql.XAConnection getXAConnection(String user, String password) {
      return null;
    }

    @Override
    public java.io.PrintWriter getLogWriter() {
      return null;
    }

    @Override
    public void setLogWriter(java.io.PrintWriter out) {}

    @Override
    public void setLoginTimeout(int seconds) {}

    @Override
    public int getLoginTimeout() {
      return 0;
    }

    @Override
    public java.util.logging.Logger getParentLogger() {
      return null;
    }
  }

  // --- FETCH_EXCESS (T-AG-104) ----------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-104a/b the row count reaching jdbc.fetch.excess-rows marks the fetch; it is recorded"
          + " once when the fetch is reported (rows = the fetched rows, name = the SQL)")
  void fetchExcess() {
    tracker.settings(
        new JdbcLeakSettings(true, 60_000, 1, true, Collections.<String>emptyList(), 60, 100));
    assertThat(ConnTrack.fetchExcessRows).isEqualTo(100);
    TraceContext ctx = begin();
    FetchState fetch = new FetchState(-1, ctx.txId);
    fetch.sqlId = core.sqlId("select * from big", 0L);
    fetch.excessAt = ConnTrack.fetchExcessRows;
    for (int i = 0; i < 150; i++) {
      fetch.row(true);
    }
    fetch.row(false);
    assertThat(fetch.excess).isTrue();
    assertThat(fetch.markReported()).isTrue();
    core.jdbcFetchExcess(ctx, fetch, clock.nanoTime());
    FetchState small = new FetchState(-1, ctx.txId);
    small.excessAt = ConnTrack.fetchExcessRows;
    for (int i = 0; i < 99; i++) {
      small.row(true);
    }
    assertThat(small.excess).isFalse();
    Transaction tx = end(ctx);
    assertThat(issueKinds(tx)).containsExactly(ConnTrack.FETCH_EXCESS);
    int i = issueIndex(tx, ConnTrack.FETCH_EXCESS);
    assertThat(tx.steps().rows(i)).isEqualTo(150);
    assertThat(dictionary.text(tx.steps().nameId(i))).isEqualTo("select * from big");
  }

  @Test
  @DisplayName("T-AG-104c jdbc.fetch.excess-rows accepts 100 to 10,000,000 (config key range)")
  void fetchExcessRange() {
    io.argos.agent.core.config.KeySpec spec =
        io.argos.agent.core.config.ConfigKeys.spec(
            io.argos.agent.core.config.ConfigKeys.JDBC_FETCH_EXCESS_ROWS);
    assertThat(spec.min()).isEqualTo(100L);
    assertThat(spec.max()).isEqualTo(10_000_000L);
    assertThat(spec.defaultValue()).isEqualTo("10000");
  }

  // --- CONNECTION_HELD_LONG (T-AG-105) --------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-105a/b argos-watch marks a borrow over the threshold once (counted, gauge); the step"
          + " is written by the application thread at the return")
  void heldLongInTransaction() {
    TraceContext ctx = begin();
    ConnTrack track = borrow(ctx, new Object());
    clock.advance(59_000);
    tracker.sweep();
    assertThat(track.heldLong).isFalse();
    clock.advance(2_000);
    tracker.sweep();
    assertThat(track.heldLong).isTrue();
    assertThat(tracker.metrics())
        .containsEntry("jdbc_connections_held_long{pool=\"HikariPool-orders\"}", 1L)
        .containsEntry(
            "jdbc_resource_issues_total{kind=\"connection_held_long\",pool=\"HikariPool-orders\"}",
            1L);
    tracker.sweep();
    assertThat(tracker.issues("HikariPool-orders", ConnTrack.CONNECTION_HELD_LONG))
        .as("once per borrow")
        .isOne();
    StepBuffer running = ((Transaction) ctx.coreRef).steps();
    assertThat(running.size()).as("no step from argos-watch (DSN-10-23)").isZero();
    core.jdbcReturn(track);
    Transaction tx = end(ctx);
    assertThat(issueKinds(tx)).containsExactly(ConnTrack.CONNECTION_HELD_LONG);
    tracker.sweep();
    assertThat(tracker.metrics())
        .containsEntry("jdbc_connections_held_long{pool=\"HikariPool-orders\"}", 0L);
  }

  @Test
  @DisplayName(
      "T-AG-105c borrows outside a transaction over the threshold: JDBC_LEAK_SUSPECTED at most once"
          + " a minute, with the pool, the longest hold and the count of the minute")
  void leakEventOutsideTransactions() {
    JdbcLeakTracker withEvents =
        new JdbcLeakTracker(
            new JdbcLeakTrackerTestRecorder(dictionary),
            JdbcLeakSettings.DEFAULTS,
            clock,
            null,
            new JdbcLeakTracker.Events() {
              @Override
              public void leakSuspected(String detail) {
                events.add(detail);
              }
            });
    Object first = new Object();
    Object second = new Object();
    Object third = new Object();
    withEvents.borrow(null, "ds", first, poolId, 0L, -1, clock.nanoTime());
    clock.advance(30_000);
    withEvents.borrow(null, "ds", second, poolId, 0L, -1, clock.nanoTime());
    withEvents.borrow(null, "ds", third, poolId, 0L, -1, clock.nanoTime());
    clock.advance(40_500);
    withEvents.sweep();
    assertThat(events).containsExactly("HikariPool-orders held=70s count=1");
    clock.advance(30_000);
    withEvents.sweep();
    assertThat(events).as("the next two wait for the minute").hasSize(1);
    clock.advance(30_000);
    withEvents.sweep();
    assertThat(events).hasSize(2);
    assertThat(events.get(1)).isEqualTo("HikariPool-orders held=70s count=2");
    assertThat(third).isNotNull();
    assertThat(first).isNotNull();
    assertThat(second).isNotNull();
  }

  @Test
  @DisplayName(
      "T-AG-105d a borrow collected without close: argos-watch frees its slot and counts it as"
          + " connection_not_closed (where=gc)")
  void collectedBorrow() throws Exception {
    WeakReference<Object> ref = abandonedBorrow();
    assertThat(tracker.tracked()).isOne();
    for (int i = 0; i < 50 && ref.get() != null; i++) {
      System.gc();
      Thread.sleep(20);
    }
    assertThat(ref.get()).isNull();
    tracker.sweep();
    assertThat(tracker.tracked()).isZero();
    assertThat(tracker.issues("HikariPool-orders", ConnTrack.CONNECTION_NOT_CLOSED)).isOne();
    assertThat(tracker.metrics()).containsEntry(JdbcLeakTracker.GC_COUNTER, 1L);
  }

  /** A borrow whose connection object nothing but the borrow's weak reference keeps. */
  private WeakReference<Object> abandonedBorrow() {
    Object connection = new Object();
    borrow(null, connection);
    return new WeakReference<Object>(connection);
  }

  // --- bounds (T-AG-106) ----------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-106a a full registry (1,024 borrows) only counts argos_agent_jdbc_track_overflow_total")
  void registryOverflow() {
    List<Object> held = new ArrayList<Object>();
    for (int i = 0; i < JdbcLeakTracker.REGISTRY_SLOTS; i++) {
      Object connection = new Object();
      held.add(connection);
      assertThat(borrow(null, connection)).isNotNull();
    }
    assertThat(borrow(null, new Object())).isNull();
    assertThat(tracker.overflowTotal()).isOne();
    assertThat(tracker.metrics()).containsEntry(JdbcLeakTracker.OVERFLOW_COUNTER, 1L);
    assertThat(held).hasSize(JdbcLeakTracker.REGISTRY_SLOTS);
  }

  @Test
  @DisplayName(
      "T-AG-106b/c a transaction keeps 8 borrows (more are only counted) and writes at most 8"
          + " JDBC_ISSUE steps; flags and counters still count every issue; a borrow keeps 8"
          + " statement slots and counts the rest")
  void perTransactionBounds() {
    TraceContext ctx = begin();
    List<Object> connections = new ArrayList<Object>();
    for (int i = 0; i < 10; i++) {
      Object connection = new Object();
      connections.add(connection);
      borrow(ctx, connection);
    }
    ConnTrack statements = borrow(ctx, new Object());
    for (int i = 0; i < 12; i++) {
      statement(statements, core.sqlId("select " + i, 0L));
    }
    assertThat(statements.openStatements).isEqualTo(12);
    assertThat(statements.statements).hasSize(ConnTrack.MAX_STATEMENTS);
    for (int i = 0; i < 12; i++) {
      FetchState fetch = new FetchState(-1, ctx.txId);
      fetch.excess = true;
      fetch.rows = 20_000;
      fetch.markReported();
      core.jdbcFetchExcess(ctx, fetch, clock.nanoTime());
    }
    Transaction tx = end(ctx);
    assertThat(issueKinds(tx)).hasSize(JdbcTxState.MAX_STEPS);
    assertThat(tx.jdbcIssueFlags())
        .isEqualTo(
            ConnTrack.bit(ConnTrack.FETCH_EXCESS) | ConnTrack.bit(ConnTrack.CONNECTION_NOT_CLOSED));
    assertThat(tracker.issues("HikariPool-orders", ConnTrack.CONNECTION_NOT_CLOSED))
        .as("8 kept borrows of 11 are judged at the end")
        .isEqualTo(8);
    assertThat(tracker.issues(JdbcLeakTracker.UNKNOWN_POOL, ConnTrack.FETCH_EXCESS)).isEqualTo(12);
    assertThat(connections).hasSize(10);
  }

  // --- acquisition stacks (T-AG-107) ----------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-107a/b/c capture-stack off: none; on-leak: after a leak of the pool its next borrows;"
          + " sampled: every 100th borrow")
  void stackModes() {
    tracker.settings(
        new JdbcLeakSettings(
            true,
            60_000,
            JdbcLeakSettings.STACK_OFF,
            true,
            Collections.<String>emptyList(),
            60,
            10_000));
    TraceContext ctx = begin();
    ConnTrack off = borrow(ctx, new Object());
    assertThat(off.stack).isNull();
    core.jdbcReturn(off);
    end(ctx);
    tracker.settings(JdbcLeakSettings.DEFAULTS);
    TraceContext before = begin();
    ConnTrack quiet = borrow(before, new Object());
    assertThat(quiet.stack).as("on-leak: no leak yet").isNull();
    core.jdbcReturn(quiet);
    end(before);
    TraceContext leaking = begin();
    borrow(leaking, new Object());
    end(leaking);
    TraceContext after = begin();
    clock.advance(1_000);
    ConnTrack captured = borrow(after, new Object());
    assertThat(captured.stack).as("armed by the leak").isNotEmpty();
    core.jdbcReturn(captured);
    end(after);

    tracker.settings(
        new JdbcLeakSettings(
            true,
            60_000,
            JdbcLeakSettings.STACK_SAMPLED,
            true,
            Collections.<String>emptyList(),
            60,
            10_000));
    long otherPool = dictionary.id(DictKind.POOL, "sampled-pool");
    int withStack = 0;
    for (int i = 0; i < 300; i++) {
      clock.advance(200);
      ConnTrack track =
          core.jdbcBorrow(null, "ds", new Object(), otherPool, 0L, -1, clock.nanoTime());
      withStack += track.stack == null ? 0 : 1;
      core.jdbcReturn(track);
    }
    assertThat(withStack).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "T-AG-107d the stack skips the leading agent, JDK, pool, driver and Spring data source frames"
          + " and keeps the next 30 as FRAME ids")
  void stackFrames() {
    List<StackTraceElement> frames = new ArrayList<StackTraceElement>();
    frames.add(new StackTraceElement("java.lang.Thread", "getStackTrace", "Thread.java", 1));
    frames.add(new StackTraceElement("io.argos.agent.core.jdbc.X", "capture", "X.java", 1));
    frames.add(
        new StackTraceElement("com.zaxxer.hikari.HikariDataSource", "getConnection", "H", 1));
    frames.add(
        new StackTraceElement(
            "org.springframework.jdbc.datasource.DataSourceUtils", "doGetConnection", "D", 1));
    for (int i = 0; i < 40; i++) {
      frames.add(new StackTraceElement("com.example.shop.Orders", "load" + i, "Orders.java", i));
    }
    long[] ids = tracker.frames(frames.toArray(new StackTraceElement[0]));
    assertThat(ids).hasSize(JdbcLeakTracker.STACK_FRAMES);
    assertThat(dictionary.text(ids[0])).isEqualTo("com.example.shop.Orders.load0(Orders.java:0)");
    assertThat(dictionary.kind(ids[0])).isEqualTo(DictKind.FRAME);
    assertThat(JdbcLeakTracker.skipped("org.h2.jdbc.JdbcConnection")).isTrue();
    assertThat(JdbcLeakTracker.skipped("com.example.Repo")).isFalse();
  }

  @Test
  @DisplayName(
      "T-AG-107e at most 10 captures a second; captures costing more than 0.5% of the process CPU"
          + " in a minute stop for 10 minutes (counted, WARN once)")
  void stackLimits() {
    final AtomicLong cpu = new AtomicLong(0);
    JdbcLeakTracker guarded =
        new JdbcLeakTracker(
            new JdbcLeakTrackerTestRecorder(dictionary),
            new JdbcLeakSettings(
                true,
                60_000,
                JdbcLeakSettings.STACK_SAMPLED,
                true,
                Collections.<String>emptyList(),
                60,
                10_000),
            clock,
            new java.util.function.LongSupplier() {
              @Override
              public long getAsLong() {
                return cpu.get();
              }
            },
            null);
    guarded.sweep();
    int captured = 0;
    for (int i = 0; i < 3_000; i++) {
      ConnTrack track = guarded.borrow(null, "ds", new Object(), poolId, 0L, -1, clock.nanoTime());
      captured += track.stack == null ? 0 : 1;
      guarded.returned(track, null);
    }
    assertThat(captured).as("30 samples in the same second, at most 10").isEqualTo(10);
    clock.advance(61_000);
    cpu.set(1_000L);
    guarded.sweep();
    assertThat(guarded.stackCapturesOff()).as("1 us of CPU in a minute").isTrue();
    assertThat(guarded.metrics()).containsEntry(JdbcLeakTracker.STACK_DISABLED_COUNTER, 1L);
    clock.advance(1_000);
    int whileOff = 0;
    for (int i = 0; i < 300; i++) {
      ConnTrack track = guarded.borrow(null, "ds", new Object(), poolId, 0L, -1, clock.nanoTime());
      whileOff += track.stack == null ? 0 : 1;
      guarded.returned(track, null);
    }
    assertThat(whileOff).isZero();
    clock.advance(TimeUnit.MINUTES.toMillis(10));
    guarded.sweep();
    assertThat(guarded.stackCapturesOff()).isFalse();
  }

  // --- metrics (T-AG-109) ---------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-109a/b/c jdbc_resource_issues_total{kind,pool} per kind (lower case), the held gauge"
          + " per pool, and pools beyond 16 share _other_")
  void metricsByPool() {
    for (int i = 0; i < JdbcLeakTracker.MAX_POOLS + 2; i++) {
      long id = dictionary.id(DictKind.POOL, "pool-" + i);
      TraceContext ctx = begin();
      core.jdbcBorrow(ctx, "ds", new Object(), id, 0L, -1, clock.nanoTime());
      end(ctx);
    }
    Map<String, Long> metrics = tracker.metrics();
    assertThat(metrics)
        .containsEntry(
            "jdbc_resource_issues_total{kind=\"connection_not_closed\",pool=\"pool-0\"}", 1L)
        .containsEntry(
            "jdbc_resource_issues_total{kind=\"connection_not_closed\",pool=\"pool-15\"}", 1L)
        .containsEntry(
            "jdbc_resource_issues_total{kind=\"connection_not_closed\",pool=\"_other_\"}", 2L)
        .containsEntry("jdbc_connections_held_long{pool=\"pool-0\"}", 0L)
        .doesNotContainKey(
            "jdbc_resource_issues_total{kind=\"connection_not_closed\",pool=\"pool-16\"}");
  }

  // --- kill switch (T-AG-110) -----------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-110a jdbc.leak.enabled=false: no borrow is tracked, the advice flags go off and the"
          + " sweep empties the registry")
  void killSwitch() {
    borrow(null, new Object());
    assertThat(tracker.tracked()).isOne();
    tracker.settings(
        new JdbcLeakSettings(false, 60_000, 1, true, Collections.<String>emptyList(), 60, 10_000));
    assertThat(ConnTrack.enabled).isFalse();
    assertThat(ConnTrack.fetchExcessRows).isZero();
    assertThat(borrow(null, new Object())).isNull();
    tracker.sweep();
    assertThat(tracker.tracked()).isZero();
    TraceContext ctx = begin();
    assertThat(borrow(ctx, new Object())).isNull();
    assertThat(issueKinds(end(ctx))).isEmpty();
    tracker.settings(JdbcLeakSettings.DEFAULTS);
    assertThat(ConnTrack.enabled).isTrue();
  }

  @Test
  @DisplayName(
      "C-310 a transaction with an issue sends its profile like an error one, at most"
          + " jdbc.leak.profile-per-minute a minute")
  void forcedProfiles() {
    tracker.settings(
        new JdbcLeakSettings(true, 60_000, 1, true, Collections.<String>emptyList(), 2, 10_000));
    int captured = 0;
    for (int i = 0; i < 4; i++) {
      TraceContext ctx = begin();
      borrow(ctx, new Object());
      captured += end(ctx).profileCaptured() ? 1 : 0;
    }
    assertThat(captured).isEqualTo(2);
    assertThat(tracker.allowProfile()).isFalse();
    clock.advance(61_000);
    assertThat(tracker.allowProfile()).isTrue();
  }
}
