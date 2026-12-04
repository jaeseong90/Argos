/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.logs;

/**
 * One captured log line between the logging thread and the agent thread that encodes it (ADR-0010
 * C-280 (3)): references to values that already existed when the line was logged, plus the time,
 * the thread name and the ids of the thread's transaction. Nothing here is masked yet; the object
 * lives in the bounded ring of {@link LogCollector} for at most one {@code argos-metrics} tick.
 * Public for the module tests of the logging instrumentation ({@link LogCollector#takeAll()}).
 */
public final class LogEvent {
  public final int level;
  public final String logger;
  public final String thread;
  public final long epochMs;
  public final String message;
  public final Throwable error;
  public final long txId;
  public final long traceIdHi;
  public final long traceIdLo;
  public final long spanId;
  public final String[] mdcKeys;
  public final String[] mdcValues;

  /** A console line (ADR-0010 C-280 (11)): its bytes, decoded on the agent thread; else null. */
  public final byte[] raw;

  /** The charset of {@link #raw}. */
  public final java.nio.charset.Charset charset;

  /** A console line that continues a stack trace ({@code at }, {@code Caused by:}, ...). */
  public final boolean continuation;

  LogEvent(
      int level,
      String logger,
      String thread,
      long epochMs,
      String message,
      Throwable error,
      long txId,
      long traceIdHi,
      long traceIdLo,
      long spanId,
      String[] mdcKeys,
      String[] mdcValues) {
    this.level = level;
    this.logger = logger;
    this.thread = thread;
    this.epochMs = epochMs;
    this.message = message;
    this.error = error;
    this.txId = txId;
    this.traceIdHi = traceIdHi;
    this.traceIdLo = traceIdLo;
    this.spanId = spanId;
    this.mdcKeys = mdcKeys;
    this.mdcValues = mdcValues;
    this.raw = null;
    this.charset = null;
    this.continuation = false;
  }

  /** A console line (ADR-0010 C-280 (11)). */
  LogEvent(
      int level,
      String logger,
      String thread,
      long epochMs,
      byte[] raw,
      java.nio.charset.Charset charset,
      boolean continuation,
      long txId,
      long traceIdHi,
      long traceIdLo,
      long spanId) {
    this.level = level;
    this.logger = logger;
    this.thread = thread;
    this.epochMs = epochMs;
    this.message = null;
    this.error = null;
    this.txId = txId;
    this.traceIdHi = traceIdHi;
    this.traceIdLo = traceIdLo;
    this.spanId = spanId;
    this.mdcKeys = null;
    this.mdcValues = null;
    this.raw = raw;
    this.charset = charset;
    this.continuation = continuation;
  }
}
