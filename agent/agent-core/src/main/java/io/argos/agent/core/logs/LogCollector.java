/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.logs;

import com.google.protobuf.ByteString;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.masking.LogMasker;
import io.argos.agent.core.transport.AgentQueue;
import io.argos.agent.core.transport.PreparedBatch;
import io.argos.agent.core.transport.QueueItem;
import io.argos.agent.core.transport.Queues;
import io.argos.agent.core.transport.Utf8;
import io.argos.proto.ProtocolLimits;
import io.argos.proto.v1.KeyValue;
import io.argos.proto.v1.LogBatch;
import io.argos.proto.v1.LogRecord;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jctools.queues.atomic.MpscAtomicArrayQueue;

/**
 * Application log collection of one agent (ADR-0010 C-280, 10 §6.9.1, §10.1).
 *
 * <p><b>Logging thread</b> ({@link #admit}, {@link #offer}; never blocks, never throws, no lock):
 * the gate of {@link LogSettings} (enabled, level, excluded logger prefixes), then one token of the
 * per-instance rate ({@code logs.max-per-second}, burst {@value LogSettings#BURST}; a generic cell
 * rate algorithm on one {@code AtomicLong}, at most {@value #RATE_ATTEMPTS} compare-and-set
 * attempts, so contention refuses a line instead of spinning); then the line (references only,
 * {@link LogEvent}) goes into a bounded ring of {@value #RING_CAPACITY} lines (a JCTools {@code
 * MpscAtomicArrayQueue}, no {@code Unsafe}). A line refused by the rate or by a full ring is
 * counted in {@code argos_agent_dropped_total{queue="log"}} (D-13).
 *
 * <p><b>Agent thread</b> ({@link #drainTo}, {@code argos-metrics} once a second and at shutdown):
 * every line in the ring is masked ({@link LogMasker}: message, stack, MDC values), cut to the
 * protocol caps ({@code message} 8 KiB, {@code stack} 64 frames and 3 causes in 16 KiB, {@code
 * truncated} set when either was cut) and encoded into {@code LogBatch}es of at most {@value
 * ProtocolLimits#MAX_LOG_RECORDS_PER_BATCH} records and about 1 MiB, which go to the {@code log}
 * queue as {@link PreparedBatch}es (a full queue drops a batch and counts its lines).
 */
public final class LogCollector {
  /** Lines between the logging threads and one drain: two seconds at the burst. */
  public static final int RING_CAPACITY = 2_048;

  /** Compare-and-set attempts of one rate token before the line is refused. */
  static final int RATE_ATTEMPTS = 16;

  /** Characters masked before the message is cut, so a value across the cut is still masked. */
  static final int MASK_SLACK_CHARS = 600;

  /** Console lines of one thread within this time are one record (ADR-0010 C-280 (11) 4). */
  static final long JOIN_MS = 100;

  /** Console records being joined at most (one per writing thread). */
  static final int MAX_OPEN_CONSOLE_RECORDS = 256;

  /**
   * Serialized bytes of one batch's records at most (the 1 MiB target of 11 §2, less a reserve).
   */
  static final int BATCH_TARGET_BYTES = ProtocolLimits.TARGET_BATCH_BYTES - 16 * 1024;

  private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);

  /** Monotonic clock (tests inject one). */
  public interface Clock {
    long nanoTime();

    long currentTimeMillis();
  }

  private static final Clock SYSTEM =
      new Clock() {
        @Override
        public long nanoTime() {
          return System.nanoTime();
        }

        @Override
        public long currentTimeMillis() {
          return System.currentTimeMillis();
        }
      };

  private final MpscAtomicArrayQueue<LogEvent> ring;
  private final AgentCounters counters;
  private final Clock clock;
  private final AtomicLong theoreticalArrival = new AtomicLong(Long.MIN_VALUE);
  private final AtomicLong captured = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private volatile LogSettings settings = LogSettings.OFF;

  /** Console records being joined, by thread name (agent thread only, bounded). */
  private final java.util.Map<String, ConsoleRecord> consoleRecords =
      new java.util.LinkedHashMap<String, ConsoleRecord>();

  /** A collector counting drops in {@code counters} (may be null in tests). */
  public LogCollector(AgentCounters counters) {
    this(counters, RING_CAPACITY, null);
  }

  /** A collector with an explicit ring size and clock (tests). */
  public LogCollector(AgentCounters counters, int ringCapacity, Clock clock) {
    this.counters = counters;
    this.ring = new MpscAtomicArrayQueue<LogEvent>(Math.max(2, ringCapacity));
    this.clock = clock == null ? SYSTEM : clock;
  }

  /** Publishes the {@code logs.*} settings in force (start, remote change). */
  public void settings(LogSettings value) {
    settings = value == null ? LogSettings.OFF : value;
  }

  /** The settings in force. */
  public LogSettings settings() {
    return settings;
  }

  /** {@code logs.mdc-keys} in force (shared array: never change it). */
  public String[] mdcKeys() {
    return settings.mdcKeys();
  }

  /**
   * Gate and rate token of one line (logging thread): see the class comment. A line refused by the
   * rate is counted as dropped.
   */
  public boolean admit(int level, String logger) {
    LogSettings s = settings;
    if (!s.wants(level, logger)) {
      return false;
    }
    if (takeToken(s.maxPerSecond())) {
      return true;
    }
    countDropped();
    return false;
  }

  /**
   * One token of the generic cell rate algorithm: emission interval {@code 1 s / rate}, tolerance
   * {@code (BURST - 1)} intervals.
   */
  private boolean takeToken(int perSecond) {
    long interval = Math.max(1L, NANOS_PER_SECOND / perSecond);
    long tolerance = interval * (LogSettings.BURST - 1);
    long now = clock.nanoTime();
    for (int attempt = 0; attempt < RATE_ATTEMPTS; attempt++) {
      long tat = theoreticalArrival.get();
      long base = tat == Long.MIN_VALUE || tat - now < 0 ? now : tat;
      if (base - now > tolerance) {
        return false;
      }
      if (theoreticalArrival.compareAndSet(tat, base + interval)) {
        return true;
      }
    }
    return false;
  }

  /**
   * One admitted line (logging thread): references only, into the ring; a full ring drops it
   * (counted). {@code context} is the thread's transaction (null outside one).
   */
  public void offer(
      int level,
      String logger,
      String message,
      Throwable error,
      TraceContext context,
      String[] mdcKeys,
      String[] mdcValues) {
    try {
      LogEvent event =
          new LogEvent(
              level,
              logger,
              Thread.currentThread().getName(),
              clock.currentTimeMillis(),
              message,
              error,
              context == null ? 0L : context.txId,
              context == null ? 0L : context.traceIdHi,
              context == null ? 0L : context.traceIdLo,
              context == null ? 0L : context.spanId,
              mdcKeys,
              mdcValues);
      if (ring.offer(event)) {
        captured.incrementAndGet();
      } else {
        countDropped();
      }
    } catch (RuntimeException e) {
      countDropped();
    }
  }

  /**
   * One console line (ADR-0010 C-280 (11), {@link ConsoleCapture}; the writing thread): a line that
   * starts a record takes a rate token (refused: counted), a stack trace continuation does not;
   * then references only into the ring (a full ring drops it, counted).
   */
  public void offerConsole(
      int level,
      String logger,
      byte[] raw,
      java.nio.charset.Charset charset,
      boolean continuation,
      TraceContext context) {
    try {
      if (!continuation && !takeToken(settings.maxPerSecond())) {
        countDropped();
        return;
      }
      LogEvent event =
          new LogEvent(
              level,
              logger,
              Thread.currentThread().getName(),
              clock.currentTimeMillis(),
              raw,
              charset,
              continuation,
              context == null ? 0L : context.txId,
              context == null ? 0L : context.traceIdHi,
              context == null ? 0L : context.traceIdLo,
              context == null ? 0L : context.spanId);
      if (ring.offer(event)) {
        captured.incrementAndGet();
      } else {
        countDropped();
      }
    } catch (RuntimeException e) {
      countDropped();
    }
  }

  /** The collector's wall clock (epoch milliseconds). */
  long nowMillis() {
    return clock.currentTimeMillis();
  }

  private void countDropped() {
    dropped.incrementAndGet();
    if (counters != null) {
      counters.incDropped(Queues.LOG);
    }
  }

  /** Lines admitted into the ring since the start (self-diagnostics). */
  public long captured() {
    return captured.get();
  }

  /** Lines dropped by the rate or a full ring since the start (self-diagnostics). */
  public long dropped() {
    return dropped.get();
  }

  /** Lines waiting in the ring. */
  public int pending() {
    return ring.size();
  }

  /** The oldest line in the ring without taking it (tests: what the logging thread stored). */
  LogEvent peek() {
    return ring.peek();
  }

  /**
   * Module tests of the logging instrumentation (which run without the protocol classes): takes
   * every line from the ring as the logging thread stored it, oldest first. The agent itself never
   * calls this ({@link #drainTo} is its consumer).
   */
  public java.util.List<LogEvent> takeAll() {
    java.util.List<LogEvent> out = new java.util.ArrayList<LogEvent>();
    LogEvent e;
    while ((e = ring.relaxedPoll()) != null) {
      out.add(e);
    }
    return out;
  }

  /**
   * Encodes every line in the ring into {@code LogBatch}es and offers them to {@code queue} (agent
   * thread, single consumer). Console lines (ADR-0010 C-280 (11)) of one thread are joined: a stack
   * trace continuation within {@value #JOIN_MS} ms of the thread's previous console line goes into
   * that record's stack; a record whose last line is younger than that waits for the next drain,
   * unless {@code all}. Returns the number of records encoded. Never throws.
   */
  public int drainTo(AgentQueue<QueueItem> queue) {
    return drainTo(queue, false);
  }

  /** {@link #drainTo(AgentQueue)} that also encodes every waiting console record (shutdown). */
  public int drainAllTo(AgentQueue<QueueItem> queue) {
    return drainTo(queue, true);
  }

  private int drainTo(AgentQueue<QueueItem> queue, boolean all) {
    Batcher out = new Batcher(queue);
    LogMasker masker = settings.masker();
    LogEvent event;
    while ((event = ring.relaxedPoll()) != null) {
      try {
        if (event.raw == null) {
          out.add(record(event, masker));
          continue;
        }
        String text = decode(event);
        ConsoleRecord open = consoleRecords.get(event.thread);
        if (event.continuation && open != null && event.epochMs - open.lastMs <= JOIN_MS) {
          open.join(text, event.epochMs);
          continue;
        }
        if (open != null) {
          consoleRecords.remove(event.thread);
          out.add(open.record(masker));
        }
        if (consoleRecords.size() >= MAX_OPEN_CONSOLE_RECORDS) {
          flushConsole(out, masker, Long.MAX_VALUE);
        }
        consoleRecords.put(event.thread, new ConsoleRecord(event, text));
      } catch (RuntimeException e) {
        countDropped();
      }
    }
    flushConsole(out, masker, all ? Long.MAX_VALUE : clock.currentTimeMillis() - JOIN_MS);
    out.finish();
    return out.records;
  }

  /** Encodes the open console records whose last line is not newer than {@code beforeMs}. */
  private void flushConsole(Batcher out, LogMasker masker, long beforeMs) {
    java.util.Iterator<ConsoleRecord> it = consoleRecords.values().iterator();
    while (it.hasNext()) {
      ConsoleRecord open = it.next();
      if (open.lastMs <= beforeMs) {
        it.remove();
        try {
          out.add(open.record(masker));
        } catch (RuntimeException e) {
          countDropped();
        }
      }
    }
  }

  private static String decode(LogEvent e) {
    java.nio.charset.Charset charset =
        e.charset == null ? java.nio.charset.Charset.defaultCharset() : e.charset;
    return new String(e.raw, charset);
  }

  /** Builds the batches of one drain. */
  private static final class Batcher {
    private final AgentQueue<QueueItem> queue;
    private LogBatch.Builder batch;
    private int bytes;
    int records;

    Batcher(AgentQueue<QueueItem> queue) {
      this.queue = queue;
    }

    void add(LogRecord record) {
      int size = record.getSerializedSize() + 8;
      if (batch != null
          && (batch.getRecordsCount() >= ProtocolLimits.MAX_LOG_RECORDS_PER_BATCH
              || bytes + size > BATCH_TARGET_BYTES)) {
        queue.offer(PreparedBatch.logs(batch.build()));
        batch = null;
      }
      if (batch == null) {
        batch = LogBatch.newBuilder();
        bytes = 0;
      }
      batch.addRecords(record);
      bytes += size;
      records++;
    }

    void finish() {
      if (batch != null && batch.getRecordsCount() > 0) {
        queue.offer(PreparedBatch.logs(batch.build()));
      }
      batch = null;
    }
  }

  /**
   * A console record being joined (agent thread only): its first line is the message, the stack
   * trace lines that followed become its stack, at most {@value
   * ProtocolLimits#MAX_LOG_STACK_FRAMES} frames and {@value ProtocolLimits#MAX_LOG_STACK_CAUSES}
   * causes.
   */
  private static final class ConsoleRecord {
    final LogEvent first;
    final String message;
    final StringBuilder stack = new StringBuilder();
    long lastMs;
    int frames;
    int causes;
    int skippedFrames;
    boolean causesCut;

    ConsoleRecord(LogEvent first, String message) {
      this.first = first;
      this.message = message;
      this.lastMs = first.epochMs;
    }

    void join(String line, long epochMs) {
      lastMs = epochMs;
      String trimmed = line.trim();
      boolean frame = trimmed.startsWith("at ");
      boolean cause = trimmed.startsWith("Caused by:");
      if (causesCut) {
        return;
      }
      if (cause) {
        if (causes >= ProtocolLimits.MAX_LOG_STACK_CAUSES) {
          causesCut = true;
          appendLine("... more causes");
          return;
        }
        causes++;
      }
      if (frame) {
        if (frames >= ProtocolLimits.MAX_LOG_STACK_FRAMES) {
          skippedFrames++;
          return;
        }
        frames++;
      }
      appendLine(line);
    }

    private void appendLine(String line) {
      if (stack.length() > ProtocolLimits.MAX_LOG_STACK_BYTES + MASK_SLACK_CHARS) {
        return;
      }
      if (stack.length() > 0) {
        stack.append('\n');
      }
      stack.append(line);
    }

    LogRecord record(LogMasker masker) {
      if (skippedFrames > 0) {
        appendLine("\t... " + skippedFrames + " more frames");
      }
      String stackText = stack.length() == 0 ? "" : message + "\n" + stack;
      LogEvent e = first;
      LogRecord base =
          LogCollector.record(
              new LogEvent(
                  e.level,
                  e.logger,
                  e.thread,
                  e.epochMs,
                  message,
                  null,
                  e.txId,
                  e.traceIdHi,
                  e.traceIdLo,
                  e.spanId,
                  null,
                  null),
              masker);
      if (stackText.isEmpty()) {
        return base;
      }
      String masked = masker.mask(stackText);
      String cut = Utf8.cut(masked, ProtocolLimits.MAX_LOG_STACK_BYTES);
      LogRecord.Builder b = base.toBuilder().setStack(cut);
      String exceptionClass = exceptionClass(message);
      if (exceptionClass != null) {
        b.setExceptionClass(Utf8.cut(exceptionClass, ProtocolLimits.MAX_LOGGER_BYTES));
      }
      if (cut.length() < masked.length()) {
        b.setTruncated(true);
      }
      return b.build();
    }
  }

  /**
   * The throwable class at the start of a printed stack trace's first line ({@code
   * java.lang.IllegalStateException: message}), or null when the line does not start with a
   * qualified class name.
   */
  static String exceptionClass(String line) {
    int end = line.indexOf(':');
    String name = (end < 0 ? line : line.substring(0, end)).trim();
    if (name.isEmpty() || name.length() > 256 || name.indexOf('.') < 0) {
      return null;
    }
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (!(Character.isJavaIdentifierPart(c) || c == '.')) {
        return null;
      }
    }
    return name;
  }

  /** The masked, capped record of one line. */
  static LogRecord record(LogEvent e, LogMasker masker) {
    boolean truncated = false;
    String message = e.message == null ? "" : e.message;
    int maxChars = ProtocolLimits.MAX_LOG_MESSAGE_BYTES + MASK_SLACK_CHARS;
    if (message.length() > maxChars) {
      message = message.substring(0, maxChars);
      truncated = true;
    }
    message = masker.mask(message);
    String cutMessage = Utf8.cut(message, ProtocolLimits.MAX_LOG_MESSAGE_BYTES);
    truncated |= cutMessage.length() < message.length();
    LogRecord.Builder r =
        LogRecord.newBuilder()
            .setTsMs(e.epochMs)
            .setLevelValue(e.level)
            .setLogger(Utf8.cut(e.logger, ProtocolLimits.MAX_LOGGER_BYTES))
            .setThread(Utf8.cut(e.thread, ProtocolLimits.MAX_LOG_THREAD_BYTES))
            .setMessage(cutMessage);
    if (e.txId != 0L) {
      r.setTxId(e.txId).setTraceId(traceId(e.traceIdHi, e.traceIdLo)).setSpanId(e.spanId);
    }
    if (e.error != null) {
      r.setExceptionClass(Utf8.cut(e.error.getClass().getName(), ProtocolLimits.MAX_LOGGER_BYTES));
      String stack = masker.mask(LogStacks.text(e.error));
      String cutStack = Utf8.cut(stack, ProtocolLimits.MAX_LOG_STACK_BYTES);
      truncated |= cutStack.length() < stack.length();
      r.setStack(cutStack);
    }
    // Values read for another key list (logs.mdc-keys changed meanwhile) are not attached.
    if (e.mdcKeys != null && e.mdcValues != null && e.mdcKeys.length == e.mdcValues.length) {
      int n = Math.min(e.mdcKeys.length, ProtocolLimits.MAX_LOG_MDC);
      for (int i = 0; i < n; i++) {
        String value = e.mdcValues[i];
        if (value == null || e.mdcKeys[i] == null) {
          continue;
        }
        r.addMdc(
            KeyValue.newBuilder()
                .setKey(Utf8.cut(e.mdcKeys[i], ProtocolLimits.MAX_KEY_BYTES))
                .setValue(Utf8.cut(masker.mask(value), ProtocolLimits.MAX_VALUE_BYTES)));
      }
    }
    return r.setTruncated(truncated).build();
  }

  private static ByteString traceId(long hi, long lo) {
    byte[] bytes = new byte[ProtocolLimits.TRACE_ID_BYTES];
    for (int i = 0; i < 8; i++) {
      bytes[i] = (byte) (hi >>> (56 - 8 * i));
      bytes[8 + i] = (byte) (lo >>> (56 - 8 * i));
    }
    return ByteString.copyFrom(bytes);
  }
}
