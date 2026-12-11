/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import com.google.protobuf.ByteString;
import io.argos.agent.bootstrap.CaptureConfig;
import io.argos.agent.bootstrap.DictKind;
import io.argos.agent.bootstrap.FetchState;
import io.argos.agent.bootstrap.SqlState;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.trace.ActiveRegistry;
import io.argos.agent.core.trace.Dictionary;
import io.argos.agent.core.trace.HttpPaths;
import io.argos.agent.core.trace.RemoteIps;
import io.argos.agent.core.trace.StepBuffer;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.agent.core.trace.Transaction;
import io.argos.agent.core.transport.AgentQueue;
import io.argos.agent.core.transport.LatestSlot;
import io.argos.agent.core.transport.PreparedBatch;
import io.argos.agent.core.transport.QueueItem;
import io.argos.proto.ProtocolLimits;
import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.ActiveTransactionSnapshot;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The active transaction snapshot of 10 §11 ({@code ActiveSnapshotter}, 11 §4.4 {@code
 * ActiveTransactionSnapshot}, ADR-0010 C-225 (1)), taken on {@code argos-metrics} every {@code
 * ServerHello.active_snapshot_interval_s}, else {@code active.snapshot-interval-seconds} (5 s).
 *
 * <p>One snapshot walks {@link ActiveRegistry#forEach} once: {@code total_active} counts every
 * running transaction seen, and the {@value #MAX_ITEMS} that run longest (earliest {@code
 * startNanos}, D-01: elapsed time is a {@code nanoTime} difference) are kept in a fixed-size heap,
 * never in a list that grows with the registry. The items leave sorted by elapsed time descending;
 * {@code truncated} is set when transactions were left out. A snapshot is sent also when nothing
 * runs ({@code total_active = 0}, 11 §3).
 *
 * <p>Each item carries what the transaction holds now: {@code state} and {@code state_name_id} from
 * the tracer ({@link Transaction#activeState()}: SQL {@code sql_id}, HTTP {@code host_id}, DBC wait
 * {@code DB_TARGET}, method 0), {@code IN_ASYNC} when the request went asynchronous ({@code
 * startAsync}, 10 §7.1 ASYNC_PENDING) and no servlet dispatch runs it now while the tracer reports
 * no more specific state (C-225 (5)); the thread that began it ({@code thread_name_id} of {@code
 * ThreadNames}, {@code thread_id}, {@code virtual_thread}); {@code user_id} and {@code remote_ip}
 * with the capture modes already applied, exactly as the {@code TransactionRecord} will carry them.
 * The dictionary ids are pre-sent by the sender like those of every other batch (11 §7).
 *
 * <p>What the transaction does now in detail (JENNIFER P0 (5), C-319, 10 §20.2, DSN-10-24): for a
 * running SQL, outgoing call, connection wait or fetch ({@code IN_FETCH}: the result set of {@code
 * executeQuery} is being read) the item carries {@code step_elapsed_ms}, {@code step_target_id}
 * ({@code DB_TARGET} or {@code HOST}), {@code step_rows} (rows read so far while fetching) and,
 * once the step has run {@code active.detail-min-ms} (1,000 ms), {@code step_detail}: {@code
 * "METHOD /path"} of an outgoing HTTP call (query, fragment and path parameters dropped like the
 * XLog {@code url_path}) or the operation of another call, and the bind values of the SQL only when
 * {@code capture.sql-parameters} is not {@code masked} (values the core already rendered for that
 * mode, at most {@value #MAX_DETAIL_BINDS}), cut at {@value #MAX_DETAIL_BYTES} UTF-8 bytes. {@code
 * sql_count} is the transaction's SQL counter. The tracer publishes the detail with plain writes
 * before its volatile state write; this thread reads the state first, so a value can be one period
 * late but never torn. Every string is built here, never on an application thread.
 *
 * <p>The snapshot goes to the {@code active} queue ({@code LatestSlot}: the newest replaces an
 * unsent one; the sender gives it the 3 s deadline). Only {@code argos-metrics} calls {@link
 * #snapshot}; the heap arrays are reused and cleared after each snapshot so that no context stays
 * referenced.
 *
 * <p>The 1-second summary of the live console ({@link #summary}, ADR-0011 C-329 (5), 10 §11): the
 * same walk and the same fixed-size heap, but only the start times are kept, no context: {@code
 * summary_only}, {@code total_active} = every running transaction seen, {@code elapsed_ms} = the
 * elapsed milliseconds of the {@value #MAX_ITEMS} that run longest, descending ({@code truncated}
 * when transactions were left out), no items and no string built. It never replaces a full snapshot
 * the sender has not taken yet ({@link LatestSlot#offerUnless}); a full snapshot replaces an unsent
 * summary as before.
 */
public final class ActiveSnapshotter {
  /** Items per snapshot (11 §4.4, {@code Limits.max_active_items} default). */
  public static final int MAX_ITEMS = ProtocolLimits.MAX_ACTIVE_ITEMS;

  /** {@code step_detail} cap (11 {@code ActiveTransaction.step_detail} ≤ 512 B). */
  public static final int MAX_DETAIL_BYTES = 512;

  /** Bind values in an SQL {@code step_detail} (10 §20.2 "≤ 16개"). */
  public static final int MAX_DETAIL_BINDS = 16;

  /** Default of {@code active.detail-min-ms} (10 §20.4). */
  public static final int DEFAULT_DETAIL_MIN_MS = 1000;

  private static final int METHOD_MAX_CHARS = 16;

  /** An unsent full snapshot, which a summary must not replace (C-329 (5)). */
  private static final Predicate<QueueItem> UNSENT_FULL =
      new Predicate<QueueItem>() {
        @Override
        public boolean test(QueueItem item) {
          return isFullSnapshot(item);
        }
      };

  private final ActiveRegistry registry;
  private final Dictionary dictionary;
  private final AgentQueue<QueueItem> queue;
  private final IntSupplier detailMinMs;
  private final Supplier<CaptureConfig> capture;

  // Max-heap on startNanos of the MAX_ITEMS earliest contexts (argos-metrics only).
  private final TraceContext[] heap = new TraceContext[MAX_ITEMS];
  private final long[] heapStart = new long[MAX_ITEMS];
  private int heapSize;
  private int seen;
  // True while a summary walks the registry: the heap keeps start times only, never a context.
  private boolean startsOnly;
  private final Consumer<TraceContext> visitor =
      new Consumer<TraceContext>() {
        @Override
        public void accept(TraceContext context) {
          visit(context);
        }
      };

  /**
   * @param registry the transactions in progress (null: none)
   * @param dictionary the dictionary of the service name ids
   * @param queue the {@code active} queue
   */
  public ActiveSnapshotter(
      ActiveRegistry registry, Dictionary dictionary, AgentQueue<QueueItem> queue) {
    this(registry, dictionary, queue, null, null);
  }

  /**
   * @param registry the transactions in progress (null: none)
   * @param dictionary the dictionary of the service name ids
   * @param queue the {@code active} queue
   * @param detailMinMs {@code active.detail-min-ms} in force, read at each snapshot (null: {@value
   *     #DEFAULT_DETAIL_MIN_MS})
   * @param capture the capture modes in force (null: the defaults, bind values {@code masked})
   */
  public ActiveSnapshotter(
      ActiveRegistry registry,
      Dictionary dictionary,
      AgentQueue<QueueItem> queue,
      IntSupplier detailMinMs,
      Supplier<CaptureConfig> capture) {
    this.registry = registry;
    this.dictionary = dictionary;
    this.queue = queue;
    this.detailMinMs = detailMinMs;
    this.capture = capture;
  }

  /** The snapshotter of {@code runtime}'s registry, dictionary and {@code active} queue. */
  public static ActiveSnapshotter create(TraceRuntime runtime) {
    return create(runtime, null);
  }

  /**
   * The snapshotter of {@code runtime} reading {@code active.detail-min-ms} from {@code config}
   * (the configuration in force, remote changes included) and the capture modes from its tracer.
   */
  public static ActiveSnapshotter create(
      final TraceRuntime runtime, final Supplier<AgentConfig> config) {
    IntSupplier minMs =
        config == null
            ? null
            : new IntSupplier() {
              @Override
              public int getAsInt() {
                AgentConfig current = config.get();
                return current == null ? DEFAULT_DETAIL_MIN_MS : current.activeDetailMinMs();
              }
            };
    Supplier<CaptureConfig> modes =
        runtime.tracerImpl() == null
            ? null
            : new Supplier<CaptureConfig>() {
              @Override
              public CaptureConfig get() {
                return runtime.tracerImpl().capture();
              }
            };
    return new ActiveSnapshotter(
        runtime.activeRegistry(), runtime.dictionary(), runtime.queues().active(), minMs, modes);
  }

  /** Takes one snapshot at wall-clock {@code nowMs} and offers it to the {@code active} queue. */
  public void snapshot(long nowMs) {
    queue.offer(PreparedBatch.active(build(nowMs, System.nanoTime())));
  }

  /**
   * Takes one summary at wall-clock {@code nowMs} (C-329 (5)) and offers it to the {@code active}
   * queue unless that holds a full snapshot not sent yet. True when the summary was queued.
   */
  public boolean summary(long nowMs) {
    PreparedBatch batch = PreparedBatch.active(buildSummary(nowMs, System.nanoTime()));
    if (queue instanceof LatestSlot) {
      return ((LatestSlot) queue).offerUnless(UNSENT_FULL, batch);
    }
    return queue.offer(batch);
  }

  /** True for a queued full active snapshot (not a summary). */
  static boolean isFullSnapshot(QueueItem item) {
    if (!(item instanceof PreparedBatch)) {
      return false;
    }
    Object body = ((PreparedBatch) item).body();
    return body instanceof ActiveTransactionSnapshot
        && !((ActiveTransactionSnapshot) body).getSummaryOnly();
  }

  /**
   * The summary at wall-clock {@code nowMs} and monotonic {@code nowNanos}: {@code summary_only},
   * {@code total_active}, {@code elapsed_ms} descending (at most {@value #MAX_ITEMS}), {@code
   * truncated} when shorter ones were left out; no items.
   */
  ActiveTransactionSnapshot buildSummary(long nowMs, long nowNanos) {
    heapSize = 0;
    seen = 0;
    startsOnly = true;
    try {
      if (registry != null) {
        registry.forEach(visitor);
      }
      // Heap sort in place: the latest start goes to the end, leaving the starts ascending, which
      // is elapsed time descending.
      int count = heapSize;
      for (int last = count - 1; last > 0; last--) {
        swap(0, last);
        heapSize = last;
        siftDown(0);
      }
      ActiveTransactionSnapshot.Builder out =
          ActiveTransactionSnapshot.newBuilder().setSnapshotTsMs(nowMs).setSummaryOnly(true);
      for (int i = 0; i < count; i++) {
        long elapsedMs = Math.max(0L, nowNanos - heapStart[i]) / 1_000_000L;
        out.addElapsedMs((int) Math.min(elapsedMs, 0xFFFF_FFFFL));
      }
      return out.setTotalActive(seen).setTruncated(seen > count).build();
    } finally {
      startsOnly = false;
      heapSize = 0;
    }
  }

  /**
   * The snapshot at wall-clock {@code nowMs} and monotonic {@code nowNanos} ({@code
   * System.nanoTime()}, the clock of {@link TraceContext#startNanos}).
   */
  ActiveTransactionSnapshot build(long nowMs, long nowNanos) {
    heapSize = 0;
    seen = 0;
    long minDetailNanos = detailMinNanos();
    int paramMode = paramMode();
    try {
      if (registry != null) {
        registry.forEach(visitor);
      }
      ActiveTransactionSnapshot.Builder out =
          ActiveTransactionSnapshot.newBuilder().setSnapshotTsMs(nowMs);
      // Heap sort in place: the latest start goes to the end, leaving the array ascending.
      int count = heapSize;
      for (int last = count - 1; last > 0; last--) {
        swap(0, last);
        heapSize = last;
        siftDown(0);
      }
      int items = 0;
      for (int i = 0; i < count; i++) {
        ActiveTransaction item = item(heap[i], nowNanos, minDetailNanos, paramMode);
        if (item != null) {
          out.addItems(item);
          items++;
        }
      }
      // Transactions that ended between the walk and here are still counted once (one snapshot).
      return out.setTotalActive(seen).setTruncated(seen > items).build();
    } finally {
      for (int i = 0; i < heap.length; i++) {
        heap[i] = null;
      }
      heapSize = 0;
    }
  }

  private void visit(TraceContext context) {
    if (context == null || context.isEnded() || !(context.coreRef instanceof Transaction)) {
      return;
    }
    seen++;
    long start = context.startNanos;
    TraceContext kept = startsOnly ? null : context;
    if (heapSize < MAX_ITEMS) {
      heap[heapSize] = kept;
      heapStart[heapSize] = start;
      siftUp(heapSize);
      heapSize++;
    } else if (start - heapStart[0] < 0) {
      // Started before the latest kept one: replaces it (nanoTime order by difference, D-01).
      heap[0] = kept;
      heapStart[0] = start;
      siftDown(0);
    }
  }

  private void siftUp(int index) {
    int i = index;
    while (i > 0) {
      int parent = (i - 1) >>> 1;
      if (heapStart[i] - heapStart[parent] <= 0) {
        return;
      }
      swap(i, parent);
      i = parent;
    }
  }

  private void siftDown(int index) {
    int i = index;
    while (true) {
      int left = 2 * i + 1;
      if (left >= heapSize) {
        return;
      }
      int right = left + 1;
      int larger = right < heapSize && heapStart[right] - heapStart[left] > 0 ? right : left;
      if (heapStart[larger] - heapStart[i] <= 0) {
        return;
      }
      swap(i, larger);
      i = larger;
    }
  }

  private void swap(int a, int b) {
    TraceContext context = heap[a];
    heap[a] = heap[b];
    heap[b] = context;
    long start = heapStart[a];
    heapStart[a] = heapStart[b];
    heapStart[b] = start;
  }

  private long detailMinNanos() {
    int ms = DEFAULT_DETAIL_MIN_MS;
    if (detailMinMs != null) {
      try {
        ms = detailMinMs.getAsInt();
      } catch (RuntimeException e) {
        ms = DEFAULT_DETAIL_MIN_MS;
      }
    }
    return Math.max(0, ms) * 1_000_000L;
  }

  private int paramMode() {
    CaptureConfig modes = null;
    if (capture != null) {
      try {
        modes = capture.get();
      } catch (RuntimeException e) {
        modes = null;
      }
    }
    return modes == null ? CaptureConfig.SQL_PARAMS_MASKED : modes.sqlParamMode();
  }

  /** The item of {@code ctx}; null when its transaction ended meanwhile. */
  private ActiveTransaction item(
      TraceContext ctx, long nowNanos, long minDetailNanos, int paramMode) {
    Object core = ctx.coreRef;
    if (!(core instanceof Transaction)) {
      return null;
    }
    Transaction tx = (Transaction) core;
    // The state first: the detail fields were written before it (10 §20.2, DSN-10-24).
    int state = tx.activeState();
    long stateName = tx.activeNameId();
    if (state == Transaction.ACTIVE_IN_METHOD) {
      stateName = 0L;
      if (ctx.asyncStarted && ctx.dispatchDepth <= 0) {
        state = Transaction.ACTIVE_IN_ASYNC;
      }
    } else if (state < Transaction.ACTIVE_IN_METHOD || state > Transaction.ACTIVE_IN_FETCH) {
      state = Transaction.ACTIVE_IN_METHOD;
      stateName = 0L;
    }
    long elapsedMs = Math.max(0L, nowNanos - ctx.startNanos) / 1_000_000L;
    ActiveTransaction.Builder item =
        ActiveTransaction.newBuilder()
            .setTxId(ctx.txId)
            .setServiceId(
                dictionary == null ? 0L : dictionary.id(DictKind.SERVICE, ctx.serviceName))
            .setKindValue(ctx.kind)
            .setStartTsMs(ctx.startEpochMs)
            .setElapsedMs((int) Math.min(elapsedMs, 0xFFFF_FFFFL))
            .setStateValue(state)
            .setStateNameId(stateName)
            .setThreadNameId(tx.threadNameId())
            .setVirtualThread(ctx.virtualThread);
    Thread thread = ctx.thread.get();
    if (thread != null) {
      item.setThreadId(threadId(thread));
    }
    String user = tx.userId();
    if (user != null) {
      item.setUserId(cutUtf8(user, ProtocolLimits.MAX_USER_ID_BYTES));
    }
    byte[] ip = RemoteIps.bytes(tx.remoteIp());
    if (ip != null) {
      item.setRemoteIp(ByteString.copyFrom(ip));
    }
    int sqlCount = ctx.sqlCount;
    if (sqlCount > 0) {
      item.setSqlCount(sqlCount);
    }
    if (state != Transaction.ACTIVE_IN_METHOD && state != Transaction.ACTIVE_IN_ASYNC) {
      detail(item, tx, state, nowNanos, minDetailNanos, paramMode);
    }
    return item.build();
  }

  /** Fields 13 to 16 of a transaction in a step (C-319): read after the state, never torn. */
  private static void detail(
      ActiveTransaction.Builder item,
      Transaction tx,
      int state,
      long nowNanos,
      long minDetailNanos,
      int paramMode) {
    long start = tx.stepStartNanos();
    long elapsedNanos = start == 0L ? -1L : Math.max(0L, nowNanos - start);
    if (elapsedNanos >= 0) {
      item.setStepElapsedMs((int) Math.min(elapsedNanos / 1_000_000L, 0xFFFF_FFFFL));
    }
    long target = tx.stepTargetId();
    if (target != 0L) {
      item.setStepTargetId(target);
    }
    FetchState fetch = state == Transaction.ACTIVE_IN_FETCH ? tx.stepFetch() : null;
    if (fetch != null) {
      long rows = fetch.rows;
      item.setStepRows((int) Math.min(Math.max(0L, rows), 0xFFFF_FFFFL));
    }
    if (elapsedNanos < minDetailNanos) {
      return;
    }
    String text = null;
    if (state == Transaction.ACTIVE_IN_HTTP) {
      String path = tx.stepPath();
      if (path != null) {
        String method = tx.stepMethod();
        text = method == null ? clean(path) : httpDetail(method, path);
      }
    } else if (paramMode != CaptureConfig.SQL_PARAMS_MASKED) {
      if (state == Transaction.ACTIVE_IN_SQL) {
        SqlState sql = tx.stepSql();
        if (sql != null) {
          text = binds(sql);
        }
      } else if (state == Transaction.ACTIVE_IN_FETCH && fetch != null) {
        text = fetchBinds(tx.steps(), fetch.seq);
      }
    }
    if (text != null && !text.isEmpty()) {
      item.setStepDetail(cutUtf8(text, MAX_DETAIL_BYTES));
    }
  }

  /**
   * {@code "METHOD /path"} of an outgoing HTTP call (10 §20.2): the query, the fragment and the
   * {@code ;} path parameters are dropped as for the XLog {@code url_path} (16 §6.4, {@link
   * HttpPaths#clean}); control characters become {@code ?}.
   */
  static String httpDetail(String method, String rawPath) {
    String path = rawPath == null ? "" : rawPath;
    int end = path.length();
    int q = path.indexOf('?');
    if (q >= 0) {
      end = q;
    }
    int f = path.indexOf('#');
    if (f >= 0 && f < end) {
      end = f;
    }
    path = HttpPaths.clean(path.substring(0, end));
    String m = method.length() > METHOD_MAX_CHARS ? method.substring(0, METHOD_MAX_CHARS) : method;
    StringBuilder out = new StringBuilder(m.length() + 1 + Math.min(path.length(), 600));
    out.append(m).append(' ');
    if (path.isEmpty() || path.charAt(0) != '/') {
      out.append('/');
    }
    out.append(path, 0, Math.min(path.length(), MAX_DETAIL_BYTES));
    return clean(out.toString());
  }

  /**
   * The bind values the core rendered into {@code state} for the mode in force ({@code
   * <index>=<value>} in index order, at most {@value #MAX_DETAIL_BINDS}); null when none is kept.
   * The application thread may change them meanwhile: a value can be missing or of the previous
   * execution, never outside the bounds of {@link SqlState}.
   */
  static String binds(SqlState state) {
    int count = Math.min(state.paramCount(), SqlState.MAX_PARAMS);
    StringBuilder out = null;
    int kept = 0;
    for (int index = 1; index <= count && kept < MAX_DETAIL_BINDS; index++) {
      String value = state.param(index);
      if (value == null) {
        continue;
      }
      if (out == null) {
        out = new StringBuilder(64);
      } else {
        out.append(", ");
      }
      out.append(index).append('=').append(value);
      kept++;
      if (out.length() > MAX_DETAIL_BYTES) {
        break;
      }
    }
    return out == null ? null : clean(out.toString());
  }

  /**
   * The bind values of the SQL step {@code seq} whose result set is being read: the detail the JDBC
   * helper wrote at the end of the execution (the same rendered values, {@code ", "} between them),
   * cut after {@value #MAX_DETAIL_BINDS} values; null when there is none.
   */
  static String fetchBinds(StepBuffer steps, int seq) {
    if (steps == null || seq < 0 || seq >= StepBuffer.SUMMARY_SEQ_BASE || seq >= steps.size()) {
      return null;
    }
    String detail = steps.detail(seq);
    if (detail == null || detail.isEmpty()) {
      return null;
    }
    int values = 1;
    int from = 0;
    while (from <= MAX_DETAIL_BYTES) {
      int sep = detail.indexOf(", ", from);
      if (sep < 0) {
        break;
      }
      if (values == MAX_DETAIL_BINDS) {
        return clean(detail.substring(0, sep));
      }
      values++;
      from = sep + 2;
    }
    // Past MAX_DETAIL_BYTES characters the byte cut of the caller ends the text anyway.
    return clean(detail);
  }

  /** {@code text} with control characters replaced by {@code ?}. */
  static String clean(String text) {
    StringBuilder out = null;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x20 || c == 0x7f) {
        if (out == null) {
          out = new StringBuilder(text);
        }
        out.setCharAt(i, '?');
      }
    }
    return out == null ? text : out.toString();
  }

  @SuppressWarnings("deprecation") // Thread.threadId() is JDK 19+; the agent targets Java 8
  private static long threadId(Thread thread) {
    return thread.getId();
  }

  /** {@code value} cut to whole characters within {@code maxBytes} UTF-8 bytes. */
  static String cutUtf8(String value, int maxBytes) {
    if (value.length() * 3 <= maxBytes) {
      return value;
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= maxBytes) {
      return value;
    }
    int bytesSoFar = 0;
    int i = 0;
    while (i < value.length()) {
      int cp = value.codePointAt(i);
      int size = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
      if (bytesSoFar + size > maxBytes) {
        break;
      }
      bytesSoFar += size;
      i += Character.charCount(cp);
    }
    return value.substring(0, i);
  }
}
