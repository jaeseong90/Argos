/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.logs;

import io.argos.agent.bootstrap.LogLevel;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.log.AgentLogger;
import java.nio.charset.Charset;
import java.util.Arrays;

/**
 * Standard output capture (ADR-0010 C-280 (11), 10 §6.9.3): the bytes the application writes to the
 * {@code System.out} and {@code System.err} it had when the agent started become log lines ({@value
 * #STDOUT} at INFO, {@value #STDERR} at WARN) of the log collector, with the same gate, rate,
 * masking, caps, drop counting and transaction ids as framework log lines.
 *
 * <p>On the writing thread (the {@code java.io.PrintStream} advice of the logging module, {@code
 * Tracer.consoleWrite}): an identity check of the stream (another {@code PrintStream}, or a stream
 * the application set later with {@code System.setOut}, is never captured; the agent never replaces
 * the application's streams), the gate ({@code logs.enabled}, {@code logs.capture-stdout}, the
 * level), no capture while a logging framework appender writes on this thread ({@link #appender},
 * the framework's own line is collected already), no capture inside the capture (re-entrance flag).
 * The bytes go into a line buffer of the thread and stream, at most {@value #MAX_LINE_BYTES} bytes;
 * a complete line (a {@code \n}, a {@code \r} before it removed) or a full buffer is handed to the
 * collector as raw bytes: no decoding, no masking here. A partial line older than {@value
 * #PARTIAL_EXPIRY_MS} ms is handed over at the thread's next write. The buffers are thread-local:
 * they end with their thread.
 *
 * <p>Stack trace lines ({@code \tat }, {@code Caused by:}, {@code Suppressed:}, {@code \t... n
 * more}) take no rate token: the agent thread joins them into the thread's previous line when they
 * follow it within 100 ms ({@link LogCollector}).
 */
public final class ConsoleCapture {
  /** Logger name of {@code System.out} lines. */
  public static final String STDOUT = "System.out";

  /** Logger name of {@code System.err} lines. */
  public static final String STDERR = "System.err";

  /** The longest line kept; a longer one is handed over in pieces of this size. */
  public static final int MAX_LINE_BYTES = 8 * 1024;

  /** A partial line older than this is handed over at the next write of its thread. */
  static final long PARTIAL_EXPIRY_MS = 5_000;

  private static final int INITIAL_BYTES = 256;

  private final LogCollector logs;
  private final Object out;
  private final Object err;
  private final Charset outCharset;
  private final Charset errCharset;

  // One capture per tracer (one per agent; tests build several), so the thread-local is per
  // instance.
  @SuppressWarnings("ThreadLocalUsage")
  private final ThreadLocal<ThreadState> state =
      new ThreadLocal<ThreadState>() {
        @Override
        protected ThreadState initialValue() {
          return new ThreadState();
        }
      };

  /**
   * The capture of the streams {@code out} and {@code err} (the {@code System.out} and {@code
   * System.err} of the agent start) with their charsets.
   */
  public ConsoleCapture(
      LogCollector logs, Object out, Object err, Charset outCharset, Charset errCharset) {
    this.logs = logs;
    this.out = out;
    this.err = err;
    this.outCharset = outCharset == null ? Charset.defaultCharset() : outCharset;
    this.errCharset = errCharset == null ? Charset.defaultCharset() : errCharset;
  }

  /** The capture of the {@code System.out} and {@code System.err} of the agent start. */
  public static ConsoleCapture ofSystem(LogCollector logs) {
    return new ConsoleCapture(
        logs,
        AgentLogger.originalOut(),
        AgentLogger.originalErr(),
        charset("stdout.encoding"),
        charset("stderr.encoding"));
  }

  /** The charset of a {@code stdout.encoding} property (JDK 19+, else the older names). */
  static Charset charset(String property) {
    String[] names = {property, "sun." + property};
    for (String name : names) {
      try {
        String value = System.getProperty(name);
        if (value != null && Charset.isSupported(value)) {
          return Charset.forName(value);
        }
      } catch (RuntimeException e) {
        // the next name, else the default charset
      }
    }
    return Charset.defaultCharset();
  }

  /**
   * Whether a write to {@code stream} may be captured: the original {@code System.out} or {@code
   * System.err} with console capture on for its level. Two identity checks and a volatile read; the
   * caller looks up the transaction only when this is true.
   */
  public boolean captures(Object stream) {
    int level = levelOf(stream);
    return level != LogLevel.NONE && logs.settings().wantsConsole(level);
  }

  /** {@code write(byte[], int, int)} of a {@code PrintStream}. */
  public void write(Object stream, byte[] buf, int off, int len, TraceContext context) {
    int level = levelOf(stream);
    if (level == LogLevel.NONE || buf == null || len <= 0 || off < 0 || off + len > buf.length) {
      return;
    }
    ThreadState s = entered(level);
    if (s == null) {
      return;
    }
    try {
      LineBuffer line = level == LogLevel.INFO ? s.out() : s.err();
      for (int i = off; i < off + len; i++) {
        append(line, buf[i], level, context);
      }
    } finally {
      s.busy = false;
    }
  }

  /** {@code write(int)} of a {@code PrintStream}. */
  public void write(Object stream, int b, TraceContext context) {
    int level = levelOf(stream);
    if (level == LogLevel.NONE) {
      return;
    }
    ThreadState s = entered(level);
    if (s == null) {
      return;
    }
    try {
      append(level == LogLevel.INFO ? s.out() : s.err(), (byte) b, level, context);
    } finally {
      s.busy = false;
    }
  }

  /** A logging framework appender starts or ends writing on this thread. */
  public void appender(boolean entering) {
    ThreadState s = state.get();
    s.appenders = Math.max(0, s.appenders + (entering ? 1 : -1));
  }

  /** {@link LogLevel#INFO} for the original out, {@link LogLevel#WARN} for err, else NONE. */
  @SuppressWarnings("ReferenceEquality") // stream identity by design (C-280 (11) 2)
  private int levelOf(Object stream) {
    if (stream == null) {
      return LogLevel.NONE;
    }
    if (stream == out) {
      return LogLevel.INFO;
    }
    return stream == err ? LogLevel.WARN : LogLevel.NONE;
  }

  /** The thread's state when this write is captured (and marked busy), else null. */
  private ThreadState entered(int level) {
    if (!logs.settings().wantsConsole(level)) {
      return null;
    }
    ThreadState s = state.get();
    if (s.busy || s.appenders > 0) {
      return null;
    }
    s.busy = true;
    return s;
  }

  private void append(LineBuffer line, byte b, int level, TraceContext context) {
    if (line.length > 0 && logs.nowMillis() - line.startedMs > PARTIAL_EXPIRY_MS) {
      emit(line, level, context);
    }
    if (b == '\n') {
      emit(line, level, context);
      return;
    }
    if (line.length == 0) {
      line.startedMs = logs.nowMillis();
    }
    line.add(b);
    if (line.length >= MAX_LINE_BYTES) {
      emit(line, level, context);
    }
  }

  /** Hands the buffered line (without a trailing {@code \r}) to the collector and clears it. */
  private void emit(LineBuffer line, int level, TraceContext context) {
    int length = line.length;
    if (length > 0 && line.bytes[length - 1] == '\r') {
      length--;
    }
    if (length == 0) {
      line.length = 0;
      return;
    }
    byte[] copy = Arrays.copyOf(line.bytes, length);
    line.length = 0;
    line.shrink();
    boolean continuation = isContinuation(copy);
    logs.offerConsole(
        level,
        level == LogLevel.INFO ? STDOUT : STDERR,
        copy,
        level == LogLevel.INFO ? outCharset : errCharset,
        continuation,
        context);
  }

  /**
   * Whether a line continues a stack trace: it starts with {@code \tat }, {@code Caused by:},
   * {@code Suppressed:} (also after tabs) or {@code \t...}. ASCII only.
   */
  static boolean isContinuation(byte[] line) {
    int i = 0;
    while (i < line.length && line[i] == '\t') {
      i++;
    }
    if (i > 0 && (startsWith(line, i, "at ") || startsWith(line, i, "..."))) {
      return true;
    }
    return startsWith(line, i, "Caused by:") || startsWith(line, i, "Suppressed:");
  }

  private static boolean startsWith(byte[] line, int from, String prefix) {
    if (line.length - from < prefix.length()) {
      return false;
    }
    for (int k = 0; k < prefix.length(); k++) {
      if (line[from + k] != prefix.charAt(k)) {
        return false;
      }
    }
    return true;
  }

  /** The capture state of one thread. */
  private static final class ThreadState {
    boolean busy;
    int appenders;
    private LineBuffer out;
    private LineBuffer err;

    LineBuffer out() {
      if (out == null) {
        out = new LineBuffer();
      }
      return out;
    }

    LineBuffer err() {
      if (err == null) {
        err = new LineBuffer();
      }
      return err;
    }
  }

  /** One partial line, at most {@value ConsoleCapture#MAX_LINE_BYTES} bytes. */
  static final class LineBuffer {
    byte[] bytes = new byte[INITIAL_BYTES];
    int length;
    long startedMs;

    void add(byte b) {
      if (length == bytes.length) {
        bytes = Arrays.copyOf(bytes, Math.min(MAX_LINE_BYTES, bytes.length * 2));
      }
      bytes[length++] = b;
    }

    /** Gives a grown buffer back after a long line (the next line starts small again). */
    void shrink() {
      if (bytes.length > INITIAL_BYTES * 4) {
        bytes = new byte[INITIAL_BYTES];
      }
    }
  }
}
