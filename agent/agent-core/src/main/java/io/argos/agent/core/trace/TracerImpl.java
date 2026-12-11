/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.trace;

import io.argos.agent.bootstrap.AgentControl;
import io.argos.agent.bootstrap.CaptureConfig;
import io.argos.agent.bootstrap.ConnTrack;
import io.argos.agent.bootstrap.DictKind;
import io.argos.agent.bootstrap.FailureKind;
import io.argos.agent.bootstrap.FetchState;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.ModuleHealth;
import io.argos.agent.bootstrap.Scope;
import io.argos.agent.bootstrap.SqlState;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.config.RuntimeConfig;
import io.argos.agent.core.context.Propagation;
import io.argos.agent.core.context.PropagationSettings;
import io.argos.agent.core.context.ThreadNames;
import io.argos.agent.core.context.TraceStateCodec;
import io.argos.agent.core.context.VirtualThreads;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.jdbc.JdbcLeakSettings;
import io.argos.agent.core.jdbc.JdbcLeakTracker;
import io.argos.agent.core.jdbc.JdbcTxState;
import io.argos.agent.core.log.AgentLogger;
import io.argos.agent.core.logs.ConsoleCapture;
import io.argos.agent.core.logs.LogCollector;
import io.argos.agent.core.masking.Masker;
import io.argos.agent.core.metric.MicrometerRegistry;
import io.argos.agent.core.metric.PeakGauge;
import io.argos.agent.core.metric.PoolRegistry;
import io.argos.agent.core.metric.TomcatRegistry;
import io.argos.agent.core.sql.BindParameterCapturer;
import io.argos.agent.core.sql.DbIdentity;
import io.argos.agent.core.sql.SqlIds;
import io.argos.agent.core.stats.PoolWaitCounters;
import io.argos.agent.core.stats.StatsAggregator;
import io.argos.agent.core.transport.AgentSession;
import io.argos.agent.core.transport.Queues;
import io.argos.sql.SqlNormalizer;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The core's {@link Tracer} (10 §3, §7.1, §8, §9.1, §9.2, §9.5). Every method is non-blocking,
 * bounded, takes no lock and never throws to the caller (10 §5.3, N-05); the only wait is the one
 * of {@link TxIdGenerator} above 2,048 transactions per millisecond (10 §9.5, C-91).
 *
 * <p><b>Thread binding</b> (10 §8): one {@code ThreadSlots.Slot} per thread in a static {@link
 * ThreadLocal}; {@link #begin} and {@link #activate} push a binding with its own open-step stack,
 * {@link #end} and {@link Scope#close()} pop it. The parent of a step is the innermost open step of
 * the current activation scope (10 §9.1, WO-02 D-14 fixed): a worker's ASYNC step never becomes the
 * parent of request-thread steps. The chain holds at most 64 bindings ({@code
 * ThreadSlots.Binding.MAX_BINDINGS}, 10 §14): an {@link #activate} on a full chain cuts it, binds
 * its context alone and counts {@code argos_agent_scope_chain_cut_total}.
 *
 * <p><b>Leaked context</b> (10 §7.1 "잔존 컨텍스트"): {@link #begin} on a thread whose root binding still
 * holds a running transaction (the previous request leaked it) ends that transaction first with
 * status 599, {@code error=true} and the C-69 {@code leaked} flag, and counts {@code
 * argos_agent_transactions_leaked_total}. A left-over activation (a scope that was never closed) is
 * only unbound: its transaction belongs to another thread and is still running there. A transaction
 * that was unbound on purpose ({@code activate(null)}, the servlet's ASYNC_PENDING hand-over) is
 * not a leak either and keeps running. Callers that may nest transactions on purpose (custom {@code
 * as-transaction} methods, WO-18) check {@link #current()} first.
 *
 * <p><b>End</b> (10 §9.2): elapsed = end - start of {@code System.nanoTime()} values only (D-01,
 * T-ACC-01); CPU and allocation deltas from {@link ThreadMeter} when the transaction began and
 * ended on the same platform thread, else missing (D-23, C-4); the record always goes to the
 * transaction queue; the {@link Sampler} decides the profile, which goes to the profile queue (a
 * failed offer keeps {@code profile_captured=true} and counts {@code profile_dropped_total});
 * active-registry removal and unbinding always run.
 *
 * <p>Two ways to build one: {@link #builder()} (the agent, through {@link TraceRuntime}: queues,
 * counters, registry) and {@link #TracerImpl(Dictionary, Sink, AgentControl, TxIdGenerator, int,
 * int)} (module tests: every ended transaction, steps included, goes to a {@link Sink}).
 */
public final class TracerImpl implements Tracer {
  /** Receives ended transactions on the ending thread (module tests); must not block. */
  public interface Sink {
    void accept(Transaction tx);
  }

  /**
   * Handles {@link Tracer#moduleError} (the agent's self-protection, 10 §5.2, §14: counters, WARN,
   * module disabling); called on application threads, must not block or throw.
   */
  public interface ModuleErrors {
    void moduleError(int moduleId, Throwable error);
  }

  /** Upper bound of a service name (the same bound as {@link #setServiceName}). */
  static final int MAX_SERVICE_NAME_CHARS = 1024;

  /** HTTP status of a transaction ended because its context leaked (10 §7.1). */
  public static final int LEAKED_STATUS = 599;

  /** Most frames of an ERROR step (10 §14 "스택(30/64)", 11 §4.3 {@code frame_ids} of ERROR). */
  public static final int MAX_ERROR_FRAMES = 30;

  private final Dictionary dictionary;
  private final SqlIds sqlIds;

  /** The JDBC target ids (10 §6.3 DbInfo), created by the first JDBC call (never on premain). */
  private final AtomicReference<DbIdentity> dbIdentity = new AtomicReference<DbIdentity>();

  private final AgentControl control;
  private final TxIdGenerator txIds;
  private final AgentCounters counters;

  /** Application log collection (ADR-0010 C-280); off until {@code logs.enabled} is set. */
  private final LogCollector logs;

  /**
   * Console capture (ADR-0010 C-280 (11)): null until the console module is installed ({@link
   * #enableConsole()}), so the default configuration loads none of its classes.
   */
  private volatile ConsoleCapture console;

  private final ActiveRegistry activeRegistry;
  private final Queues queues;
  private final Sink sink;
  private final TraceClock clock;
  private final boolean retainSteps;
  private final ThreadNames threadNames;
  private final ModuleErrors moduleErrors;
  private final int errorThreshold;

  private volatile int maxSteps;
  private volatile Sampler sampler;
  private volatile ThreadMeter threadMeter;
  private volatile CaptureConfig captureOverride;
  private volatile IgnoreRules ignoreRules = IgnoreRules.defaults();
  private volatile ServiceNames serviceNames = new ServiceNames(ServiceNames.DEFAULT_MAX);

  /** {@code propagation.*} (10 §8, SEC-38; WO-14). */
  private volatile PropagationSettings propagation = PropagationSettings.DEFAULTS;

  /**
   * {@code ServerHello.app_id} and {@code instance_id} of the current session, for the {@code
   * argos} {@code tracestate} entry (10 §8; WO-14); 0 before the first session.
   */
  private volatile long sessionAppId;

  private volatile long sessionInstanceId;

  /** {@code capture.trusted-proxies} of the last capture snapshot, compiled (WO-12, SEC-37). */
  private volatile RemoteIps.Trusted trustedProxies = RemoteIps.Trusted.NONE;

  /** {@code capture.user-id.*} (WO-12, 16 §6.3, ADR-0010 C-125). */
  private final UserIds userIds;

  /**
   * The class-name prefixes of {@code instrumentation.app-packages} ({@link ErrorFrames#prefixes})
   * for {@code error_top_frame_id} (WO-19, C-237 (6)); null until the packages are installed off
   * the premain thread ({@link #setAppPackages}, {@link #setAppPackagesIfUnset}): an error before
   * that has no application frame (0).
   */
  private final AtomicReference<String[]> appPackagePrefixes = new AtomicReference<String[]>();

  /**
   * The pool and Tomcat registries (WO-13, 10 §6.4), created by their first use: an application
   * thread that registers a pool or connector, or the agent thread that reads them. Never on the
   * premain thread, so the start path loads none of their classes (ADR-0009 C-79).
   */
  private final AtomicReference<PoolRegistry> pools = new AtomicReference<PoolRegistry>();

  private final AtomicReference<TomcatRegistry> connectors = new AtomicReference<TomcatRegistry>();

  /** Micrometer registries of the application (ADR-0010 C-279 A (4)), created on first use. */
  private final AtomicReference<MicrometerRegistry> meterRegistries =
      new AtomicReference<MicrometerRegistry>();

  /** {@code redis.capture-key} (ADR-0010 C-279 A (1)). */
  private volatile boolean redisCaptureKey;

  /**
   * HTTP transactions in progress (C-279 (7)), created by the first HTTP begin (not at premain).
   */
  private final AtomicReference<PeakGauge> httpInflight = new AtomicReference<PeakGauge>();

  /** {@code app.instance} is not configured: the first connector names the instance. */
  private final boolean instanceNameFromConnector;

  /**
   * Told on every {@link #begin} on a virtual thread (10 §8, §10.2 {@code InstanceUpdate}: virtual
   * thread use, F-A30); null: {@link SessionVirtualThreadUse} (loaded on the first such begin, not
   * in premain).
   */
  private final Runnable virtualThreadUse;

  /**
   * The full SQL and external-call statistics (10 §9.3, WO-16) and the connection waits per pool
   * (13 §3.5, C-68), created by their first use like the registries above (never on premain, C-79).
   */
  private final AtomicReference<StatsAggregator> stats = new AtomicReference<StatsAggregator>();

  private final AtomicReference<PoolWaitCounters> poolWaits =
      new AtomicReference<PoolWaitCounters>();

  /**
   * JDBC resource tracking (JENNIFER P0, 10 §20.1, ADR-0011 C-309), created by its first use like
   * the registries above (never on premain, C-79); {@link #jdbcStartConfig} is the configuration it
   * starts from until a running one exists.
   */
  private final AtomicReference<JdbcLeakTracker> jdbcLeaks = new AtomicReference<JdbcLeakTracker>();

  private volatile AgentConfig jdbcStartConfig;

  /** {@code stats.window-seconds} and {@code stats.max-keys} of the aggregator created later. */
  private final int statsWindowSeconds;

  private final int statsMaxKeys;

  /**
   * A tracer for module tests: every ended transaction, with its steps, goes to {@code sink}; no
   * queues, a private {@link AgentCounters}, the default sampler, no CPU or allocation meter.
   *
   * @param control capability to disable modules (may be null in unit tests)
   * @param maxSteps {@code sampling.profile.max-steps}
   * @param errorThreshold {@code instrumentation.error-threshold}: advice errors that disable a
   *     module
   */
  public TracerImpl(
      Dictionary dictionary,
      Sink sink,
      AgentControl control,
      TxIdGenerator txIds,
      int maxSteps,
      int errorThreshold) {
    this(
        builder()
            .dictionary(dictionary)
            .sink(sink)
            .control(control)
            .txIds(txIds)
            .maxSteps(maxSteps)
            .errorThreshold(errorThreshold)
            .retainSteps(true));
  }

  private TracerImpl(Builder b) {
    this.counters = b.counters != null ? b.counters : new AgentCounters();
    this.logs = new LogCollector(counters);
    this.dictionary = b.dictionary != null ? b.dictionary : new Dictionary(counters);
    this.sqlIds =
        new SqlIds(
            dictionary,
            b.sqlNormalizer != null ? b.sqlNormalizer : SqlNormalizer.defaults(),
            counters);
    this.control = b.control;
    this.clock = b.clock != null ? b.clock : TraceClock.SYSTEM;
    this.txIds =
        b.txIds != null
            ? b.txIds
            : b.clock == null
                ? new TxIdGenerator()
                : new TxIdGenerator(TxIdGenerator.provisionalNode(), new WallClock(clock));
    this.activeRegistry = b.activeRegistry;
    this.queues = b.queues;
    this.sink = b.sink;
    this.retainSteps = b.retainSteps || b.sink != null;
    this.threadNames = new ThreadNames(ThreadNames.DEFAULT_MAX);
    this.moduleErrors = b.moduleErrors;
    this.errorThreshold = b.errorThreshold;
    this.maxSteps = b.maxSteps;
    this.sampler = b.sampler != null ? b.sampler : Sampler.defaults();
    this.threadMeter = b.threadMeter != null ? b.threadMeter : ThreadMeter.NONE;
    this.userIds = new UserIds(counters, b.userIdSalts);
    this.instanceNameFromConnector = b.instanceNameFromConnector;
    this.virtualThreadUse = b.virtualThreadUse;
    this.statsWindowSeconds = b.statsWindowSeconds;
    this.statsMaxKeys = b.statsMaxKeys;
    if (b.stats != null) {
      this.stats.set(b.stats);
    }
    if (b.poolWaits != null) {
      this.poolWaits.set(b.poolWaits);
    }
    if (b.pools != null) {
      this.pools.set(b.pools);
    }
    if (b.connectors != null) {
      this.connectors.set(b.connectors);
    }
  }

  /** A builder of the agent's tracer ({@link TraceRuntime}). */
  public static Builder builder() {
    return new Builder();
  }

  // --- binding ------------------------------------------------------------------------------

  @Override
  public TraceContext current() {
    ThreadSlots.Slot slot = ThreadSlots.current();
    return slot == null ? null : slot.context();
  }

  @Override
  public TraceContext begin(int kind, String entryName, long startNanos) {
    return begin(kind, entryName, startNanos, null, null);
  }

  /**
   * {@inheritDoc}
   *
   * <p>W3C checks: {@link Propagation#parseTraceparent} and {@link TraceStateCodec#sanitize}; the
   * header values are never logged (SEC-26).
   */
  @Override
  public TraceContext begin(
      int kind, String entryName, long startNanos, String traceparent, String tracestate) {
    try {
      ThreadSlots.Slot slot = ThreadSlots.currentOrCreate();
      endLeftOver(slot);
      Thread thread = Thread.currentThread();
      boolean virtual = VirtualThreads.isVirtual(thread);
      ThreadMeter meter = threadMeter;
      long cpuStart = virtual ? -1L : meter.cpuNanos();
      long allocStart = virtual ? -1L : meter.allocatedBytes();
      // T-ACC-11: start_ts is the millisecond the generator put into tx_id, i.e. one wall-clock
      // read for both. A second read (before or after next()) differs from tx_id >> 23 by the
      // wait for the next millisecond (10 §9.5) or by any preemption between the two reads (2 ms
      // seen on the WO-10 laptop, 2 of 3.2 million). The default generator reads this tracer's
      // clock (constructor), so an injected clock (T-ACC-01) still sets start_ts.
      long txId = txIds.next();
      long epochMs = TxIdGenerator.epochMillisOf(txId);
      SplittableRandom random = TraceIds.random();
      long[] parent = Propagation.parseTraceparent(traceparent);
      long traceHigh;
      long traceLow;
      long parentSpan;
      String state = null;
      int callerApp = 0;
      if (parent != null) {
        // 10 §8: adopt the trace id; the incoming span is the parent, the transaction a new span.
        traceHigh = parent[0];
        traceLow = parent[1];
        parentSpan = parent[2];
        state = TraceStateCodec.sanitize(tracestate);
        callerApp = TraceStateCodec.callerAppId(state);
      } else {
        traceHigh = TraceIds.traceIdHigh(epochMs, random);
        traceLow = TraceIds.nonZero(random);
        parentSpan = 0L;
      }
      TraceContext ctx =
          new TraceContext(
              txId,
              traceHigh,
              traceLow,
              TraceIds.nonZero(random),
              parentSpan,
              kind,
              startNanos,
              epochMs,
              thread,
              virtual,
              cpuStart,
              allocStart,
              state,
              callerApp);
      ctx.serviceName = entryName;
      threadName(slot, thread);
      ctx.coreRef = new Transaction(ctx, maxSteps, slot.rawName, slot.normalizedName, slot.nameId);
      slot.bind(new ThreadSlots.Binding(ctx, null, slot, true));
      if (activeRegistry != null) {
        activeRegistry.add(ctx);
      }
      if (kind == Kind.HTTP) {
        // C-279 (7): argos_http_inflight_max; the one end of complete() takes it back.
        httpInflight().increment();
      }
      if (virtual) {
        Runnable use = virtualThreadUse;
        if (use != null) {
          use.run();
        } else {
          SessionVirtualThreadUse.report();
        }
      }
      return ctx;
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.begin", "transaction begin failed: {}", t.toString());
      return null;
    }
  }

  /**
   * 10 §7.1: a running transaction still bound to this thread when a new one begins. The walk stops
   * at an explicit unbind ({@code activate(null)}, a binding without context): what lies below it
   * was handed over on purpose, such as a servlet request that went asynchronous (ASYNC_PENDING, 10
   * §7.1) and is still running on another thread; it is not a leak. The whole chain is dropped
   * either way, so the new transaction starts on an empty binding stack. The leaked flag and the
   * counter belong to the end that wins ({@link #endByAgent}): a transaction that another thread
   * ends at the same moment keeps its own record.
   */
  private void endLeftOver(ThreadSlots.Slot slot) {
    ThreadSlots.Binding left = slot.binding();
    if (left == null) {
      return;
    }
    ThreadSlots.Binding binding = left;
    while (binding != null && binding.ctx != null) {
      TraceContext old = binding.ctx;
      if (binding.root && old != null && !old.isEnded()) {
        endByAgent(old, false, clock.nanoTime());
      }
      binding = binding.previous;
    }
    slot.bind(null);
  }

  /** Caches the thread's raw and normalized names (thread_name_id) in its slot. */
  private void threadName(ThreadSlots.Slot slot, Thread thread) {
    String raw = thread.getName();
    if (raw != null && raw.length() > ThreadNames.MAX_NAME_CHARS) {
      raw = raw.substring(0, ThreadNames.MAX_NAME_CHARS);
    }
    if (slot.normalizedName != null && raw != null && raw.equals(slot.rawName)) {
      return;
    }
    String candidate = ThreadNames.normalize(raw);
    String normalized = threadNames.admit(candidate);
    if (ThreadNames.OTHER.equals(normalized) && !ThreadNames.OTHER.equals(candidate)) {
      // 10 §8: beyond 1,000 distinct names (once per thread and name, the slot caches it).
      counters.incDictionaryOverflow(DictKind.THREAD);
    }
    slot.rawName = raw;
    slot.normalizedName = normalized;
    slot.nameId = dictionary.id(DictKind.THREAD, normalized);
  }

  @Override
  public Scope activate(TraceContext ctx) {
    try {
      ThreadSlots.Slot slot = ThreadSlots.currentOrCreate();
      ThreadSlots.Binding previous = slot.binding();
      TraceContext current = previous == null ? null : previous.ctx;
      if (current == ctx) {
        return Scope.NOOP;
      }
      if (previous != null && previous.depth >= ThreadSlots.Binding.MAX_BINDINGS) {
        // 10 §14 "상한": scopes that are never closed would grow the chain without bound. Cut it:
        // the new context is bound as usual (its steps must not land in another transaction) and
        // its close() leaves the thread without a context; the old chain becomes garbage.
        previous = null;
        counters.incScopeChainCut();
        AgentLogger.warnOnce(
            "tracer.scope-chain",
            "{} context activations on one thread were never closed; the chain was cut (an"
                + " instrumentation does not close its scopes)",
            ThreadSlots.Binding.MAX_BINDINGS);
      }
      ThreadSlots.Binding binding = new ThreadSlots.Binding(ctx, previous, slot, false);
      slot.bind(binding);
      return binding;
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.activate", "context activation failed: {}", t.toString());
      return Scope.NOOP;
    }
  }

  /** The binding of {@code ctx} on this thread (the top binding), or null. */
  private static ThreadSlots.Binding binding(TraceContext ctx) {
    ThreadSlots.Slot slot = ThreadSlots.current();
    if (slot == null) {
      return null;
    }
    ThreadSlots.Binding top = slot.binding();
    return top != null && top.ctx == ctx ? top : null;
  }

  // --- end ----------------------------------------------------------------------------------

  @Override
  public void end(
      TraceContext ctx,
      int status,
      String errorClass,
      String errorMessage,
      Throwable error,
      long endNanos) {
    if (ctx == null) {
      return;
    }
    try {
      unbind(ctx);
      if (ctx.markEnded()) {
        complete(ctx, status, errorClass, errorMessage, error, endNanos);
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.end", "transaction end failed: {}", t.toString());
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>{@code streaming} is set after {@link TraceContext#markEnded()} was won and before the
   * record is built; a losing call only drops this thread's binding, like a second {@link #end}.
   */
  @Override
  public void endStreaming(TraceContext ctx, int status, Throwable error, long endNanos) {
    if (ctx == null) {
      return;
    }
    try {
      unbind(ctx);
      if (ctx.markEnded()) {
        ctx.streaming = true;
        complete(ctx, status, null, null, error, endNanos);
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.end", "transaction end failed: {}", t.toString());
    }
  }

  /**
   * Ends {@code ctx} at {@code transaction.max-duration-ms} ({@code MaxDurationEnforcer}, 10 §6.7,
   * §13.1, F-A34): the status recorded so far (599, {@link #LEAKED_STATUS}, when none was), {@code
   * timed_out}, the C-69 {@code leaked} flag and {@code argos_agent_transactions_leaked_total}.
   * Agent core only, not part of {@link io.argos.agent.bootstrap.Tracer}.
   *
   * @return true when this call ended the transaction; false when another end came first (its
   *     record is left unchanged: no flag, no counter)
   */
  public boolean endTimedOut(TraceContext ctx, long endNanos) {
    return endByAgent(ctx, true, endNanos);
  }

  /**
   * An end the agent decides itself: a context leaked on its thread (10 §7.1, status 599) or {@code
   * transaction.max-duration-ms} ({@code timedOut}). Unbind, then {@link TraceContext#markEnded()};
   * only the winner of that single end sets {@code timed_out}, the {@code leaked} flag and counts
   * {@code argos_agent_transactions_leaked_total}, before the record is built. A concurrent end by
   * the instrumentation that wins keeps its record unchanged. Never throws.
   */
  private boolean endByAgent(TraceContext ctx, boolean timedOut, long endNanos) {
    if (ctx == null) {
      return false;
    }
    boolean won = false;
    try {
      unbind(ctx);
      if (!ctx.markEnded()) {
        return false;
      }
      won = true;
      int status = LEAKED_STATUS;
      if (timedOut) {
        ctx.timedOut = true;
        int recorded = ctx.status;
        status = recorded > 0 ? recorded : LEAKED_STATUS;
      }
      ctx.addFlags(TraceContext.FLAG_LEAKED);
      counters.incTransactionLeaked();
      complete(ctx, status, null, null, null, endNanos);
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.end", "transaction end failed: {}", t.toString());
    }
    return won;
  }

  /**
   * The end after {@link TraceContext#markEnded()} was won: the record ({@link #finish}), then the
   * active-registry removal and the release of the core state, always.
   */
  private void complete(
      TraceContext ctx,
      int status,
      String errorClass,
      String errorMessage,
      Throwable error,
      long endNanos) {
    if (ctx.kind == Kind.HTTP) {
      httpInflight().decrement();
    }
    Transaction tx = transaction(ctx);
    if (tx == null) {
      return;
    }
    try {
      finish(ctx, tx, status, errorClass, errorMessage, error, endNanos);
    } finally {
      if (activeRegistry != null) {
        activeRegistry.remove(ctx);
      }
      // WO-02 A-3: a context still referenced elsewhere (an async store value) must not keep
      // the steps alive after the end.
      ctx.coreRef = null;
    }
  }

  private static void unbind(TraceContext ctx) {
    ThreadSlots.Slot slot = ThreadSlots.current();
    if (slot == null) {
      return;
    }
    ThreadSlots.Binding top = slot.binding();
    if (top != null && top.ctx == ctx) {
      slot.bind(top.previous);
    }
  }

  private void finish(
      TraceContext ctx,
      Transaction tx,
      int status,
      String errorClass,
      String errorMessage,
      Throwable error,
      long endNanos) {
    String errorType = errorClass;
    String message = errorMessage;
    if (error != null) {
      if (errorType == null) {
        errorType = error.getClass().getName();
      }
      if (message == null) {
        message = error.getMessage();
      }
    }
    // SEC-36: cut the input to 64 KiB, mask with the installed set (16 §6.6 defaults and
    // capture.mask-patterns), then cut to capture.error-message-max-length.
    if (message != null) {
      message = Masker.current().maskMessage(message, Math.max(0, capture().errorMessageMax()));
    }
    ctx.status = status;
    if (errorType != null || status >= 500) {
      ctx.error = true;
    }
    ctx.serviceName = finalServiceName(ctx);
    // capture.user-id.source mdc:<key> without a value in any log event (C-125 (3)).
    userIds.atEnd(tx, capture());

    long cpu = -1L;
    long allocated = -1L;
    if (Thread.currentThread() == ctx.thread.get()) {
      ThreadMeter meter = threadMeter;
      if (ctx.cpuStartNanos >= 0) {
        long now = meter.cpuNanos();
        cpu = now >= 0 ? Math.max(0L, now - ctx.cpuStartNanos) : -1L;
      }
      if (ctx.allocStartBytes >= 0) {
        long now = meter.allocatedBytes();
        allocated = now >= 0 ? Math.max(0L, now - ctx.allocStartBytes) : -1L;
      }
    }

    StepBuffer steps = tx.steps();
    if (error != null) {
      errorStack(tx, steps, errorType, error, endNanos);
    }
    // 10 §20.1: CONNECTION_NOT_CLOSED and pending issues of this transaction, before sealing.
    jdbcAtEnd(ctx, tx, endNanos);
    steps.seal();
    if (steps.summarized()) {
      ctx.addFlags(TraceContext.FLAG_SUMMARIZED);
    }
    long now = clock.nanoTime();
    long endMs = clock.currentTimeMillis();
    tx.finish(errorType, message, endNanos, endMs, cpu, allocated, now);
    // ADR-0011 C-330: the per-second cap of normal profiles counts in the wall-clock second of the
    // end; errors, slow transactions and the JDBC_ISSUE reason below are never held back by it.
    int reason =
        sampler.decideAtEnd(
            ctx.error, Math.max(0L, endNanos - ctx.startNanos), ctx.serviceName, endMs);
    boolean capped = reason == Sampler.NONE_CAPPED;
    if (capped) {
      reason = Sampler.NONE;
    }
    if (reason == Sampler.NONE && tx.jdbcIssueFlags() != 0 && jdbcProfileAllowed()) {
      // C-310: a transaction with a JDBC resource issue sends its profile like an error one.
      reason = Sampler.JDBC_ISSUE;
    }
    if (capped && reason == Sampler.NONE) {
      // ADR-0011 C-330 (6): a normal transaction left without a profile by the per-second cap.
      counters.incProfileCapped();
    }
    tx.sampled(reason);
    ProfileRecord profile =
        reason != Sampler.NONE && queues != null
            ? new ProfileRecord(ctx.txId, ctx.startEpochMs, ctx.kind, steps, now)
            : null;
    if (!retainSteps) {
      tx.detachSteps();
    }
    tx.fixEstimate();
    if (sink != null) {
      sink.accept(tx);
    }
    if (queues != null) {
      queues.transaction().offer(tx);
      if (profile != null) {
        // A profile the queue drops (now or later, to make room) counts profile_dropped_total.
        queues.profile().offer(profile);
      }
    }
  }

  /**
   * The stack of the error a transaction ends with (ADR-0010 C-222 (1), C-237 (6); WO-19), before
   * the step buffer is sealed:
   *
   * <ul>
   *   <li>one top-level {@link StepType#ERROR} step at the end time, with no duration, on the
   *       ending thread: {@code name_id} = the CLASS dictionary id of the error class, {@code
   *       error=true}, no detail (the message is on the record), and the first {@code
   *       capture.stack-depth} frames (at most {@value #MAX_ERROR_FRAMES}) as {@code
   *       class.method(file:line)} FRAME ids, through the same path as {@link #stepStack}. The
   *       server takes the representative stack of the error group from it (12 §3.5 (4)). A
   *       transaction in summary mode (every {@code max-steps} slot taken) or sealed by a
   *       concurrent end gets none: the step cannot be recorded, and a summary entry would carry no
   *       stack;
   *   <li>the transaction's {@code topAppFrameId} ({@code error_top_frame_id}): the FRAME id of
   *       {@code class.method(file)} (no line, C-131 fingerprint) of the first frame of the whole
   *       stack in an application package ({@link ErrorFrames}), 0 when there is none or the
   *       packages are not known yet. Independent of the summary mode.
   * </ul>
   *
   * Only for a {@link Throwable}: an error status without one ({@code sendError(500)}) records no
   * ERROR step. Reads the stack once ({@link Throwable#getStackTrace()} returns a copy; the error
   * itself is not changed). A failure here is logged once and never loses the record.
   */
  private void errorStack(
      Transaction tx, StepBuffer steps, String errorType, Throwable error, long endNanos) {
    try {
      StackTraceElement[] frames = error.getStackTrace();
      int top = ErrorFrames.topAppFrame(frames, appPackagePrefixes.get());
      if (top >= 0) {
        tx.topAppFrame(dictionary.id(DictKind.FRAME, frameText(frames[top], false)));
      }
      if (steps == null) {
        return;
      }
      long nameId = errorType == null ? 0L : dictionary.id(DictKind.CLASS, errorType);
      int seq =
          steps.startRecorded(
              StepType.ERROR, nameId, 0L, endNanos, StepBuffer.NO_PARENT, Thread.currentThread());
      if (seq < 0) {
        return;
      }
      stack(steps, seq, frames, Integer.MAX_VALUE);
      steps.end(seq, 0, true, 0L, endNanos);
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.error-stack", "error stack failed: {}", t.toString());
    }
  }

  /**
   * The service name a transaction ends with: the candidate the modules left on the context
   * resolved by {@link ServiceNameResolver} (an HTTP name that no module fixed, including the
   * servlet module's {@code HttpServletMapping} candidate, gets the F-A29 fallback normalization;
   * every name is cut to {@link #MAX_SERVICE_NAME_CHARS}), then subject to the per-agent cap
   * ({@link ServiceNames}).
   */
  private String finalServiceName(TraceContext ctx) {
    String name = ServiceNameResolver.resolve(ctx.kind, ctx.serviceName, ctx.serviceFixed);
    String admitted = serviceNames.admit(name);
    if (name != null && admitted != null && !admitted.equals(name)) {
      counters.incServiceDictionaryOverflow();
    }
    return admitted;
  }

  // --- steps --------------------------------------------------------------------------------

  @Override
  public int stepStart(TraceContext ctx, int type, long nameId, long targetId, long startNanos) {
    return step(ctx, type, nameId, targetId, startNanos, null);
  }

  /**
   * {@inheritDoc}
   *
   * <p>The statement's state becomes the active detail of the SQL step (10 §20.2): the snapshot
   * thread reads the bind values already rendered in it, nothing is built here.
   */
  @Override
  public int sqlStepStart(
      TraceContext ctx, SqlState state, long sqlId, long dbId, long startNanos) {
    return step(ctx, StepType.SQL, sqlId, dbId, startNanos, state);
  }

  private int step(
      TraceContext ctx, int type, long nameId, long targetId, long startNanos, SqlState sql) {
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return -1;
      }
      StepBuffer steps = tx.steps();
      ThreadSlots.Binding scope = binding(ctx);
      int parent = scope == null ? StepBuffer.NO_PARENT : scope.parent(steps);
      int seq = steps.start(type, nameId, targetId, startNanos, parent, Thread.currentThread());
      if (scope != null && seq >= 0 && seq < StepBuffer.SUMMARY_SEQ_BASE) {
        scope.push(seq);
      }
      if (type == StepType.SQL) {
        tx.active(Transaction.ACTIVE_IN_SQL, nameId, startNanos, targetId, sql, null, null);
      } else if (type == StepType.DBC) {
        tx.active(Transaction.ACTIVE_IN_DBC_WAIT, targetId, startNanos, targetId, null, null, null);
        tx.dbcOpened(seq, nameId, startNanos);
      }
      return seq;
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.step", "step start failed: {}", t.toString());
      return -1;
    }
  }

  /** {@inheritDoc} ({@link Transaction#fetching}: one volatile write, C-319) */
  @Override
  public void fetchStart(TraceContext ctx, FetchState fetch, long startNanos) {
    if (fetch == null) {
      return;
    }
    try {
      Transaction tx = open(ctx);
      if (tx != null && tx.activeState() == Transaction.ACTIVE_IN_SQL) {
        tx.fetching(fetch, startNanos);
      }
    } catch (Throwable t) {
      // The active state is informative only; the application call is unaffected.
    }
  }

  /** {@inheritDoc} ({@link Transaction#fetchDone}) */
  @Override
  public void fetchEnd(TraceContext ctx, FetchState fetch) {
    if (fetch == null) {
      return;
    }
    try {
      Transaction tx = open(ctx);
      if (tx != null) {
        tx.fetchDone(fetch);
      }
    } catch (Throwable t) {
      // The active state is informative only; the application call is unaffected.
    }
  }

  @Override
  public void stepEnd(TraceContext ctx, int seq, int status, boolean error, long rows, long nanos) {
    if (seq < 0) {
      return;
    }
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return;
      }
      StepBuffer steps = tx.steps();
      steps.end(seq, status, error, rows, nanos);
      ThreadSlots.Binding scope = binding(ctx);
      if (scope != null) {
        scope.remove(seq);
      }
      if (tx.dbcClosed(seq)) {
        poolWaits().record(tx.dbcNameId(), nanos - tx.dbcStartNanos());
        tx.leave(Transaction.ACTIVE_IN_DBC_WAIT);
      } else {
        // A summary handle has no type: it may be an SQL or DBC step.
        int type = seq < StepBuffer.SUMMARY_SEQ_BASE ? steps.type(seq) : 0;
        if (type == StepType.SQL || type == 0) {
          tx.leave(Transaction.ACTIVE_IN_SQL);
        }
        if (type == StepType.DBC || type == 0) {
          tx.leave(Transaction.ACTIVE_IN_DBC_WAIT);
        }
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.step", "step end failed: {}", t.toString());
    }
  }

  @Override
  public void stepFetch(TraceContext ctx, int seq, long rows, long fetchNanos) {
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return;
      }
      // Read once: an end() on another thread may detach the steps meanwhile.
      StepBuffer steps = tx.steps();
      if (steps != null) {
        steps.fetch(seq, rows, fetchNanos);
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.step", "step fetch failed: {}", t.toString());
    }
  }

  /** {@inheritDoc} ({@link StepBuffer#batch}, encoded as {@code ProfileStep.batch_size}) */
  @Override
  public void stepBatch(TraceContext ctx, int seq, int batchSize) {
    if (seq < 0 || batchSize < 1) {
      return;
    }
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return;
      }
      // Read once: an end() on another thread may detach the steps meanwhile.
      StepBuffer steps = tx.steps();
      if (steps != null) {
        steps.batch(seq, batchSize);
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.step", "step batch size failed: {}", t.toString());
    }
  }

  @Override
  public void stepDetail(TraceContext ctx, int seq, String detail) {
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return;
      }
      // Read once: an end() on another thread may detach the steps meanwhile.
      StepBuffer steps = tx.steps();
      if (steps != null) {
        steps.detail(seq, detail);
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.step", "step detail failed: {}", t.toString());
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>At most {@code maxDepth} frames, and never more than 64 ({@link
   * StepBuffer#MAX_STACK_FRAMES}) for a {@link StepType#STACK} step, {@code capture.stack-depth}
   * and {@value #MAX_ERROR_FRAMES} for an {@link StepType#ERROR} step, {@code capture.stack-depth}
   * for any other step (10 §14 "스택(30/64)").
   */
  @Override
  public void stepStack(TraceContext ctx, int seq, StackTraceElement[] frames, int maxDepth) {
    try {
      Transaction tx = open(ctx);
      if (tx == null || frames == null || seq < 0 || seq >= StepBuffer.SUMMARY_SEQ_BASE) {
        return;
      }
      stack(tx.steps(), seq, frames, maxDepth);
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.stack", "step stack failed: {}", t.toString());
    }
  }

  /** Sets the stack of a recorded step of {@code steps} within the caps of {@link #stepStack}. */
  private void stack(StepBuffer steps, int seq, StackTraceElement[] frames, int maxDepth) {
    if (steps == null || seq >= steps.size()) {
      return;
    }
    int type = steps.type(seq);
    int limit;
    if (type == StepType.STACK) {
      limit = StepBuffer.MAX_STACK_FRAMES;
    } else {
      int depth = Math.min(StepBuffer.MAX_STACK_FRAMES, capture().stackDepth());
      limit = type == StepType.ERROR ? Math.min(MAX_ERROR_FRAMES, depth) : depth;
    }
    steps.stack(seq, frameIds(frames, Math.min(maxDepth, limit)));
  }

  // --- application packages (error_top_frame_id, WO-19) ---------------------------------------

  /**
   * Installs the application packages ({@code instrumentation.app-packages}, configured or
   * inferred: {@code AppPackages.of(config).packages()}) the top application frame of an error is
   * looked up in. Called off the premain thread: by the remote wiring on {@code argos-sender}, by
   * {@code argos-watch} at its start, and by the runtime applier when the value changes remotely.
   * Errors that end afterwards use the new packages; an empty list finds no frame (0).
   */
  public void setAppPackages(java.util.List<String> packages) {
    appPackagePrefixes.set(ErrorFrames.prefixes(packages));
  }

  /**
   * {@link #setAppPackages} unless packages were already installed (a remote change wins over the
   * start value installed later by another thread).
   *
   * @return true when {@code packages} were installed
   */
  public boolean setAppPackagesIfUnset(java.util.List<String> packages) {
    return appPackagePrefixes.compareAndSet(null, ErrorFrames.prefixes(packages));
  }

  /** True once application packages were installed ({@link #setAppPackages}). */
  public boolean appPackagesKnown() {
    return appPackagePrefixes.get() != null;
  }

  /** FRAME dictionary ids of the first {@code maxDepth} frames ({@link #frameText}). */
  private long[] frameIds(StackTraceElement[] frames, int maxDepth) {
    int depth = Math.min(frames.length, Math.max(0, maxDepth));
    long[] ids = new long[depth];
    int kept = 0;
    for (int i = 0; i < depth; i++) {
      StackTraceElement frame = frames[i];
      if (frame != null) {
        ids[kept++] = dictionary.id(DictKind.FRAME, frameText(frame, true));
      }
    }
    return kept == depth ? ids : java.util.Arrays.copyOf(ids, kept);
  }

  /**
   * The FRAME dictionary text of a stack frame (10 §13.1): {@code class.method(file:line)} for the
   * frames of STACK and ERROR steps ({@code withLine}), {@code class.method(file)} without it (the
   * line-free form the error group fingerprint needs, so that a redeploy that moves lines keeps the
   * group, ADR-0010 C-131; WO-19 plan assumption). A frame without a file reads {@code (Unknown
   * Source)}, a native one {@code (Native Method)}, like {@link StackTraceElement#toString()}.
   */
  public static String frameText(StackTraceElement frame, boolean withLine) {
    StringBuilder out =
        new StringBuilder(frame.getClassName().length() + frame.getMethodName().length() + 32);
    out.append(frame.getClassName()).append('.').append(frame.getMethodName()).append('(');
    String file = frame.getFileName();
    if (frame.isNativeMethod()) {
      out.append("Native Method");
    } else if (file == null) {
      out.append("Unknown Source");
    } else {
      out.append(file);
      if (withLine && frame.getLineNumber() >= 0) {
        out.append(':').append(frame.getLineNumber());
      }
    }
    return out.append(')').toString();
  }

  // --- slow stacks (argos-watch, 10 §13.1, WO-19) ---------------------------------------------

  /**
   * Slow-stack samples taken of {@code ctx}'s transaction, or -1 when it has ended or is not a
   * transaction of this tracer. {@code argos-watch} only ({@code SlowStackWatcher}).
   */
  public static int stackCaptures(TraceContext ctx) {
    Transaction tx = open(ctx);
    return tx == null ? -1 : tx.stackCaptures();
  }

  /**
   * {@code nanoTime} of the last slow-stack sample of {@code ctx}'s transaction (0 before the
   * first). {@code argos-watch} only.
   */
  public static long lastStackNanos(TraceContext ctx) {
    Transaction tx = open(ctx);
    return tx == null ? 0L : tx.lastStackNanos();
  }

  /**
   * Records a slow-stack sample of {@code ctx}'s transaction (10 §13.1): a top-level {@link
   * StepType#STACK} step at {@code nowNanos} with no duration, on {@code thread} (the thread the
   * sample was taken of, not the calling {@code argos-watch}), whose stack is the first {@code
   * maxDepth} frames of {@code frames} (at most {@value StepBuffer#MAX_STACK_FRAMES}) as {@code
   * class.method(file:line)} FRAME ids. The sample counts for {@link #stackCaptures} even when it
   * cannot be kept; a transaction in summary mode gets no further sample (a STACK step is never
   * summarized), and an ended or sealed one none at all. Lock-free like every step write ({@link
   * StepBuffer}); never throws. Core only: the agent's own thread calls it, never advice.
   *
   * @return true when the STACK step was recorded
   */
  public boolean recordStack(
      TraceContext ctx, Thread thread, StackTraceElement[] frames, int maxDepth, long nowNanos) {
    try {
      Transaction tx = open(ctx);
      if (tx == null || frames == null) {
        return false;
      }
      tx.stackCaptured(nowNanos);
      StepBuffer steps = tx.steps();
      if (steps == null || steps.isSealed()) {
        return false;
      }
      if (steps.summarized()) {
        tx.stackCapturesDone();
        return false;
      }
      long[] ids = frameIds(frames, Math.min(maxDepth, StepBuffer.MAX_STACK_FRAMES));
      int seq = steps.startRecorded(StepType.STACK, 0L, 0L, nowNanos, StepBuffer.NO_PARENT, thread);
      if (seq < 0) {
        if (!steps.isSealed()) {
          tx.stackCapturesDone();
        }
        return false;
      }
      steps.stack(seq, ids);
      steps.end(seq, 0, false, 0L, nowNanos);
      return true;
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.slow-stack", "slow stack sample failed: {}", t.toString());
      return false;
    }
  }

  // --- transaction data ---------------------------------------------------------------------

  @Override
  public void setServiceName(TraceContext ctx, String name, boolean fix) {
    if (ctx == null || name == null || ctx.serviceFixed) {
      return;
    }
    ctx.serviceName =
        name.length() > MAX_SERVICE_NAME_CHARS ? name.substring(0, MAX_SERVICE_NAME_CHARS) : name;
    if (fix) {
      ctx.serviceFixed = true;
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>The user id goes through {@link UserIds} like {@link #setUserId}: never kept as given
   * (SEC-32 applies to every caller of this bootstrap API, ADR-0010 C-125).
   */
  @Override
  public void setHttp(
      TraceContext ctx, String method, String path, String remoteIp, String userId) {
    try {
      Transaction tx = open(ctx);
      if (tx != null) {
        CaptureConfig capture = capture();
        tx.request(
            method, HttpPaths.clean(path), RemoteIps.apply(remoteIp, capture.remoteIpMode()));
        if (userId != null) {
          userIds.apply(tx, capture, userId);
        }
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.http", "request data capture failed: {}", t.toString());
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>Recorded URL by {@code capture.query-string} ({@link HttpPaths#recorded}), client address by
   * {@code capture.trusted-proxies} ({@link RemoteIps#client}) and {@code capture.remote-ip}
   * ({@link RemoteIps#apply}).
   */
  @Override
  public void setHttpRequest(
      TraceContext ctx,
      String method,
      String requestUri,
      String queryString,
      String socketAddress,
      String forwardedFor) {
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return;
      }
      CaptureConfig capture = capture();
      String url =
          HttpPaths.recorded(
              requestUri, queryString, capture.queryStringMode(), capture.queryStringWhitelist());
      String client = RemoteIps.client(socketAddress, forwardedFor, trusted(capture));
      tx.request(method, url, RemoteIps.apply(client, capture.remoteIpMode()));
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.http", "request data capture failed: {}", t.toString());
    }
  }

  /** The compiled {@code capture.trusted-proxies} of {@code capture} (recompiled on a change). */
  private RemoteIps.Trusted trusted(CaptureConfig capture) {
    String[] cidrs = capture.trustedProxies();
    RemoteIps.Trusted current = trustedProxies;
    if (!current.compiledFrom(cidrs)) {
      current = RemoteIps.Trusted.of(cidrs);
      trustedProxies = current;
    }
    return current;
  }

  /** {@inheritDoc} ({@link UserIds}) */
  @Override
  public void setUserId(TraceContext ctx, String rawUserId) {
    try {
      Transaction tx = open(ctx);
      if (tx != null) {
        userIds.apply(tx, capture(), rawUserId);
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.user-id", "user id capture failed: {}", t.getClass());
    }
  }

  /** {@inheritDoc} ({@link HeaderCapture#headers}) */
  @Override
  public void setHeaders(TraceContext ctx, String[] namesAndValues) {
    try {
      Transaction tx = open(ctx);
      if (tx != null) {
        tx.headers(HeaderCapture.headers(namesAndValues));
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.headers", "header capture failed: {}", t.getClass());
    }
  }

  /** {@inheritDoc} ({@link HeaderCapture#requestId}) */
  @Override
  public void setRequestId(TraceContext ctx, String value) {
    Transaction tx = open(ctx);
    if (tx != null) {
      tx.requestId(HeaderCapture.requestId(value));
    }
  }

  /** Counts in {@code argos_agent_transactions_unanchored_total} (10 §7.1). */
  @Override
  public void countUnanchored() {
    counters.incTransactionUnanchored();
  }

  @Override
  public void setStatus(TraceContext ctx, int status) {
    if (ctx != null) {
      ctx.status = status;
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>Into the {@link StatsAggregator} under the kind of the transaction bound to this thread;
   * nothing outside a transaction (D-12). {@code rows} above 0 also count as fetched rows.
   */
  @Override
  public void recordSqlStat(long sqlId, long dbId, long elapsedNanos, boolean error, long rows) {
    TraceContext ctx = current();
    if (ctx == null || ctx.isEnded()) {
      return;
    }
    stats().recordSql(ctx.kind, sqlId, dbId, elapsedNanos, error);
    if (rows > 0) {
      stats().recordSqlFetch(ctx.kind, sqlId, dbId, 0L, rows);
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>Into the {@link StatsAggregator} under the kind of {@code ctx} (C-185 (2)); nothing without
   * a context.
   */
  @Override
  public void recordSqlFetch(TraceContext ctx, long sqlId, long dbId, long fetchNanos, long rows) {
    if (ctx == null) {
      return;
    }
    stats().recordSqlFetch(ctx.kind, sqlId, dbId, fetchNanos, rows);
  }

  /**
   * {@inheritDoc}
   *
   * <p>Into the {@link StatsAggregator} under the kind of the transaction bound to this thread;
   * nothing outside a transaction. {@link #httpEnd} records with the kind of its own context.
   */
  @Override
  public void recordExtStat(long hostId, long elapsedNanos, int failureKind) {
    TraceContext ctx = current();
    if (ctx == null) {
      return;
    }
    stats().recordExt(ctx.kind, hostId, elapsedNanos, failureKind);
  }

  /** {@inheritDoc} ({@link Transaction#activeState()}) */
  @Override
  public void connectionWait(TraceContext ctx, boolean waiting) {
    connectionWait(ctx, waiting, waiting ? System.nanoTime() : 0L);
  }

  /** {@inheritDoc} ({@link Transaction#activeState()}, the wait's start for 10 §20.2) */
  @Override
  public void connectionWait(TraceContext ctx, boolean waiting, long startNanos) {
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return;
      }
      if (waiting) {
        tx.active(Transaction.ACTIVE_IN_DBC_WAIT, 0L, startNanos, 0L, null, null, null);
      } else {
        tx.leave(Transaction.ACTIVE_IN_DBC_WAIT);
      }
    } catch (Throwable t) {
      // The active state is informative only; the application call is unaffected.
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>{@link DictKind#SQL} texts are raw statements from the JDBC helper: they are normalized
   * (literals become {@code ?}, 10 §9.4, SEC-35) before they are hashed and kept.
   */
  @Override
  public long dict(int kind, String text) {
    try {
      if (kind == DictKind.SQL) {
        return sqlIds.id(text);
      }
      return dictionary.id(kind, text);
    } catch (Throwable t) {
      return 0;
    }
  }

  /** {@inheritDoc} ({@link DbIdentity}: {@code JdbcUrlParser}, the raw URL is never kept) */
  @Override
  public long dbId(String jdbcUrl) {
    try {
      return dbIdentity().id(jdbcUrl);
    } catch (Throwable t) {
      return 0;
    }
  }

  /** {@inheritDoc} ({@link SqlIds} in the dialect {@link DbIdentity} remembers for the target) */
  @Override
  public long sqlId(String rawSql, long dbId) {
    try {
      return sqlIds.id(rawSql, dbId == 0 ? 0 : dbIdentity().dialectOf(dbId));
    } catch (Throwable t) {
      return 0;
    }
  }

  /** {@inheritDoc} ({@link BindParameterCapturer}, the installed {@link Masker}) */
  @Override
  public void sqlParam(SqlState state, int index, Object value, String setter) {
    try {
      BindParameterCapturer.capture(
          state,
          index,
          value,
          setter,
          capture(),
          Masker.current(),
          sqlIds.normalizer(),
          state == null || state.dbId == 0 ? 0 : dbIdentity().dialectOf(state.dbId));
    } catch (Throwable t) {
      // A value that cannot be rendered is not kept; the application call is unaffected.
    }
  }

  // --- outgoing calls (10 §6.5, §8; WO-14) ---------------------------------------------------

  /**
   * {@inheritDoc}
   *
   * <p>The {@code traceparent} parent id is the transaction's own span id, so that a callee's
   * {@code parent_span_id} names the calling transaction ({@code span_id}): a transaction is one
   * span, and its HTTP steps have no span of their own in the protocol (11 {@code ProfileStep}).
   * Header values are never logged (SEC-26).
   */
  @Override
  public String[] outgoingHeaders(
      TraceContext ctx, String host, String existingTraceparent, String existingTracestate) {
    if (ctx == null || ctx.isEnded()) {
      return null;
    }
    try {
      String normalized = Propagation.normalizeHost(host);
      PropagationSettings settings = propagation;
      if (normalized == null || settings.excludeHosts().matches(normalized)) {
        return null;
      }
      String traceparent =
          existingTraceparent != null && settings.preserveIncoming()
              ? null
              : Propagation.formatTraceparent(ctx.traceIdHi, ctx.traceIdLo, ctx.spanId);
      long appId = sessionAppId;
      String entry =
          appId != 0 && settings.argosStateHosts().matches(normalized)
              ? TraceStateCodec.argosEntry(appId, sessionInstanceId, serviceIdNow(ctx))
              : null;
      String tracestate;
      if (existingTracestate != null) {
        // The application's own value: changed only to put the argos entry in front.
        tracestate =
            entry == null
                ? null
                : TraceStateCodec.outgoing(TraceStateCodec.sanitize(existingTracestate), entry);
      } else {
        // The incoming value, without an argos entry for a host outside argos-state.hosts.
        tracestate = TraceStateCodec.outgoing(ctx.incomingTracestate, entry);
      }
      return new String[] {traceparent, tracestate};
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.propagation", "propagation headers failed: {}", t.getClass());
      return null;
    }
  }

  /** The service id the transaction has now (its name may still change until it ends). */
  private static long serviceIdNow(TraceContext ctx) {
    String name = ServiceNameResolver.resolve(ctx.kind, ctx.serviceName, ctx.serviceFixed);
    return name == null ? 0L : Dictionary.hash64(name);
  }

  /** {@inheritDoc} ({@link Propagation#hostText}, ADR-0010 C-142) */
  @Override
  public long hostId(String scheme, String host, int port) {
    try {
      String text = Propagation.hostText(scheme, host, port);
      return text == null ? 0L : dictionary.id(DictKind.HOST, text);
    } catch (Throwable t) {
      return 0L;
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>The step is a leaf: it is not pushed on the open-step stack, so that a call that completes
   * on another thread (OkHttp {@code enqueue}, {@code HttpClient.sendAsync}, WebClient) never
   * becomes the parent of the steps the request thread records meanwhile.
   */
  @Override
  public int httpStart(
      TraceContext ctx,
      long hostId,
      String method,
      String hostPort,
      String rawPath,
      String preservedTraceparent,
      long startNanos) {
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return -1;
      }
      StepBuffer steps = tx.steps();
      if (steps == null) {
        return -1;
      }
      ThreadSlots.Binding scope = binding(ctx);
      int parent = scope == null ? StepBuffer.NO_PARENT : scope.parent(steps);
      int seq =
          steps.start(StepType.HTTP, hostId, hostId, startNanos, parent, Thread.currentThread());
      if (seq >= 0 && seq < StepBuffer.SUMMARY_SEQ_BASE) {
        steps.detail(seq, Propagation.detail(method, hostPort, rawPath, preservedTraceparent));
      }
      // 10 §20.2: the raw path by reference; the snapshot thread drops its query and renders it.
      tx.active(
          Transaction.ACTIVE_IN_HTTP,
          hostId,
          startNanos,
          hostId,
          null,
          rawPath,
          method == null || method.isEmpty() ? "GET" : method);
      return seq;
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.http-step", "HTTP step start failed: {}", t.getClass());
      return -1;
    }
  }

  /** {@inheritDoc} ({@link HttpFailures#classify}) */
  @Override
  public void httpEnd(
      TraceContext ctx,
      int seq,
      long hostId,
      int status,
      Throwable error,
      long startNanos,
      long endNanos) {
    int failure = FailureKind.OTHER;
    long elapsed = Math.max(0L, endNanos - startNanos);
    try {
      failure = HttpFailures.classify(status, error);
      Transaction tx = open(ctx);
      if (tx != null) {
        ctx.addExternalCall(elapsed);
        StepBuffer steps = tx.steps();
        if (steps != null && seq >= 0) {
          steps.end(seq, Math.max(0, status), failure != FailureKind.NONE, 0L, endNanos, failure);
        }
        tx.leave(Transaction.ACTIVE_IN_HTTP);
      }
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.http-step", "HTTP step end failed: {}", t.getClass());
    }
    if (hostId != 0 && ctx != null) {
      // D-12: every call of a transaction, also one that completes after the transaction ended.
      stats().recordExt(ctx.kind, hostId, elapsed, failure);
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>A leaf step like {@link #httpStart}; only {@link StepType#HTTP} and {@link StepType#MESSAGE}
   * are accepted (ADR-0010 C-279 A).
   */
  @Override
  public int callStart(
      TraceContext ctx, int stepType, long hostId, String operation, long startNanos) {
    if (stepType != StepType.HTTP && stepType != StepType.MESSAGE) {
      return -1;
    }
    try {
      Transaction tx = open(ctx);
      if (tx == null) {
        return -1;
      }
      StepBuffer steps = tx.steps();
      if (steps == null) {
        return -1;
      }
      ThreadSlots.Binding scope = binding(ctx);
      int parent = scope == null ? StepBuffer.NO_PARENT : scope.parent(steps);
      int seq = steps.start(stepType, hostId, hostId, startNanos, parent, Thread.currentThread());
      if (seq >= 0 && seq < StepBuffer.SUMMARY_SEQ_BASE && operation != null) {
        steps.detail(seq, operation);
      }
      tx.active(Transaction.ACTIVE_IN_HTTP, hostId, startNanos, hostId, null, operation, null);
      return seq;
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.call-step", "outgoing call step start failed: {}", t.getClass());
      return -1;
    }
  }

  /** {@inheritDoc} ({@code redis.capture-key}, set at start by {@link TraceRuntime}) */
  @Override
  public boolean redisCaptureKey() {
    return redisCaptureKey;
  }

  /** {@code redis.capture-key} (ADR-0010 C-279 A (1)); read at agent start. */
  public void setRedisCaptureKey(boolean value) {
    this.redisCaptureKey = value;
  }

  /** {@inheritDoc} ({@link MicrometerRegistry#register}) */
  @Override
  public void registerMeterRegistry(Object registry) {
    try {
      meterRegistries().register(registry);
    } catch (Throwable t) {
      // The registry never throws; a failure here (an error while loading it) stays contained.
    }
  }

  /**
   * The Micrometer registries of the application (ADR-0010 C-279 A (4)), created on first use; the
   * metric collector reads them.
   */
  public MicrometerRegistry meterRegistries() {
    MicrometerRegistry current = meterRegistries.get();
    if (current != null) {
      return current;
    }
    MicrometerRegistry created = new MicrometerRegistry();
    return meterRegistries.compareAndSet(null, created) ? created : meterRegistries.get();
  }

  @Override
  public String traceparent(TraceContext ctx, long childSpanId) {
    if (ctx == null) {
      return null;
    }
    return TraceIds.traceparent(ctx.traceIdHi, ctx.traceIdLo, childSpanId);
  }

  /** {@inheritDoc} ({@link TraceStateCodec#outgoing} without an argos entry) */
  @Override
  public String tracestate(TraceContext ctx, String incoming) {
    try {
      String base;
      if (incoming != null) {
        base = TraceStateCodec.sanitize(incoming);
      } else {
        base = ctx == null ? null : ctx.incomingTracestate;
      }
      return TraceStateCodec.outgoing(base, null);
    } catch (Throwable t) {
      return null;
    }
  }

  @Override
  public boolean shouldPropagate(String host) {
    String normalized = Propagation.normalizeHost(host);
    return normalized != null && !propagation.excludeHosts().matches(normalized);
  }

  /** Installs the {@code propagation.*} settings (10 §8, §15); null keeps the current ones. */
  public void setPropagation(PropagationSettings value) {
    if (value != null) {
      propagation = value;
    }
  }

  public PropagationSettings propagation() {
    return propagation;
  }

  /**
   * The ids of an accepted {@code ServerHello} (u32 each): the {@code argos} {@code tracestate}
   * entry of outgoing calls names this app and instance (10 §8). Called on {@code argos-io}.
   */
  public void setSessionIds(long appId, long instanceId) {
    sessionAppId = appId & 0xFFFF_FFFFL;
    sessionInstanceId = instanceId & 0xFFFF_FFFFL;
  }

  @Override
  public long newSpanId() {
    return TraceIds.newSpanId();
  }

  /**
   * {@inheritDoc}
   *
   * <p>With a {@link ModuleErrors} handler (the agent: {@code SelfProtection}) the handler does all
   * of it; otherwise (module tests) the error is counted here and the module is disabled at {@code
   * instrumentation.error-threshold} through {@link AgentControl}.
   */
  @Override
  public void moduleError(int moduleId, Throwable error) {
    ModuleErrors handler = moduleErrors;
    if (handler != null) {
      try {
        handler.moduleError(moduleId, error);
      } catch (Throwable ignored) {
        // Called from the advice exception handler: never throw.
      }
      return;
    }
    try {
      counters.incModuleError(moduleId);
      int errors = control == null ? 1 : control.incrementModuleErrors(moduleId);
      if (errors == 1) {
        AgentLogger.warn(
            "advice error in module {}: {} (counted; the module is disabled after {} errors)",
            moduleId,
            String.valueOf(error),
            errorThreshold);
      }
      if (errors >= errorThreshold
          && control != null
          && ModuleHealth.state(moduleId) != ModuleHealth.DISABLED_BY_ERRORS) {
        control.setModuleState(moduleId, ModuleHealth.DISABLED_BY_ERRORS);
        AgentLogger.warnOnce(
            "module-disabled-" + moduleId,
            "module {} disabled after {} advice errors (instrumentation.error-threshold)",
            moduleId,
            errors);
      }
    } catch (Throwable ignored) {
      // Called from the advice exception handler: never throw.
    }
  }

  @Override
  public String ignoreReason(String method, String path, String userAgent) {
    try {
      return ignoreRules.reason(method, path, userAgent);
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.ignore", "request exclusion rules failed: {}", t.toString());
      return null;
    }
  }

  /** Counts in {@code argos_agent_ignored_total{reason}} (unknown reasons as {@code _other_}). */
  @Override
  public void countIgnored(String reason) {
    counters.incIgnored(reason);
  }

  /**
   * Counts in {@code argos_agent_orphan_steps_total{type}} (D-20); an SQL execution also in {@code
   * argos_agent_sql_outside_tx_total} (DSN-10-07, ADR-0010 C-122).
   */
  @Override
  public void countOrphan(int stepType) {
    counters.incOrphanStep(stepType);
    if (stepType == StepType.SQL) {
      counters.incSqlOutsideTx();
    }
  }

  /** {@inheritDoc} ({@link PoolRegistry#register}) */
  @Override
  public void registerPool(Object pool, int poolKind) {
    try {
      pools().register(pool, poolKind);
    } catch (Throwable t) {
      // The registry never throws; a failure here (an error while loading it) stays contained.
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>{@link PoolRegistry#nameOf} kept in the {@link DictKind#POOL} dictionary: the DBC step's
   * {@code name_id} then refers to a text the transport pre-sends ({@code DictionaryEntry}).
   */
  @Override
  public long poolNameId(Object dataSourceOrPool) {
    if (dataSourceOrPool == null) {
      return 0;
    }
    try {
      PoolRegistry registry = pools.get();
      String name = registry == null ? null : registry.nameOf(dataSourceOrPool);
      return name == null ? 0 : dictionary.id(DictKind.POOL, name);
    } catch (Throwable t) {
      return 0;
    }
  }

  /** {@inheritDoc} ({@link PoolRegistry#noteAcquired}) */
  @Override
  public void poolAcquired(Object dataSourceOrPool) {
    if (dataSourceOrPool == null) {
      return;
    }
    PoolRegistry registry = pools.get();
    if (registry != null) {
      registry.noteAcquired(dataSourceOrPool);
    }
  }

  // --- JDBC resource tracking (JENNIFER P0, 10 §20.1, ADR-0011 C-309 to C-312) --------------

  /**
   * The configuration the JDBC resource tracker starts from ({@code TraceRuntime.create}) while no
   * running configuration exists; kept as a reference, nothing is built on the premain thread.
   */
  public void jdbcStartConfig(AgentConfig config) {
    jdbcStartConfig = config;
  }

  /** Installs new {@code jdbc.*} settings ({@code RuntimeApplier}, no retransformation). */
  public void jdbcSettings(JdbcLeakSettings settings) {
    if (settings != null) {
      jdbcLeaks().settings(settings);
    }
  }

  /**
   * The JDBC resource tracker, created by its first use (a borrow, the {@code argos-watch} sweep or
   * the metrics thread) from the configuration in force.
   */
  public JdbcLeakTracker jdbcLeaks() {
    JdbcLeakTracker current = jdbcLeaks.get();
    if (current != null) {
      return current;
    }
    RuntimeConfig running = RuntimeConfig.current();
    AgentConfig config = running != null ? running.config() : jdbcStartConfig;
    JdbcLeakSettings settings =
        config == null ? JdbcLeakSettings.DEFAULTS : JdbcLeakSettings.of(config);
    JdbcLeakTracker created =
        new JdbcLeakTracker(
            new JdbcRecorder(),
            settings,
            clock,
            new java.util.function.LongSupplier() {
              @Override
              public long getAsLong() {
                return io.argos.agent.core.metric.ProcessCpu.nanos();
              }
            },
            new JdbcEvents());
    return jdbcLeaks.compareAndSet(null, created) ? created : jdbcLeaks.get();
  }

  @Override
  public ConnTrack jdbcBorrow(
      TraceContext ctx,
      Object dataSource,
      Object connection,
      long poolId,
      long targetId,
      int dbcSeq,
      long borrowNanos) {
    try {
      TraceContext open = ctx != null && open(ctx) != null ? ctx : null;
      return jdbcLeaks()
          .borrow(open, dataSource, connection, poolId, targetId, dbcSeq, borrowNanos);
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.jdbc-borrow", "JDBC borrow tracking failed: {}", t.getClass());
      return null;
    }
  }

  @Override
  public void jdbcReturn(ConnTrack track) {
    try {
      jdbcLeaks().returned(track, current());
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.jdbc-return", "JDBC return tracking failed: {}", t.getClass());
    }
  }

  @Override
  public void jdbcExecuted(SqlState state, int seq) {
    try {
      if (state != null) {
        jdbcLeaks().executed(state, seq);
      }
    } catch (Throwable t) {
      // The borrow stays clean: no COMMIT_MISSING for it.
    }
  }

  @Override
  public void jdbcFetchExcess(TraceContext ctx, FetchState fetch, long nowNanos) {
    try {
      jdbcLeaks().fetchExcess(ctx, fetch, nowNanos);
    } catch (Throwable t) {
      // Not counted this time.
    }
  }

  @Override
  public void jdbcPoolLent(Object pooledConnection, Object proxy) {
    try {
      jdbcLeaks().lent(pooledConnection, proxy);
    } catch (Throwable t) {
      // The proxy's borrow is still tracked; its statements are not.
    }
  }

  @Override
  public void jdbcPoolReturned(Object pooledConnection) {
    try {
      jdbcLeaks().poolReturned(pooledConnection, current());
    } catch (Throwable t) {
      // The borrow is found by the sweep (collected) or stays until its slot is reused.
    }
  }

  /** {@link JdbcLeakTracker#atEnd} of {@code tx} when it borrowed connections. */
  private void jdbcAtEnd(TraceContext ctx, Transaction tx, long endNanos) {
    JdbcTxState state = tx.jdbc(false);
    if (state == null) {
      return;
    }
    try {
      jdbcLeaks().atEnd(ctx, state, endNanos);
    } catch (Throwable t) {
      AgentLogger.warnOnce("tracer.jdbc-end", "JDBC end judgment failed: {}", t.getClass());
    }
  }

  private boolean jdbcProfileAllowed() {
    try {
      return jdbcLeaks().allowProfile();
    } catch (Throwable t) {
      return false;
    }
  }

  /** The tracer side of the JDBC resource tracker: steps, ids and pool facts. */
  private final class JdbcRecorder implements JdbcLeakTracker.Recorder {
    @Override
    public JdbcTxState state(TraceContext ctx, boolean create) {
      Transaction tx = ctx == null ? null : transaction(ctx);
      return tx == null ? null : tx.jdbc(create);
    }

    @Override
    public void step(
        TraceContext ctx,
        int kind,
        int parentSeq,
        long nameId,
        long targetId,
        long startNanos,
        long endNanos,
        long rows,
        long[] frames) {
      Transaction tx = ctx == null ? null : transaction(ctx);
      StepBuffer steps = tx == null ? null : tx.steps();
      if (steps == null) {
        return;
      }
      int seq =
          steps.startRecorded(
              StepType.JDBC_ISSUE,
              nameId,
              targetId,
              Math.max(startNanos, ctx.startNanos),
              parentSeq,
              Thread.currentThread());
      if (seq < 0) {
        return;
      }
      if (frames != null) {
        steps.stack(seq, frames);
      }
      steps.end(seq, kind, false, rows, Math.max(endNanos, ctx.startNanos));
    }

    @Override
    public long sqlId(String rawSql, long dbId) {
      return TracerImpl.this.sqlId(rawSql, dbId);
    }

    @Override
    public long frameId(StackTraceElement frame) {
      return dictionary.id(DictKind.FRAME, frameText(frame, true));
    }

    @Override
    public String text(long id) {
      return dictionary.text(id);
    }

    @Override
    public int poolDefaultAutoCommit(Object dataSource, String poolName) {
      return pools().defaultAutoCommit(dataSource, poolName);
    }
  }

  /** {@code AgentEvent JDBC_LEAK_SUSPECTED} to the collector session (none without one). */
  private static final class JdbcEvents implements JdbcLeakTracker.Events {
    @Override
    public void leakSuspected(String detail) {
      try {
        AgentSession session = AgentSession.current();
        if (session != null) {
          session.event(io.argos.proto.v1.AgentEventType.JDBC_LEAK_SUSPECTED, "jdbc", detail);
        }
      } catch (LinkageError e) {
        // A build without the gRPC transport: the metrics still count the borrow.
      }
    }
  }

  /**
   * HTTP transactions in progress and the largest count of each metrics interval ({@code
   * argos_http_inflight_max}, ADR-0010 C-277 (5), C-279 (7)): counted at {@link #begin} of a {@link
   * Kind#HTTP} transaction and at its single end.
   */
  public PeakGauge httpInflight() {
    PeakGauge current = httpInflight.get();
    if (current != null) {
      return current;
    }
    PeakGauge created = new PeakGauge();
    return httpInflight.compareAndSet(null, created) ? created : httpInflight.get();
  }

  /** {@inheritDoc} ({@link TomcatRegistry#register}) */
  @Override
  public void registerConnector(Object endpoint) {
    try {
      connectors().register(endpoint);
    } catch (Throwable t) {
      // The registry never throws; a failure here (an error while loading it) stays contained.
    }
  }

  /**
   * The pool registry (10 §6.4), created on first use; the metric collector (WO-16) and the
   * development self-diagnostics read it.
   */
  public PoolRegistry pools() {
    PoolRegistry current = pools.get();
    if (current != null) {
      return current;
    }
    PoolRegistry created = new PoolRegistry();
    return pools.compareAndSet(null, created) ? created : pools.get();
  }

  /**
   * The Tomcat connector registry (10 §6.4), created on first use; publishes connector names and
   * the {@code host:port} instance name through the transport session ({@code AgentSession}).
   */
  public TomcatRegistry connectors() {
    TomcatRegistry current = connectors.get();
    if (current != null) {
      return current;
    }
    TomcatRegistry created = new TomcatRegistry(instanceNameFromConnector);
    return connectors.compareAndSet(null, created) ? created : connectors.get();
  }

  /**
   * The capture modes: {@link CaptureConfig#current()} (installed by the agent with {@code
   * AgentControl.setCapture}, replaced as a whole on a configuration change), unless a module test
   * set its own with {@link #setCapture}.
   */
  @Override
  public CaptureConfig capture() {
    CaptureConfig own = captureOverride;
    return own != null ? own : CaptureConfig.current();
  }

  // --- application log collection (ADR-0010 C-280) ------------------------------------------

  @Override
  public boolean logAdmit(int level, String loggerName) {
    try {
      return logs.admit(level, loggerName);
    } catch (RuntimeException e) {
      return false;
    }
  }

  @Override
  public String[] logMdcKeys() {
    return logs.mdcKeys();
  }

  @Override
  public void log(
      int level, String loggerName, String message, Throwable error, String[] mdcValues) {
    logs.offer(level, loggerName, message, error, current(), logs.mdcKeys(), mdcValues);
  }

  @Override
  public void consoleWrite(Object stream, byte[] buf, int off, int len) {
    try {
      ConsoleCapture c = console;
      if (c != null && c.captures(stream)) {
        c.write(stream, buf, off, len, current());
      }
    } catch (RuntimeException e) {
      // never into the application's write
    }
  }

  @Override
  public void consoleWrite(Object stream, int b) {
    try {
      ConsoleCapture c = console;
      if (c != null && c.captures(stream)) {
        c.write(stream, b, current());
      }
    } catch (RuntimeException e) {
      // never into the application's write
    }
  }

  @Override
  public void consoleAppender(boolean entering) {
    try {
      ConsoleCapture c = console;
      if (c != null) {
        c.appender(entering);
      }
    } catch (RuntimeException e) {
      // nothing to undo
    }
  }

  /** The console capture, null before {@link #enableConsole()} (tests). */
  public ConsoleCapture console() {
    return console;
  }

  /**
   * Creates the console capture of the {@code System.out} and {@code System.err} of the agent start
   * (before the console module is installed, at start or by a later retransformation). Idempotent.
   */
  public void enableConsole() {
    if (console == null) {
      console = ConsoleCapture.ofSystem(logs);
    }
  }

  /** {@link #enableConsole()} for the streams {@code out} and {@code err} (tests). */
  public void enableConsole(Object out, Object err) {
    console = new ConsoleCapture(logs, out, err, java.nio.charset.Charset.defaultCharset(), null);
  }

  /** The log collector ({@code argos-metrics} drains it, the configuration sets it). */
  public LogCollector logs() {
    return logs;
  }

  /**
   * Module tests: capture modes of this tracer only, without touching the JVM-wide snapshot of
   * {@link CaptureConfig#current()} that the agent installs ({@code AgentControl.setCapture}). The
   * agent itself never calls this. Null returns to {@link CaptureConfig#current()}.
   */
  public void setCapture(CaptureConfig value) {
    captureOverride = value;
  }

  /** Replaces the request exclusion rules (10 §7.2; dynamic configuration later swaps them). */
  public void setIgnoreRules(IgnoreRules value) {
    if (value != null) {
      ignoreRules = value;
    }
  }

  /** Sets the service name cap ({@code instrumentation.service-dictionary-max}, F-A29). */
  public void setServiceNames(ServiceNames value) {
    if (value != null) {
      serviceNames = value;
    }
  }

  /** Replaces the profile sampler (configuration change of {@code sampling.profile.*}). */
  public void setSampler(Sampler value) {
    if (value != null) {
      sampler = value;
    }
  }

  /** {@code sampling.profile.max-steps} for transactions that begin from now on. */
  public void setMaxSteps(int value) {
    if (value > 0) {
      maxSteps = Math.min(StepBuffer.MAX_SLOTS, value);
    }
  }

  /** Installs the CPU and allocation meter ({@link ThreadMeter#jvm()} after premain). */
  public void setThreadMeter(ThreadMeter value) {
    if (value != null) {
      threadMeter = value;
    }
  }

  public ServiceNames serviceNames() {
    return serviceNames;
  }

  public Sampler sampler() {
    return sampler;
  }

  public ThreadMeter threadMeter() {
    return threadMeter;
  }

  public int maxSteps() {
    return maxSteps;
  }

  public Dictionary dictionary() {
    return dictionary;
  }

  /** The SQL id cache behind {@code dict(DictKind.SQL, ..)} and {@link #sqlId}. */
  public SqlIds sqlIds() {
    return sqlIds;
  }

  /** The JDBC target ids behind {@link #dbId} and their SQL dialects (created on first use). */
  public DbIdentity dbIdentity() {
    DbIdentity current = dbIdentity.get();
    if (current != null) {
      return current;
    }
    DbIdentity created = new DbIdentity(dictionary);
    return dbIdentity.compareAndSet(null, created) ? created : dbIdentity.get();
  }

  public AgentCounters counters() {
    return counters;
  }

  /**
   * The full statistics aggregator (10 §9.3; flushed by {@code argos-metrics}), created on first
   * use.
   */
  public StatsAggregator stats() {
    StatsAggregator current = stats.get();
    if (current != null) {
      return current;
    }
    StatsAggregator created =
        new StatsAggregator(
            statsWindowSeconds, statsMaxKeys, StatsAggregator.MAX_EXT_KEYS, StatsAggregator.SYSTEM);
    return stats.compareAndSet(null, created) ? created : stats.get();
  }

  /** Connection waits per pool ({@code jdbc_pool_wait_*}, 13 §3.5), created on first use. */
  public PoolWaitCounters poolWaits() {
    PoolWaitCounters current = poolWaits.get();
    if (current != null) {
      return current;
    }
    PoolWaitCounters created = new PoolWaitCounters(dictionary);
    return poolWaits.compareAndSet(null, created) ? created : poolWaits.get();
  }

  /** Requests excluded for {@code reason} ({@code argos_agent_ignored_total{reason}}). */
  public long ignoredRequests(String reason) {
    return counters.ignored(reason);
  }

  /** Steps of {@code stepType} seen without a transaction ({@code orphan_steps_total{type}}). */
  public long orphanSteps(int stepType) {
    return counters.orphanSteps(stepType);
  }

  public TxIdGenerator txIds() {
    return txIds;
  }

  public ThreadNames threadNames() {
    return threadNames;
  }

  /** True when ended transactions keep their steps (module tests, the JSONL test exporter). */
  public boolean retainsSteps() {
    return retainSteps;
  }

  private static Transaction transaction(TraceContext ctx) {
    Object ref = ctx.coreRef;
    return ref instanceof Transaction ? (Transaction) ref : null;
  }

  /** The transaction of a context that has not ended yet, else null. */
  private static Transaction open(TraceContext ctx) {
    if (ctx == null || ctx.isEnded()) {
      return null;
    }
    return transaction(ctx);
  }

  /** The wall clock of a {@link TraceClock} as the {@link TxIdGenerator} clock. */
  private static final class WallClock implements TxIdGenerator.MillisClock {
    private final TraceClock clock;

    WallClock(TraceClock clock) {
      this.clock = clock;
    }

    @Override
    public long currentTimeMillis() {
      return clock.currentTimeMillis();
    }
  }

  /**
   * The default {@link Builder#virtualThreadUse}: tells the running transport session ({@link
   * AgentSession#virtualThreads}, which keeps it for the next hello and sends one {@code
   * InstanceUpdate}) once per session. Before a session exists nothing is told and a later virtual
   * thread transaction tries again. Application threads: two volatile reads, never blocks.
   */
  private static final class SessionVirtualThreadUse {
    private static volatile AgentSession told;

    private SessionVirtualThreadUse() {}

    static void report() {
      AgentSession session = AgentSession.current();
      if (session != null && session != told) {
        told = session;
        session.virtualThreads(true);
      }
    }
  }

  /** Parts of a {@link TracerImpl}; unset parts take the defaults of the module-test tracer. */
  public static final class Builder {
    private Dictionary dictionary;
    private Sink sink;
    private AgentControl control;
    private TxIdGenerator txIds;
    private AgentCounters counters;
    private ActiveRegistry activeRegistry;
    private Queues queues;
    private TraceClock clock;
    private Sampler sampler;
    private ThreadMeter threadMeter;
    private boolean retainSteps;
    private ModuleErrors moduleErrors;
    private UserIds.SaltSource userIdSalts;
    private int maxSteps = 1000;
    private int errorThreshold = 100;
    private PoolRegistry pools;
    private TomcatRegistry connectors;
    private boolean instanceNameFromConnector = true;
    private Runnable virtualThreadUse;
    private SqlNormalizer sqlNormalizer;
    private StatsAggregator stats;
    private PoolWaitCounters poolWaits;
    private int statsWindowSeconds = StatsAggregator.DEFAULT_WINDOW_SECONDS;
    private int statsMaxKeys = StatsAggregator.DEFAULT_MAX_SQL_KEYS;

    Builder() {}

    /**
     * The statistics aggregator to use (tests); default: one created on first use with {@link
     * #statsSettings}.
     */
    public Builder stats(StatsAggregator value) {
      this.stats = value;
      return this;
    }

    /** {@code stats.window-seconds} and {@code stats.max-keys} (default 10 and 5,000). */
    public Builder statsSettings(int windowSeconds, int maxSqlKeys) {
      this.statsWindowSeconds = windowSeconds;
      this.statsMaxKeys = maxSqlKeys;
      return this;
    }

    /** The pool wait counters; default: counters over this tracer's dictionary. */
    public Builder poolWaits(PoolWaitCounters value) {
      this.poolWaits = value;
      return this;
    }

    /**
     * The SQL normalizer of {@code sql.max-length}, {@code sql.backslash-escape} and {@code
     * sql.keep-hints} (10 §15); default {@link SqlNormalizer#defaults()}.
     */
    public Builder sqlNormalizer(SqlNormalizer value) {
      this.sqlNormalizer = value;
      return this;
    }

    /** The pool registry to use (tests); default: one created on first use. */
    public Builder pools(PoolRegistry value) {
      this.pools = value;
      return this;
    }

    /** The Tomcat registry to use (tests); default: one created on first use. */
    public Builder connectors(TomcatRegistry value) {
      this.connectors = value;
      return this;
    }

    /**
     * Whether the first Tomcat connector names the instance {@code host:port} (10 §15 {@code
     * app.instance} default); false when {@code app.instance} is configured. Default true.
     */
    public Builder instanceNameFromConnector(boolean value) {
      this.instanceNameFromConnector = value;
      return this;
    }

    /**
     * Called on every transaction begin on a virtual thread (tests); default: the transport
     * session's {@code virtual_threads} ({@code AgentSession#virtualThreads}), once per session.
     */
    public Builder virtualThreadUse(Runnable value) {
      this.virtualThreadUse = value;
      return this;
    }

    /**
     * The salt of {@code capture.user-id.mode: hashed}; default: the transport session's {@code
     * ServerHello.user_id_salt} ({@link UserIds#SESSION}).
     */
    public Builder userIdSalts(UserIds.SaltSource value) {
      this.userIdSalts = value;
      return this;
    }

    public Builder dictionary(Dictionary value) {
      this.dictionary = value;
      return this;
    }

    /** Every ended transaction also goes to {@code value} (implies {@link #retainSteps}). */
    public Builder sink(Sink value) {
      this.sink = value;
      return this;
    }

    public Builder control(AgentControl value) {
      this.control = value;
      return this;
    }

    public Builder txIds(TxIdGenerator value) {
      this.txIds = value;
      return this;
    }

    public Builder counters(AgentCounters value) {
      this.counters = value;
      return this;
    }

    public Builder activeRegistry(ActiveRegistry value) {
      this.activeRegistry = value;
      return this;
    }

    /** Ended transactions go to {@code value.transaction()}, profiles to {@code profile()}. */
    public Builder queues(Queues value) {
      this.queues = value;
      return this;
    }

    public Builder clock(TraceClock value) {
      this.clock = value;
      return this;
    }

    public Builder sampler(Sampler value) {
      this.sampler = value;
      return this;
    }

    public Builder threadMeter(ThreadMeter value) {
      this.threadMeter = value;
      return this;
    }

    /** The handler of advice errors (the agent's self-protection); null: built-in handling. */
    public Builder moduleErrors(ModuleErrors value) {
      this.moduleErrors = value;
      return this;
    }

    /**
     * Ended transactions keep their steps whether or not the profile was captured (the JSONL test
     * exporter writes every transaction's steps).
     */
    public Builder retainSteps(boolean value) {
      this.retainSteps = value;
      return this;
    }

    public Builder maxSteps(int value) {
      this.maxSteps = Math.max(1, Math.min(StepBuffer.MAX_SLOTS, value));
      return this;
    }

    public Builder errorThreshold(int value) {
      this.errorThreshold = Math.max(1, value);
      return this;
    }

    public TracerImpl build() {
      return new TracerImpl(this);
    }
  }
}
