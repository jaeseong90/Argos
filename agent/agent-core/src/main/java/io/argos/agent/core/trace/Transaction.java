/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.trace;

import io.argos.agent.bootstrap.CaptureConfig;
import io.argos.agent.bootstrap.FetchState;
import io.argos.agent.bootstrap.SqlState;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.jdbc.JdbcTxState;
import io.argos.agent.core.transport.QueueItem;

/**
 * Core side of a transaction (10 §9.1), reachable from {@link TraceContext#coreRef} while it runs,
 * and the item of the transaction queue once it ended (10 §9.2 step 2, the XLog point of 11 {@code
 * TransactionRecord}). Keeps strings, primitives, bootstrap and core types only (T-AG-004).
 *
 * <p>Threads: the request fields ({@link #request}) are written while the transaction runs; the end
 * fields are written once by the thread that ends it ({@code TracerImpl.end}) before the item is
 * handed to a queue, and read after that hand-over (the queue orders the two).
 *
 * <p>Missing is not zero (C-4, D-23): {@link #cpuNanos()} and {@link #allocatedBytes()} are -1 when
 * not measured (platform without support, virtual thread, transaction ended on another thread);
 * exporters then leave the field out.
 *
 * <p>Memory: the strings are cut (method 16, path 2,048, remote IP 64, user id 128, error class
 * 1,024 characters, at most 10 headers of 128 + 1,024 characters, request id 128; 10 §14, 11 §4.4);
 * {@link #estimatedBytes()} is fixed at the end and includes the step buffer only while the
 * transaction still holds it ({@link #steps()}).
 */
public final class Transaction implements QueueItem {
  /** Upper bounds of captured strings (10 §14, 11 §4.4). */
  static final int PATH_MAX_CHARS = 2048;

  static final int VALUE_MAX_CHARS = 1024;
  static final int METHOD_MAX_CHARS = 16;
  static final int IP_MAX_CHARS = 64;

  /** Estimated bytes of the transaction and its context without strings and steps. */
  static final long BASE_BYTES = 512L;

  /** {@link #activeState()} values: the numbers of proto {@code ActiveState} (11 §4.4). */
  public static final int ACTIVE_IN_METHOD = 1;

  public static final int ACTIVE_IN_SQL = 2;
  public static final int ACTIVE_IN_DBC_WAIT = 3;
  public static final int ACTIVE_IN_HTTP = 4;
  public static final int ACTIVE_IN_ASYNC = 5;

  /**
   * {@code executeQuery} returned and its result set is being read (C-319, 11 {@code IN_FETCH}).
   */
  public static final int ACTIVE_IN_FETCH = 6;

  private static final String[] NO_HEADERS = new String[0];

  private final TraceContext context;
  private final String threadName;
  private final String threadNameNormalized;
  private final long threadNameId;
  private volatile StepBuffer steps;

  /**
   * JDBC resource state (10 §20.1, ADR-0011 C-309): the borrows and {@code jdbc_issue_flags} of
   * this transaction, created by its first borrow ({@link #jdbc(boolean)}); null before.
   * Package-private for its updater ({@code JdbcStates}).
   */
  volatile JdbcTxState jdbc;

  private volatile String httpMethod;
  private volatile String path;
  private volatile String remoteIp;
  private volatile String userId;
  private volatile boolean userIdDecided;
  private volatile String[] headers = NO_HEADERS;
  private volatile String requestId;

  /**
   * What the transaction does now, for the active snapshot (10 §11 {@code ActiveSnapshotter}, 11
   * {@code ActiveTransaction.state}, C-225 (1)): one of the {@code ACTIVE_*} numbers (proto {@code
   * ActiveState}) and its {@code state_name_id} (SQL: {@code sql_id}, HTTP: {@code host_id}, DBC
   * wait: {@code DB_TARGET}, method: 0). Written by the tracer on application threads (at most two
   * volatile writes per change), read by {@code argos-metrics}; the two fields are not read
   * atomically together (a snapshot may pair a new state with the previous name for one instant).
   */
  private volatile int activeState = ACTIVE_IN_METHOD;

  private volatile long activeNameId;

  /**
   * The detail of what the transaction does now (10 §20.2, DSN-10-24, C-319): plain fields that the
   * tracer writes before the volatile {@link #activeState} write of the same change, so that a
   * reader that reads {@link #activeState()} first sees them (publication by write order, no extra
   * volatile write). The snapshot thread renders strings from them; the application thread never
   * builds one. A reader may pair them with a neighbouring state for one snapshot (one value one
   * period late), never with a torn object: each is one reference or one {@code long}.
   *
   * <ul>
   *   <li>{@code stepStartNanos}: {@code System.nanoTime()} at which the current SQL, outgoing
   *       call, connection wait or fetch started;
   *   <li>{@code stepTargetId}: {@code DB_TARGET} (SQL, fetch, connection wait) or {@code HOST};
   *   <li>{@code stepFetch}: the {@link FetchState} of the result set being read ({@code
   *       IN_FETCH});
   *   <li>{@code stepSql}: the {@link SqlState} of the statement running ({@code IN_SQL});
   *   <li>{@code stepPath}: the raw path or the operation of the outgoing call ({@code IN_HTTP},
   *       never sent as is);
   *   <li>{@code stepMethod}: the HTTP method of the outgoing call, null for other calls.
   * </ul>
   */
  private long stepStartNanos;

  private long stepTargetId;
  private FetchState stepFetch;
  private SqlState stepSql;
  private String stepPath;
  private String stepMethod;

  /**
   * Slow-stack samples taken of this transaction and the {@code nanoTime} of the last one (10
   * §13.1, WO-19). Read and written by {@code argos-watch} only ({@code SlowStackWatcher} through
   * {@code TracerImpl}), so plain fields.
   */
  private int stackCaptures;

  private long lastStackNanos;

  /** The DBC step just opened on this transaction (pool wait counters, WO-16); -1: none. */
  private int dbcSeq = -1;

  private long dbcNameId;
  private long dbcStartNanos;

  private String errorClass;
  private String errorMessage;

  /**
   * {@code error_top_frame_id} (10 §9.1 {@code topAppFrameId}, WO-19): FRAME id of the first
   * application frame of the error, line-free; 0 when none. Written by the ending thread before the
   * record is queued.
   */
  private long topAppFrameId;

  private long endNanos = -1L;
  private long endEpochMs;
  private long cpuNanos = -1L;
  private long allocatedBytes = -1L;
  private boolean profileCaptured;
  private int samplerReason;
  private long totalSteps;
  private boolean truncated;
  private long estimatedBytes = -1L;
  private long createdNanos;

  /**
   * @param threadName raw name of the thread that began the transaction (cut at 256 characters)
   * @param threadNameNormalized its {@code ThreadNames} form (after the 1,000-name cap)
   * @param threadNameId dictionary id of the normalized name ({@code thread_name_id})
   */
  Transaction(
      TraceContext context,
      int maxSteps,
      String threadName,
      String threadNameNormalized,
      long threadNameId) {
    this.context = context;
    this.steps = new StepBuffer(context.startNanos, maxSteps);
    this.threadName = threadName;
    this.threadNameNormalized = threadNameNormalized;
    this.threadNameId = threadNameId;
  }

  /** Method, recorded URL (path and query by mode) and client address after the IP mode. */
  void request(String method, String requestPath, String ip) {
    httpMethod = truncate(method, METHOD_MAX_CHARS);
    path = truncate(requestPath, PATH_MAX_CHARS);
    remoteIp = truncate(ip, IP_MAX_CHARS);
  }

  /** True once {@code capture.user-id} decided what this transaction records ({@link UserIds}). */
  boolean userIdDecided() {
    return userIdDecided;
  }

  /** The user id decision of {@link UserIds}: {@code value} to send, or null to send none. */
  void decideUserId(String value) {
    userId = truncate(value, CaptureConfig.USER_ID_MAX_LENGTH);
    userIdDecided = true;
  }

  /** Header pairs already cut by {@link HeaderCapture#headers}. */
  void headers(String[] pairs) {
    headers = pairs == null ? NO_HEADERS : pairs;
  }

  /** The request id already cut by {@link HeaderCapture#requestId}. */
  void requestId(String value) {
    requestId = value;
  }

  /** Called once by the ending thread, after the step buffer was sealed. */
  void finish(
      String error,
      String message,
      long nanos,
      long epochMs,
      long cpu,
      long allocated,
      long createdAtNanos) {
    errorClass = truncate(error, VALUE_MAX_CHARS);
    errorMessage = message;
    endNanos = nanos;
    endEpochMs = epochMs;
    cpuNanos = cpu < 0 ? -1L : cpu;
    allocatedBytes = allocated < 0 ? -1L : allocated;
    StepBuffer buffer = steps;
    if (buffer != null) {
      totalSteps = buffer.totalSteps();
      truncated = buffer.summarized();
    }
    createdNanos = createdAtNanos;
  }

  /** Sets {@link #topAppFrameId()} (the ending thread, before {@link #finish}). */
  void topAppFrame(long frameId) {
    topAppFrameId = frameId;
  }

  /** Slow-stack samples taken so far ({@code argos-watch} only). */
  int stackCaptures() {
    return stackCaptures;
  }

  /** {@code nanoTime} of the last slow-stack sample ({@code argos-watch} only). */
  long lastStackNanos() {
    return lastStackNanos;
  }

  /** Counts one slow-stack sample taken at {@code nanos} ({@code argos-watch} only). */
  void stackCaptured(long nanos) {
    stackCaptures++;
    lastStackNanos = nanos;
  }

  /** No further slow-stack sample of this transaction (summary mode: it could not be kept). */
  void stackCapturesDone() {
    stackCaptures = Integer.MAX_VALUE;
  }

  /** Records the sampler decision ({@code Sampler.NONE} ... ) of 10 §9.2 step 3. */
  void sampled(int reason) {
    samplerReason = reason;
    profileCaptured = reason != Sampler.NONE;
  }

  /**
   * Drops the step buffer (the profile, if captured, holds it) and fixes {@link #estimatedBytes()}:
   * a transaction record in the queue then costs its own fields only.
   */
  void detachSteps() {
    steps = null;
  }

  /** Fixes {@link #estimatedBytes()}; called last before the item is offered. */
  void fixEstimate() {
    estimatedBytes = computeBytes();
  }

  static String truncate(String value, int max) {
    if (value == null || value.length() <= max) {
      return value;
    }
    return value.substring(0, max);
  }

  public TraceContext context() {
    return context;
  }

  /** Sets what the transaction does now: two volatile writes, the name first. */
  void active(int state, long nameId) {
    activeNameId = nameId;
    activeState = state;
  }

  /**
   * {@link #active(int, long)} with the detail of the change (10 §20.2, DSN-10-24): the plain
   * detail fields are written first, then the same two volatile writes, so a reader that reads
   * {@link #activeState()} first sees the detail of that state (no extra volatile write).
   *
   * @param startNanos {@code System.nanoTime()} at which the step started
   * @param targetId {@code DB_TARGET} or {@code HOST} id, 0 when unknown
   * @param sql the running statement's {@link SqlState}, or null
   * @param path the raw path (or the operation) of an outgoing call, never sent as is: the snapshot
   *     thread renders it; or null
   * @param method the HTTP method of an outgoing call, or null
   */
  void active(
      int state,
      long nameId,
      long startNanos,
      long targetId,
      SqlState sql,
      String path,
      String method) {
    stepStartNanos = startNanos;
    stepTargetId = targetId;
    stepFetch = null;
    stepSql = sql;
    stepPath = path;
    stepMethod = method;
    activeNameId = nameId;
    activeState = state;
  }

  /**
   * {@code executeQuery} returned the result set of {@code fetch} at {@code startNanos}: the
   * transaction now reads rows ({@link #ACTIVE_IN_FETCH}, C-319). Replaces the {@code leave} of the
   * SQL step, so the query costs one volatile write more than before (the state; the name stays the
   * SQL id and is only rewritten when it differs).
   */
  void fetching(FetchState fetch, long startNanos) {
    stepStartNanos = startNanos;
    stepTargetId = fetch.dbId;
    stepFetch = fetch;
    stepSql = null;
    stepPath = null;
    stepMethod = null;
    if (activeNameId != fetch.sqlId) {
      activeNameId = fetch.sqlId;
    }
    activeState = ACTIVE_IN_FETCH;
  }

  /**
   * The result set of {@code fetch} was closed: back to {@link #ACTIVE_IN_METHOD} when the
   * transaction still reads that one (a nested query may have replaced it meanwhile).
   */
  void fetchDone(FetchState fetch) {
    if (stepFetch == fetch && activeState == ACTIVE_IN_FETCH) {
      stepFetch = null;
      activeState = ACTIVE_IN_METHOD;
      activeNameId = 0L;
    }
  }

  /**
   * Back to {@link #ACTIVE_IN_METHOD} when the transaction is still in {@code state} (a step of
   * that kind ended); one volatile read when it is not.
   */
  void leave(int state) {
    if (activeState == state) {
      stepSql = null;
      stepPath = null;
      stepFetch = null;
      activeState = ACTIVE_IN_METHOD;
      activeNameId = 0L;
    }
  }

  /**
   * {@code System.nanoTime()} at which the current step began (read after {@link #activeState}).
   */
  public long stepStartNanos() {
    return stepStartNanos;
  }

  /** {@code DB_TARGET} or {@code HOST} id of the current step, 0 when unknown. */
  public long stepTargetId() {
    return stepTargetId;
  }

  /** The fetch state of the result set being read ({@link #ACTIVE_IN_FETCH}), or null. */
  public FetchState stepFetch() {
    return stepFetch;
  }

  /** The {@link SqlState} of the running statement ({@code IN_SQL}), or null. */
  public SqlState stepSql() {
    return stepSql;
  }

  /** The raw path or operation of the current outgoing call ({@code IN_HTTP}), or null. */
  public String stepPath() {
    return stepPath;
  }

  /** The HTTP method of the current outgoing call, or null. */
  public String stepMethod() {
    return stepMethod;
  }

  /** The {@code ACTIVE_*} state (proto {@code ActiveState} number). */
  public int activeState() {
    return activeState;
  }

  /** The {@code state_name_id} of {@link #activeState()}; 0 for a method. */
  public long activeNameId() {
    return activeNameId;
  }

  /** Remembers the DBC step {@code seq} that just opened (same thread as its end). */
  void dbcOpened(int seq, long nameId, long startNanos) {
    dbcSeq = seq;
    dbcNameId = nameId;
    dbcStartNanos = startNanos;
  }

  /**
   * True when {@code seq} is the DBC step that just opened, which is then forgotten (its pool name
   * id and start stay readable with {@link #dbcNameId()} and {@link #dbcStartNanos()}).
   */
  boolean dbcClosed(int seq) {
    if (dbcSeq < 0 || dbcSeq != seq) {
      return false;
    }
    dbcSeq = -1;
    return true;
  }

  /** The pool name id of the last DBC step that opened. */
  long dbcNameId() {
    return dbcNameId;
  }

  /** The start ({@code System.nanoTime()}) of the last DBC step that opened. */
  long dbcStartNanos() {
    return dbcStartNanos;
  }

  /**
   * The steps; null once the transaction ended without keeping them (the steps then travel with the
   * profile, if the sampler captured it).
   */
  public StepBuffer steps() {
    return steps;
  }

  /** Raw name of the thread that began the transaction (cut at 256 characters). */
  public String threadName() {
    return threadName;
  }

  /** {@code ThreadNames} form of {@link #threadName()} ({@code _other_} beyond the cap). */
  public String threadNameNormalized() {
    return threadNameNormalized;
  }

  /** Dictionary id of {@link #threadNameNormalized()} ({@code thread_name_id}), 0 if unknown. */
  public long threadNameId() {
    return threadNameId;
  }

  public String httpMethod() {
    return httpMethod;
  }

  public String path() {
    return path;
  }

  public String remoteIp() {
    return remoteIp;
  }

  public String userId() {
    return userId;
  }

  /**
   * Whitelisted request headers as name, value pairs ({@code [name0, value0, name1, ...]}, at most
   * 10 pairs, names lower case); empty when none was captured. Callers must not modify it.
   */
  public String[] headers() {
    return headers;
  }

  /** The {@code capture.request-id-header} value (C-124), or null. */
  public String requestId() {
    return requestId;
  }

  public String errorClass() {
    return errorClass;
  }

  public String errorMessage() {
    return errorMessage;
  }

  /**
   * FRAME dictionary id of {@code class.method(file)} of the error's first application frame
   * ({@code error_top_frame_id}, ADR-0010 C-131, C-237 (6)); 0 when there is none.
   */
  public long topAppFrameId() {
    return topAppFrameId;
  }

  /** {@code System.nanoTime()} at the end, -1 while running. */
  public long endNanos() {
    return endNanos;
  }

  public long endEpochMs() {
    return endEpochMs;
  }

  /** Elapsed nanoseconds (D-01: nanoTime difference only), -1 while running. */
  public long elapsedNanos() {
    return endNanos < 0 ? -1L : Math.max(0L, endNanos - context.startNanos);
  }

  /** CPU nanoseconds of the transaction's thread, -1 when not measured (missing, D-23). */
  public long cpuNanos() {
    return cpuNanos;
  }

  /** Bytes allocated by the transaction's thread, -1 when not measured (missing, D-23). */
  public long allocatedBytes() {
    return allocatedBytes;
  }

  /** {@code xlog.flags} bits of ADR-0007 C-69 ({@link TraceContext#flags()}). */
  public int flags() {
    return context.flags();
  }

  /**
   * The JDBC resource state of this transaction (10 §20.1); created when {@code create} and none
   * exists (any thread of the transaction; one wins a race), else null when none.
   */
  public JdbcTxState jdbc(boolean create) {
    JdbcTxState state = jdbc;
    if (state != null || !create) {
      return state;
    }
    state = new JdbcTxState();
    if (JdbcStates.UPDATER.compareAndSet(this, null, state)) {
      return state;
    }
    return jdbc;
  }

  /** {@code TransactionRecord.jdbc_issue_flags} (10 §20.1, C-310); 0 when none. */
  public int jdbcIssueFlags() {
    JdbcTxState state = jdbc;
    return state == null ? 0 : state.flags();
  }

  /**
   * True when the sampler chose to send the profile (10 §9.2 step 3). Stays true when the profile
   * queue then dropped it ({@code profile_dropped_total}, D-07 "LOST").
   */
  public boolean profileCaptured() {
    return profileCaptured;
  }

  /** {@code Sampler.NONE}, {@code ERROR}, {@code SLOW} or {@code RANDOM}. */
  public int samplerReason() {
    return samplerReason;
  }

  /** Steps that started in this transaction (11 {@code total_steps}). */
  public long totalSteps() {
    return totalSteps;
  }

  /** True when steps beyond {@code max-steps} were summarized (11 {@code truncated}). */
  public boolean truncated() {
    return truncated;
  }

  @Override
  public long createdNanos() {
    return createdNanos;
  }

  /**
   * Rough heap size in bytes (transaction queue byte bound, 10 §10.1, N-02): fixed at the end so
   * that the queue adds and subtracts the same value.
   */
  @Override
  public long estimatedBytes() {
    long fixed = estimatedBytes;
    return fixed >= 0 ? fixed : computeBytes();
  }

  private long computeBytes() {
    long bytes = BASE_BYTES;
    bytes += chars(context.serviceName) + chars(threadNameNormalized);
    bytes += chars(threadName) + chars(httpMethod) + chars(path) + chars(remoteIp);
    bytes += chars(userId) + chars(errorClass) + chars(errorMessage) + chars(requestId);
    String[] pairs = headers;
    for (String value : pairs) {
      bytes += chars(value);
    }
    StepBuffer buffer = steps;
    if (buffer != null) {
      bytes += buffer.estimatedBytes();
    }
    return bytes;
  }

  private static long chars(String value) {
    return value == null ? 0L : 40L + 2L * value.length();
  }
}
