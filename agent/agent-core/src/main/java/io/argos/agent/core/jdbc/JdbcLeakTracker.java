/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.jdbc;

import io.argos.agent.bootstrap.ConnTrack;
import io.argos.agent.bootstrap.DbInfo;
import io.argos.agent.bootstrap.FetchState;
import io.argos.agent.bootstrap.SqlState;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.log.AgentLogger;
import io.argos.agent.core.metric.MetricRegistry;
import io.argos.agent.core.trace.TraceClock;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.sql.Connection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * JDBC resource tracking of the agent (10 §20.1, ADR-0011 C-309 to C-312, DSN-10-21 to DSN-10-23).
 *
 * <p><b>Borrow registry.</b> Every connection handed out by the outermost {@code
 * DataSource.getConnection()} gets a {@link ConnTrack} that is listed in a registry of {@value
 * #REGISTRY_SLOTS} slots (an empty slot is taken with one compare-and-set; a full registry only
 * counts {@value #OVERFLOW_COUNTER} and the borrow is not tracked). The slot is freed at the first
 * {@code close()} of the connection ({@link #returned}), when {@code argos-watch} finds the
 * connection collected without a close ({@code where=gc}, counted as {@code connection_not_closed})
 * and when tracking is switched off.
 *
 * <p><b>Judgments</b> (10 §20.1 table): at the return of a borrow made in a transaction:
 * STATEMENT_NOT_CLOSED (open statements of this borrow), RESULTSET_NOT_CLOSED (an open statement
 * whose result set is open), COMMIT_MISSING (C-311: auto-commit observed off, a write since the
 * last commit or rollback; XA and JTA data sources, {@code ignore-pools} and {@code
 * commit-missing.enabled=false} excluded), a pending CONNECTION_HELD_LONG and FETCH_EXCESS of an
 * open statement; at the end of the transaction: CONNECTION_NOT_CLOSED for a borrow of the
 * transaction's own thread that was not handed to another thread, and the pending HELD_LONG and
 * FETCH_EXCESS. {@code argos-watch} only marks a held borrow ({@link #sweep}, DSN-10-23); the
 * {@code JDBC_ISSUE} step is written by the application thread at the return or the end ({@code
 * StepBuffer} has one writer per step). A borrow outside a transaction (or whose transaction ended)
 * that passes the threshold becomes the {@code AgentEvent JDBC_LEAK_SUSPECTED}, at most one per
 * minute with the count of that minute.
 *
 * <p><b>Output.</b> Every judged issue counts {@code jdbc_resource_issues_total{kind,pool}}
 * (lower-case kind; more than {@value #MAX_POOLS} pools share {@code _other_}); a transaction's
 * issues set its {@code jdbc_issue_flags} bits and write at most {@value JdbcTxState#MAX_STEPS}
 * {@code JDBC_ISSUE} steps (11 §4.3 field reuse). {@code jdbc_connections_held_long{pool}} is the
 * number of borrows over the threshold at the last sweep.
 *
 * <p><b>Acquisition stacks</b> ({@code jdbc.leak.capture-stack}): {@code on-leak} captures the next
 * {@value #ON_LEAK_CAPTURES} borrows of a pool for 10 minutes after a CONNECTION_NOT_CLOSED,
 * CONNECTION_HELD_LONG or COMMIT_MISSING of that pool; {@code sampled} every {@value
 * #SAMPLE_EVERY}th borrow. One {@code Thread.getStackTrace()} on the borrowing thread, leading
 * agent, JDK, pool, driver and Spring data source frames skipped, the next {@value #STACK_FRAMES}
 * kept as {@code FRAME} ids. At most {@value #CAPTURES_PER_SECOND} per second; when one minute of
 * captures costs more than {@value #COST_LIMIT_PERMILLE}‰ of the process CPU, captures stop for 10
 * minutes (one WARN, counted in {@value #STACK_DISABLED_COUNTER}).
 *
 * <p>No method blocks, takes a lock or throws: application threads use atomics only.
 */
public final class JdbcLeakTracker {
  /** Borrow registry slots (10 §20.1). */
  public static final int REGISTRY_SLOTS = 1024;

  /** Pools with their own metric label; further pools are {@value #OTHER_POOL}. */
  public static final int MAX_POOLS = 16;

  public static final String ISSUES_COUNTER = "jdbc_resource_issues_total";
  public static final String HELD_LONG_GAUGE = "jdbc_connections_held_long";
  public static final String OVERFLOW_COUNTER = "argos_agent_jdbc_track_overflow_total";
  public static final String STACK_DISABLED_COUNTER = "argos_agent_jdbc_stack_disabled_total";
  public static final String STACK_CAPTURES_COUNTER = "argos_agent_jdbc_stack_captures_total";
  public static final String GC_COUNTER = "argos_agent_jdbc_track_collected_total";

  static final String OTHER_POOL = "_other_";
  static final String UNKNOWN_POOL = "_unknown_";

  static final int ON_LEAK_CAPTURES = 1000;
  static final long ON_LEAK_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(10);
  static final int SAMPLE_EVERY = 100;
  static final int CAPTURES_PER_SECOND = 10;
  static final int STACK_FRAMES = 30;
  static final long COST_LIMIT_PERMILLE = 5L;
  static final long COST_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);
  static final long COST_OFF_NANOS = TimeUnit.MINUTES.toNanos(10);
  static final long EVENT_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
  static final long PROFILE_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);
  static final int MAX_EVENT_POOL_CHARS = 128;

  /** Lower-case kind labels by {@code JdbcIssueKind} number (11 §4.1). */
  static final String[] KIND_LABELS = {
    null,
    "connection_not_closed",
    "statement_not_closed",
    "resultset_not_closed",
    "commit_missing",
    "fetch_excess",
    "connection_held_long"
  };

  /** Leading frames skipped in an acquisition stack (10 §20.1 "건너뛸 프레임"). */
  static final String[] SKIPPED_FRAMES = {
    "io.argos.",
    "java.",
    "javax.",
    "jakarta.",
    "jdk.",
    "sun.",
    "com.sun.",
    "com.zaxxer.hikari.",
    "org.apache.tomcat.jdbc.",
    "org.apache.commons.dbcp2.",
    "org.apache.commons.pool2.",
    "org.springframework.jdbc.datasource.",
    "org.h2.",
    "org.postgresql.",
    "com.mysql.",
    "org.mariadb.",
    "oracle.jdbc.",
    "oracle.ucp.",
    "com.microsoft.sqlserver.",
    "org.hsqldb.",
    "org.apache.derby.",
    "com.ibm.db2.",
    "com.tmax.tibero.",
    "Altibase.",
    "cubrid.",
    "net.sourceforge.jtds.",
    "com.p6spy.",
    "net.ttddyy.dsproxy."
  };

  /** Class name prefixes of XA and JTA data sources (C-311): no COMMIT_MISSING. */
  static final String[] XA_DATA_SOURCES = {
    "com.atomikos.",
    "com.arjuna.",
    "org.jboss.jca.",
    "bitronix.",
    "weblogic.jdbc.jta.",
    "com.ibm.ws.rsadapter.jdbc.",
    "org.apache.geronimo.connector."
  };

  /** What the tracker needs from the tracer (steps, ids, pool facts). */
  public interface Recorder {
    /** The JDBC state of {@code ctx}'s transaction, created when {@code create}; null when none. */
    JdbcTxState state(TraceContext ctx, boolean create);

    /**
     * Writes one {@code JDBC_ISSUE} step to {@code ctx}'s transaction (before it is sealed): status
     * {@code kind}, the fields of 11 §4.3.
     */
    void step(
        TraceContext ctx,
        int kind,
        int parentSeq,
        long nameId,
        long targetId,
        long startNanos,
        long endNanos,
        long rows,
        long[] frames);

    /** The {@code SQL} id of a raw statement in the dialect of {@code dbId}. */
    long sqlId(String rawSql, long dbId);

    /** The {@code FRAME} id of one stack frame ({@code class.method(file:line)}). */
    long frameId(StackTraceElement frame);

    /** The {@code SQL} or {@code POOL} dictionary text of {@code id}; null when unknown. */
    String text(long id);

    /** The pool's default auto-commit (1, 0) or -1 unknown ({@code PoolRegistry}, getter once). */
    int poolDefaultAutoCommit(Object dataSource, String poolName);
  }

  /** Where {@code JDBC_LEAK_SUSPECTED} goes (the collector session, if any). */
  public interface Events {
    void leakSuspected(String detail);
  }

  private final Recorder recorder;
  private final Events events;
  private final TraceClock clock;
  private final LongSupplier processCpu;
  private final SqlWrites writes;

  private final AtomicReferenceArray<ConnTrack> registry =
      new AtomicReferenceArray<ConnTrack>(REGISTRY_SLOTS);
  private final AtomicInteger hint = new AtomicInteger();
  private final AtomicReferenceArray<PoolState> pools =
      new AtomicReferenceArray<PoolState>(MAX_POOLS);
  private final PoolState other = new PoolState(-1L, OTHER_POOL, true);
  private final PoolState unknown = new PoolState(0L, UNKNOWN_POOL, false);

  private final LongAdder overflow = new LongAdder();
  private final LongAdder collected = new LongAdder();
  private final LongAdder stackCaptures = new LongAdder();
  private final LongAdder stackDisabled = new LongAdder();
  private final LongAdder stackNanos = new LongAdder();

  private final AtomicLong rateSecond = new AtomicLong(Long.MIN_VALUE);
  private final AtomicInteger rateCount = new AtomicInteger();
  private volatile long stackOffUntil = Long.MIN_VALUE;
  private volatile boolean stackOff;

  private final AtomicLong profileWindow = new AtomicLong(Long.MIN_VALUE);
  private final AtomicInteger profileCount = new AtomicInteger();

  private volatile JdbcLeakSettings settings;

  // argos-watch only.
  private long costWindowStart = Long.MIN_VALUE;
  private long costWindowCpu = -1L;
  private long lastEvent = Long.MIN_VALUE;
  private int pendingEvents;
  private long pendingMaxHeldNanos;
  private String pendingPool;

  /**
   * Tomcat JDBC: the proxy and physical connection lent on this thread (until the borrow). One per
   * tracker (the tracer has one tracker), cleared by every borrow.
   */
  @SuppressWarnings("ThreadLocalUsage")
  private final ThreadLocal<Object[]> lent =
      new ThreadLocal<Object[]>() {
        @Override
        protected Object[] initialValue() {
          return new Object[2];
        }
      };

  /** {@code PooledConnection.getConnection()} of Tomcat JDBC, per class (no loader pinned). */
  private static final ClassValue<MethodHandle> PHYSICAL =
      new ClassValue<MethodHandle>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
          try {
            return MethodHandles.publicLookup()
                .findVirtual(type, "getConnection", MethodType.methodType(Connection.class));
          } catch (Throwable t) {
            return null;
          }
        }
      };

  public JdbcLeakTracker(
      Recorder recorder,
      JdbcLeakSettings settings,
      TraceClock clock,
      LongSupplier processCpu,
      Events events) {
    this.recorder = recorder;
    this.clock = clock == null ? TraceClock.SYSTEM : clock;
    this.processCpu = processCpu;
    this.events = events;
    this.writes =
        new SqlWrites(
            new SqlWrites.Texts() {
              @Override
              public String text(long sqlId) {
                return JdbcLeakTracker.this.recorder.text(sqlId);
              }
            });
    settings(settings == null ? JdbcLeakSettings.DEFAULTS : settings);
  }

  /** Installs new settings (start, remote change); the advice flags follow at once. */
  public void settings(JdbcLeakSettings value) {
    settings = value;
    ConnTrack.fetchExcessRows = value.enabled ? value.fetchExcessRows : 0L;
    ConnTrack.enabled = value.enabled;
  }

  public JdbcLeakSettings settings() {
    return settings;
  }

  // --- borrow ---------------------------------------------------------------------------------

  /** {@code Tracer.jdbcBorrow} (see there). */
  public ConnTrack borrow(
      TraceContext ctx,
      Object dataSource,
      Object connection,
      long poolId,
      long targetId,
      int dbcSeq,
      long borrowNanos) {
    Object[] pending = lent.get();
    Object lentProxy = pending[0];
    Object physical = pending[1];
    pending[0] = null;
    pending[1] = null;
    JdbcLeakSettings s = settings;
    if (!s.enabled || connection == null) {
      return null;
    }
    PoolState pool = pool(poolId);
    ConnTrack track =
        new ConnTrack(
            borrowNanos,
            ctx == null ? 0L : ctx.txId,
            Thread.currentThread().getId(),
            poolId,
            targetId,
            dbcSeq,
            connection);
    track.autoCommit = pool.autoCommit(recorder, dataSource);
    track.noCommitCheck = pool.xa(dataSource);
    if (!list(track)) {
      overflow.increment();
      return null;
    }
    if (ctx != null) {
      JdbcTxState state = recorder.state(ctx, true);
      if (state != null) {
        state.add(track);
      }
    }
    track.stack = capture(s, pool, borrowNanos);
    if (same(lentProxy, connection) && physical instanceof Connection) {
      attach((Connection) physical, track);
    }
    return track;
  }

  /** Takes a free registry slot for {@code track}; false when every slot is taken. */
  private boolean list(ConnTrack track) {
    int start = hint.getAndIncrement() & (REGISTRY_SLOTS - 1);
    for (int n = 0; n < REGISTRY_SLOTS; n++) {
      int i = (start + n) & (REGISTRY_SLOTS - 1);
      if (registry.get(i) == null && registry.compareAndSet(i, null, track)) {
        track.slot = i;
        return true;
      }
    }
    return false;
  }

  private void unlist(ConnTrack track) {
    int i = track.slot;
    if (i >= 0 && i < REGISTRY_SLOTS) {
      registry.compareAndSet(i, track, null);
    }
  }

  // --- Tomcat JDBC ----------------------------------------------------------------------------

  /** {@code Tracer.jdbcPoolLent}: remembers the physical connection until the borrow. */
  public void lent(Object pooledConnection, Object proxy) {
    if (!settings.enabled || pooledConnection == null || proxy == null) {
      return;
    }
    Object physical = physical(pooledConnection);
    if (physical != null) {
      Object[] pending = lent.get();
      pending[0] = proxy;
      pending[1] = physical;
    }
  }

  /** {@code Tracer.jdbcPoolReturned}: the close of the proxy of {@code pooledConnection}. */
  public void poolReturned(Object pooledConnection, TraceContext current) {
    Object physical = physical(pooledConnection);
    if (!(physical instanceof Connection)) {
      return;
    }
    DbInfo info = connections().get((Connection) physical);
    ConnTrack track = info == null ? null : info.track;
    if (track != null) {
      info.track = null;
      returned(track, current);
    }
  }

  private static Object physical(Object pooledConnection) {
    try {
      MethodHandle handle = PHYSICAL.get(pooledConnection.getClass());
      return handle == null ? null : handle.invoke(pooledConnection);
    } catch (Throwable t) {
      return null;
    }
  }

  /** Identity, never {@code equals} (an application's {@code equals} is not called). */
  @SuppressWarnings("ReferenceEquality") // identity semantics by design
  private static boolean same(Object a, Object b) {
    return a != null && a == b;
  }

  private static void attach(Connection physical, ConnTrack track) {
    io.argos.agent.bootstrap.ContextStore<Connection, DbInfo> store = connections();
    DbInfo info = store.get(physical);
    if (info == null) {
      info = new DbInfo();
      store.put(physical, info);
    }
    info.track = track;
  }

  private static io.argos.agent.bootstrap.ContextStore<Connection, DbInfo> connections() {
    return io.argos.agent.bootstrap.ContextStore.of(Connection.class, DbInfo.class);
  }

  // --- execution --------------------------------------------------------------------------------

  /** {@code Tracer.jdbcExecuted}: a write on a borrow with auto-commit off makes it dirty. */
  public void executed(SqlState state, int seq) {
    ConnTrack owner = state.owner;
    if (owner == null || owner.dirty || owner.autoCommit != 0) {
      return;
    }
    long sqlId = state.execSqlId;
    if (writes.writes(sqlId)) {
      owner.dirty = true;
      owner.dirtySeq = seq;
      owner.dirtySqlId = sqlId;
    }
  }

  /** The write classification of an id (tests, 10 §20.1). */
  public boolean writes(long sqlId) {
    return writes.writes(sqlId);
  }

  /** {@code Tracer.jdbcFetchExcess}: FETCH_EXCESS of one execution, reported in {@code ctx}. */
  public void fetchExcess(TraceContext ctx, FetchState fetch, long nowNanos) {
    if (!settings.enabled || fetch == null) {
      return;
    }
    PoolState pool = pool(fetch.poolId);
    issue(
        ctx,
        ctx != null && ctx.txId == fetch.txId,
        pool,
        ConnTrack.FETCH_EXCESS,
        fetch.seq,
        fetch.sqlId,
        fetch.dbId,
        fetch.started() ? fetch.firstNextNanos : nowNanos,
        nowNanos,
        fetch.rows,
        null);
  }

  // --- return ---------------------------------------------------------------------------------

  /** {@code Tracer.jdbcReturn}: judges the return of {@code track} (once). */
  public void returned(ConnTrack track, TraceContext current) {
    if (track == null || !track.markClosed()) {
      return;
    }
    unlist(track);
    if (!settings.enabled) {
      track.statements = null;
      return;
    }
    long now = clock.nanoTime();
    PoolState pool = pool(track.poolId);
    boolean inTx =
        track.txId != 0
            && current != null
            && current.txId == track.txId
            && !current.isEnded()
            && !track.txEnded;
    TraceContext ctx = inTx ? current : null;
    if (track.heldLong && !track.heldLongRecorded) {
      track.heldLongRecorded = true;
      step(ctx, ConnTrack.CONNECTION_HELD_LONG, track.dbcSeq, track.poolId, track, now, 0L);
    }
    if (track.txId != 0) {
      judgeStatements(ctx, pool, track, now);
      judgeCommit(ctx, pool, track, now);
    }
    track.statements = null;
  }

  private void judgeStatements(TraceContext ctx, PoolState pool, ConnTrack track, long now) {
    int open = track.openStatements;
    int openResults = 0;
    SqlState firstOpen = null;
    SqlState firstResult = null;
    SqlState[] slots = track.statements;
    if (slots != null) {
      for (SqlState statement : slots) {
        if (statement == null || statement.closed) {
          continue;
        }
        if (firstOpen == null) {
          firstOpen = statement;
        }
        FetchState fetch = statement.fetch;
        if (fetch != null && !fetch.reported()) {
          openResults++;
          if (firstResult == null) {
            firstResult = statement;
          }
          pendingExcess(ctx, fetch, now);
        }
      }
    }
    if (open > 0) {
      issue(
          ctx,
          ctx != null,
          pool,
          ConnTrack.STATEMENT_NOT_CLOSED,
          seqOf(firstOpen, track),
          sqlIdOf(firstOpen),
          track.targetId,
          track.borrowNanos,
          now,
          open,
          track.stack);
    }
    if (openResults > 0) {
      issue(
          ctx,
          ctx != null,
          pool,
          ConnTrack.RESULTSET_NOT_CLOSED,
          seqOf(firstResult, track),
          sqlIdOf(firstResult),
          track.targetId,
          track.borrowNanos,
          now,
          openResults,
          track.stack);
    }
  }

  private void judgeCommit(TraceContext ctx, PoolState pool, ConnTrack track, long now) {
    JdbcLeakSettings s = settings;
    if (!s.commitMissing
        || track.noCommitCheck
        || track.autoCommit != 0
        || !track.dirty
        || s.ignorePools.contains(pool.name(recorder, track.poolId))) {
      return;
    }
    step(ctx, ConnTrack.COMMIT_MISSING, track.dirtySeq, track.poolId, track, now, 0L);
  }

  /** A FETCH_EXCESS whose result set was not reported yet (return or end of the transaction). */
  private void pendingExcess(TraceContext ctx, FetchState fetch, long now) {
    if (!fetch.excess || !fetch.markReported()) {
      return;
    }
    issue(
        ctx,
        ctx != null && ctx.txId == fetch.txId,
        pool(fetch.poolId),
        ConnTrack.FETCH_EXCESS,
        fetch.seq,
        fetch.sqlId,
        fetch.dbId,
        fetch.started() ? fetch.firstNextNanos : now,
        now,
        fetch.rows,
        null);
  }

  private static int seqOf(SqlState statement, ConnTrack track) {
    return statement != null && statement.txId == track.txId ? statement.seq : -1;
  }

  private long sqlIdOf(SqlState statement) {
    if (statement == null) {
      return 0L;
    }
    if (statement.execSqlId != 0) {
      return statement.execSqlId;
    }
    if (statement.sqlId != 0) {
      return statement.sqlId;
    }
    String raw = statement.rawSql;
    return raw == null ? 0L : recorder.sqlId(raw, statement.dbId);
  }

  // --- end of a transaction -------------------------------------------------------------------

  /**
   * The end of {@code ctx}'s transaction (before its steps are sealed): CONNECTION_NOT_CLOSED for
   * an open borrow of the transaction's own thread that was not handed off, pending HELD_LONG and
   * FETCH_EXCESS; the transaction then forgets its borrows.
   */
  public void atEnd(TraceContext ctx, JdbcTxState state, long endNanos) {
    if (ctx == null || state == null) {
      return;
    }
    ConnTrack[] tracks = state.drain();
    if (!settings.enabled) {
      return;
    }
    Thread owner = ctx.thread.get();
    long ownerId = owner == null ? -1L : owner.getId();
    for (ConnTrack track : tracks) {
      if (track == null || !track.isOpen()) {
        continue;
      }
      track.txEnded = true;
      if (track.threadId == ownerId && !track.handedOff && !track.notClosedReported) {
        track.notClosedReported = true;
        step(ctx, ConnTrack.CONNECTION_NOT_CLOSED, track.dbcSeq, track.poolId, track, endNanos, 0L);
      }
      if (track.heldLong && !track.heldLongRecorded) {
        track.heldLongRecorded = true;
        step(ctx, ConnTrack.CONNECTION_HELD_LONG, track.dbcSeq, track.poolId, track, endNanos, 0L);
      }
      SqlState[] slots = track.statements;
      if (slots != null) {
        for (SqlState statement : slots) {
          if (statement != null && !statement.closed && statement.fetch != null) {
            pendingExcess(ctx, statement.fetch, endNanos);
          }
        }
      }
    }
  }

  /** A connection issue of {@code track} ({@code name_id} = the POOL id), see {@link #issue}. */
  private void step(
      TraceContext ctx,
      int kind,
      int parentSeq,
      long nameId,
      ConnTrack track,
      long now,
      long rows) {
    issue(
        ctx,
        ctx != null,
        pool(track.poolId),
        kind,
        parentSeq,
        nameId,
        track.targetId,
        track.borrowNanos,
        now,
        rows,
        track.stack);
  }

  /**
   * One judged issue: counted by pool and kind, a leak kind arms the {@code on-leak} stacks of the
   * pool, and inside its transaction ({@code inTx}) it sets the flag bit and writes a step while
   * fewer than {@value JdbcTxState#MAX_STEPS} were written.
   */
  private void issue(
      TraceContext ctx,
      boolean inTx,
      PoolState pool,
      int kind,
      int parentSeq,
      long nameId,
      long targetId,
      long startNanos,
      long endNanos,
      long rows,
      long[] frames) {
    pool.count(kind);
    if (kind == ConnTrack.CONNECTION_NOT_CLOSED
        || kind == ConnTrack.CONNECTION_HELD_LONG
        || kind == ConnTrack.COMMIT_MISSING) {
      pool.arm(clock.nanoTime());
    }
    if (!inTx || ctx == null) {
      return;
    }
    JdbcTxState state = recorder.state(ctx, true);
    if (state == null) {
      return;
    }
    state.addFlag(kind);
    if (state.reserveStep()) {
      recorder.step(ctx, kind, parentSeq, nameId, targetId, startNanos, endNanos, rows, frames);
    }
  }

  // --- forced profiles ------------------------------------------------------------------------

  /**
   * True when a transaction with a JDBC resource issue may send its profile now ({@code
   * jdbc.leak.profile-per-minute}, per instance and minute); takes one of the minute's places.
   */
  public boolean allowProfile() {
    int limit = settings.profilePerMinute;
    if (limit <= 0) {
      return false;
    }
    long now = clock.nanoTime();
    long window = profileWindow.get();
    if (window == Long.MIN_VALUE || now - window >= PROFILE_WINDOW_NANOS) {
      if (profileWindow.compareAndSet(window, now)) {
        profileCount.set(0);
      }
    }
    return profileCount.incrementAndGet() <= limit;
  }

  // --- acquisition stacks ---------------------------------------------------------------------

  private long[] capture(JdbcLeakSettings s, PoolState pool, long now) {
    if (s.captureStack == JdbcLeakSettings.STACK_OFF || stackOff) {
      return null;
    }
    boolean wanted;
    if (s.captureStack == JdbcLeakSettings.STACK_SAMPLED) {
      wanted = pool.borrows.incrementAndGet() % SAMPLE_EVERY == 0;
    } else {
      wanted = pool.takeArmed(now);
    }
    if (!wanted || !rate(now)) {
      return null;
    }
    long started = System.nanoTime();
    try {
      return frames(Thread.currentThread().getStackTrace());
    } catch (Throwable t) {
      return null;
    } finally {
      stackNanos.add(Math.max(0L, System.nanoTime() - started));
      stackCaptures.increment();
    }
  }

  /** {@value #CAPTURES_PER_SECOND} captures per second at most (per instance). */
  private boolean rate(long now) {
    long second = now / 1_000_000_000L;
    long current = rateSecond.get();
    if (current != second && rateSecond.compareAndSet(current, second)) {
      rateCount.set(0);
    }
    return rateCount.incrementAndGet() <= CAPTURES_PER_SECOND;
  }

  /** The {@code FRAME} ids of the frames after the leading skipped ones, at most 30. */
  long[] frames(StackTraceElement[] stack) {
    int start = 0;
    while (start < stack.length && skipped(stack[start].getClassName())) {
      start++;
    }
    int n = Math.min(STACK_FRAMES, stack.length - start);
    if (n <= 0) {
      return null;
    }
    long[] ids = new long[n];
    for (int i = 0; i < n; i++) {
      ids[i] = recorder.frameId(stack[start + i]);
    }
    return ids;
  }

  static boolean skipped(String className) {
    if (className == null) {
      return true;
    }
    for (String prefix : SKIPPED_FRAMES) {
      if (className.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  /** True when the acquisition stacks are switched off by the cost guard now. */
  public boolean stackCapturesOff() {
    return stackOff;
  }

  // --- argos-watch ----------------------------------------------------------------------------

  /**
   * The 1 s {@code argos-watch} task (10 §20.1, DSN-10-23): marks borrows over the held threshold
   * (counted once, a borrow outside a transaction or of an ended one also for the event), frees the
   * slots of borrows whose connection was collected without a close ({@code where=gc}), updates the
   * held gauge, sends at most one {@code JDBC_LEAK_SUSPECTED} per minute and runs the cost guard of
   * the acquisition stacks. At most {@value #REGISTRY_SLOTS} slot reads.
   */
  public void sweep() {
    long now = clock.nanoTime();
    JdbcLeakSettings s = settings;
    if (!s.enabled) {
      for (int i = 0; i < REGISTRY_SLOTS; i++) {
        ConnTrack track = registry.get(i);
        if (track != null) {
          registry.compareAndSet(i, track, null);
        }
      }
      resetHeld();
      return;
    }
    int[] held = new int[MAX_POOLS + 2];
    for (int i = 0; i < REGISTRY_SLOTS; i++) {
      ConnTrack track = registry.get(i);
      if (track == null) {
        continue;
      }
      if (!track.isOpen()) {
        registry.compareAndSet(i, track, null);
        continue;
      }
      PoolState pool = pool(track.poolId);
      if (track.connection.get() == null) {
        if (track.markClosed()) {
          registry.compareAndSet(i, track, null);
          track.statements = null;
          if (!track.notClosedReported) {
            collected.increment();
            pool.count(ConnTrack.CONNECTION_NOT_CLOSED);
            pool.arm(now);
          }
        }
        continue;
      }
      long heldNanos = now - track.borrowNanos;
      if (heldNanos < s.heldThresholdNanos) {
        continue;
      }
      held[pool.index]++;
      if (!track.heldLong) {
        track.heldLong = true;
        pool.count(ConnTrack.CONNECTION_HELD_LONG);
        pool.arm(now);
        if (track.txId == 0 || track.txEnded) {
          pendingEvent(pool, heldNanos);
        }
      }
    }
    for (int i = 0; i < MAX_POOLS; i++) {
      PoolState pool = pools.get(i);
      if (pool != null) {
        pool.heldNow = held[i];
      }
    }
    other.heldNow = held[MAX_POOLS];
    unknown.heldNow = held[MAX_POOLS + 1];
    event(now);
    costGuard(now);
  }

  private void resetHeld() {
    for (int i = 0; i < MAX_POOLS; i++) {
      PoolState pool = pools.get(i);
      if (pool != null) {
        pool.heldNow = 0;
      }
    }
    other.heldNow = 0;
    unknown.heldNow = 0;
  }

  private void pendingEvent(PoolState pool, long heldNanos) {
    pendingEvents++;
    if (heldNanos >= pendingMaxHeldNanos) {
      pendingMaxHeldNanos = heldNanos;
      pendingPool = pool.name(recorder, pool.poolId);
    }
  }

  private void event(long now) {
    if (pendingEvents == 0) {
      return;
    }
    if (lastEvent != Long.MIN_VALUE && now - lastEvent < EVENT_INTERVAL_NANOS) {
      return;
    }
    String pool = pendingPool == null ? UNKNOWN_POOL : pendingPool;
    if (pool.length() > MAX_EVENT_POOL_CHARS) {
      pool = pool.substring(0, MAX_EVENT_POOL_CHARS);
    }
    String detail =
        pool
            + " held="
            + TimeUnit.NANOSECONDS.toSeconds(pendingMaxHeldNanos)
            + "s count="
            + pendingEvents;
    lastEvent = now;
    pendingEvents = 0;
    pendingMaxHeldNanos = 0L;
    pendingPool = null;
    Events sink = events;
    if (sink != null) {
      try {
        sink.leakSuspected(detail);
      } catch (Throwable t) {
        // No session: the metrics still count the borrow.
      }
    }
  }

  /** One minute of capture time above 0.5% of the process CPU: captures stop for 10 minutes. */
  private void costGuard(long now) {
    if (stackOff && now - stackOffUntil >= 0) {
      stackOff = false;
      AgentLogger.info("JDBC acquisition stacks resumed after the 10 minute pause");
    }
    if (costWindowStart != Long.MIN_VALUE && now - costWindowStart < COST_WINDOW_NANOS) {
      return;
    }
    long cpu = processCpu == null ? -1L : processCpu.getAsLong();
    long spent = stackNanos.sumThenReset();
    long base = costWindowCpu;
    costWindowStart = now;
    costWindowCpu = cpu;
    if (base < 0 || cpu < 0 || spent <= 0) {
      return;
    }
    long appCpu = cpu - base;
    if (appCpu > 0 && spent * 1000L > appCpu * COST_LIMIT_PERMILLE && !stackOff) {
      stackOff = true;
      stackOffUntil = now + COST_OFF_NANOS;
      stackDisabled.increment();
      AgentLogger.warn(
          "JDBC acquisition stacks cost {} us of {} ms process CPU in the last minute (over 0.5%):"
              + " captures paused for 10 minutes",
          TimeUnit.NANOSECONDS.toMicros(spent), TimeUnit.NANOSECONDS.toMillis(appCpu));
    }
  }

  // --- metrics --------------------------------------------------------------------------------

  /**
   * The series of this tracker by OpenMetrics name: {@code jdbc_resource_issues_total{kind,pool}}
   * (kinds counted so far), {@code jdbc_connections_held_long{pool}} (every pool seen) and the
   * agent counters. Never throws.
   */
  public Map<String, Long> metrics() {
    Map<String, Long> out = new LinkedHashMap<String, Long>();
    try {
      for (int i = 0; i < MAX_POOLS; i++) {
        PoolState pool = pools.get(i);
        if (pool != null) {
          pool.series(out, recorder);
        }
      }
      other.series(out, recorder);
      unknown.series(out, recorder);
      out.put(OVERFLOW_COUNTER, overflow.sum());
      out.put(GC_COUNTER, collected.sum());
      out.put(STACK_CAPTURES_COUNTER, stackCaptures.sum());
      out.put(STACK_DISABLED_COUNTER, stackDisabled.sum());
    } catch (Throwable t) {
      // Missing this time.
    }
    return Collections.unmodifiableMap(out);
  }

  /** Borrows listed now (tests, diagnostics). */
  public int tracked() {
    int n = 0;
    for (int i = 0; i < REGISTRY_SLOTS; i++) {
      n += registry.get(i) == null ? 0 : 1;
    }
    return n;
  }

  /** {@value #OVERFLOW_COUNTER}. */
  public long overflowTotal() {
    return overflow.sum();
  }

  /** The count of {@code kind} for the pool named {@code poolName} (tests). */
  public long issues(String poolName, int kind) {
    for (int i = 0; i < MAX_POOLS; i++) {
      PoolState pool = pools.get(i);
      if (pool != null && poolName.equals(pool.name(recorder, pool.poolId))) {
        return pool.issues.get(kind);
      }
    }
    if (OTHER_POOL.equals(poolName)) {
      return other.issues.get(kind);
    }
    return UNKNOWN_POOL.equals(poolName) ? unknown.issues.get(kind) : 0L;
  }

  // --- pools ----------------------------------------------------------------------------------

  /** The state of pool {@code poolId}: its own one of {@value #MAX_POOLS}, else the shared one. */
  PoolState pool(long poolId) {
    if (poolId == 0L) {
      return unknown;
    }
    for (int i = 0; i < MAX_POOLS; i++) {
      PoolState pool = pools.get(i);
      if (pool == null) {
        PoolState created = new PoolState(poolId, null, false);
        created.index = i;
        if (pools.compareAndSet(i, null, created)) {
          return created;
        }
        pool = pools.get(i);
      }
      if (pool.poolId == poolId) {
        return pool;
      }
    }
    return other;
  }

  /** Per pool: counters, cached facts and the on-leak stack window. */
  static final class PoolState {
    static final int UNREAD = -2;

    final long poolId;
    final boolean shared;
    final AtomicLongArray issues = new AtomicLongArray(ConnTrack.MAX_KIND + 1);
    final AtomicLong borrows = new AtomicLong();
    final AtomicInteger armed = new AtomicInteger();
    volatile long armedUntil = Long.MIN_VALUE;
    volatile boolean everArmed;
    volatile int autoCommit = UNREAD;
    volatile int xa = UNREAD;
    volatile int heldNow;
    volatile String name;
    int index;

    PoolState(long poolId, String name, boolean shared) {
      this.poolId = poolId;
      this.name = name;
      this.shared = shared;
      this.index = shared ? MAX_POOLS : MAX_POOLS + 1;
    }

    String name(Recorder recorder, long id) {
      String known = name;
      if (known != null) {
        return known;
      }
      String text = id == 0L ? null : recorder.text(id);
      String value = text == null ? UNKNOWN_POOL : text;
      if (!shared) {
        name = value;
      }
      return value;
    }

    void count(int kind) {
      if (kind >= 1 && kind <= ConnTrack.MAX_KIND) {
        issues.incrementAndGet(kind);
      }
    }

    void arm(long now) {
      armedUntil = now + ON_LEAK_WINDOW_NANOS;
      armed.set(ON_LEAK_CAPTURES);
      everArmed = true;
    }

    boolean takeArmed(long now) {
      if (!everArmed || now - armedUntil >= 0) {
        return false;
      }
      while (true) {
        int left = armed.get();
        if (left <= 0) {
          return false;
        }
        if (armed.compareAndSet(left, left - 1)) {
          return true;
        }
      }
    }

    int autoCommit(Recorder recorder, Object dataSource) {
      int known = autoCommit;
      if (known != UNREAD && !shared) {
        return known;
      }
      int value = recorder.poolDefaultAutoCommit(dataSource, name(recorder, poolId));
      if (!shared && value >= 0) {
        autoCommit = value;
      }
      return value < 0 ? ConnTrack.AUTOCOMMIT_UNKNOWN : value;
    }

    boolean xa(Object dataSource) {
      int known = xa;
      if (known != UNREAD && !shared) {
        return known == 1;
      }
      boolean value = isXa(dataSource);
      if (!shared) {
        xa = value ? 1 : 0;
      }
      return value;
    }

    void series(Map<String, Long> out, Recorder recorder) {
      boolean any = false;
      String label = name(recorder, poolId);
      for (int kind = 1; kind <= ConnTrack.MAX_KIND; kind++) {
        long value = issues.get(kind);
        if (value > 0) {
          any = true;
          out.put(
              MetricRegistry.name(ISSUES_COUNTER, "kind", KIND_LABELS[kind], "pool", label), value);
        }
      }
      if ((!shared && poolId != 0L) || any || heldNow > 0) {
        out.put(MetricRegistry.name(HELD_LONG_GAUGE, "pool", label), (long) heldNow);
      }
    }
  }

  /** An XA or JTA data source (C-311): a known class prefix or {@code javax.sql.XADataSource}. */
  static boolean isXa(Object dataSource) {
    if (dataSource == null) {
      return false;
    }
    if (dataSource instanceof javax.sql.XADataSource) {
      return true;
    }
    return xaClassName(dataSource.getClass().getName());
  }

  /** A class name of a known XA or JTA data source (C-311 prefixes). */
  static boolean xaClassName(String name) {
    for (String prefix : XA_DATA_SOURCES) {
      if (name.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }
}
