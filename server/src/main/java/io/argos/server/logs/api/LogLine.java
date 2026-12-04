/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs.api;

import java.util.Map;
import java.util.Objects;

/**
 * One decoded log line, independent of the transport (ADR-0010 C-280 (10)): the fields of 11 {@code
 * LogRecord} as values. Texts may still hold values to mask: the log component masks them.
 *
 * @param tsMs time of the line, epoch milliseconds of the sender's clock
 * @param level level
 * @param logger logger name
 * @param thread thread name
 * @param message the message
 * @param txId transaction id, 0 outside a transaction
 * @param traceIdHi high 64 bits of the trace id, 0 outside a transaction
 * @param traceIdLo low 64 bits of the trace id, 0 outside a transaction
 * @param spanId span id, 0 outside a transaction
 * @param exceptionClass the logged throwable's class, empty without one
 * @param stack the throwable as text, empty without one
 * @param truncated the sender cut the message or stack
 * @param mdc the allowed MDC values (key to value, order kept)
 */
public record LogLine(
    long tsMs,
    Level level,
    String logger,
    String thread,
    String message,
    long txId,
    long traceIdHi,
    long traceIdLo,
    long spanId,
    String exceptionClass,
    String stack,
    boolean truncated,
    Map<String, String> mdc) {

  /** Validates. */
  public LogLine {
    Objects.requireNonNull(level, "level");
    logger = logger == null ? "" : logger;
    thread = thread == null ? "" : thread;
    message = message == null ? "" : message;
    exceptionClass = exceptionClass == null ? "" : exceptionClass;
    stack = stack == null ? "" : stack;
    mdc = mdc == null ? Map.of() : mdc;
  }

  /** Rough heap size of the line (the log queue's byte bound). */
  public long estimatedBytes() {
    long bytes =
        160L + 2L * (logger.length() + thread.length() + message.length() + stack.length());
    bytes += 2L * exceptionClass.length();
    for (Map.Entry<String, String> e : mdc.entrySet()) {
      bytes += 64L + 2L * (e.getKey().length() + e.getValue().length());
    }
    return bytes;
  }

  /** Levels of a line: the ClickHouse {@code Enum8} values of {@code logs.level}. */
  public enum Level {
    ERROR(1),
    WARN(2),
    INFO(3);

    private final int enum8;

    Level(int enum8) {
      this.enum8 = enum8;
    }

    /** The {@code Enum8} value. */
    public int enum8() {
      return enum8;
    }
  }
}
