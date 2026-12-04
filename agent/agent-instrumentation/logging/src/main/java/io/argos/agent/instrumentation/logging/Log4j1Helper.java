/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import io.argos.agent.bootstrap.LogLevel;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import java.util.Hashtable;
import org.apache.log4j.Level;
import org.apache.log4j.Priority;
import org.apache.log4j.spi.LoggingEvent;
import org.apache.log4j.spi.ThrowableInformation;

/**
 * Helper of the Log4j 1.2 and reload4j advice (10 §6.9): the event takes its MDC copy at creation
 * ({@code getMDCCopy()}, the call Log4j's own {@code AsyncAppender} makes on the logging thread),
 * then the advice replaces {@code mdcCopy} with a copy that adds the two Argos keys. {@code
 * LoggingEvent.getMDC(key)} reads {@code mdcCopy} first, so the keys stay with the event on any
 * thread and after the application's {@code MDC.clear()}. Never logs.
 */
public final class Log4j1Helper {
  private Log4j1Helper() {}

  /** {@code getMDCCopy()} of the event (once per event; Log4j ignores later calls). */
  public static void snapshot(Object event) {
    if (event instanceof LoggingEvent) {
      ((LoggingEvent) event).getMDCCopy();
    }
  }

  /**
   * Reads the {@code mdc:<key>} user id from {@code mdcCopy}; returns a new MDC copy with the
   * entries of {@code mdcCopy} and the two keys, or null when {@code mdcCopy} has the trace id key
   * already (a second constructor of the same event, or an application value, is kept).
   */
  @SuppressWarnings("JdkObsolete") // the field mdcCopy of Log4j 1.2 is a Hashtable
  public static Hashtable<Object, Object> withIds(
      Tracer tracer, TraceContext context, Hashtable<?, ?> mdcCopy) {
    String userIdKey = LoggingHelper.userIdKey(tracer);
    if (userIdKey != null && mdcCopy != null) {
      LoggingHelper.userId(tracer, context, mdcCopy.get(userIdKey));
    }
    if (mdcCopy != null && mdcCopy.containsKey(LoggingHelper.TRACE_ID_KEY)) {
      return null;
    }
    Hashtable<Object, Object> copy =
        new Hashtable<Object, Object>(((mdcCopy == null ? 0 : mdcCopy.size()) + 2) * 4 / 3 + 1);
    if (mdcCopy != null) {
      copy.putAll(mdcCopy);
    }
    copy.put(LoggingHelper.TRACE_ID_KEY, LoggingHelper.traceId(context));
    copy.put(LoggingHelper.TX_ID_KEY, LoggingHelper.txId(context));
    return copy;
  }

  /**
   * Log collection of one Log4j 1.2 / reload4j event (ADR-0010 C-280): the level from {@code
   * Priority.toInt()} (FATAL and ERROR are ERROR, WARN, INFO; finer levels are not collected), the
   * logger name, the gate ({@link Tracer#logAdmit}), and only for an admitted line the rendered
   * message ({@code getRenderedMessage()}, which Log4j caches in the event for its appenders), the
   * throwable and the values of {@code logs.mdc-keys} ({@code getMDC(key)}). Never logs.
   */
  public static void capture(Tracer tracer, Object event) {
    if (!(event instanceof LoggingEvent)) {
      return;
    }
    LoggingEvent e = (LoggingEvent) event;
    Level level = e.getLevel();
    int logLevel = level == null ? LogLevel.NONE : level(level.toInt());
    if (logLevel == LogLevel.NONE) {
      return;
    }
    String name = e.getLoggerName();
    if (!tracer.logAdmit(logLevel, name)) {
      return;
    }
    ThrowableInformation info = e.getThrowableInformation();
    String[] keys = tracer.logMdcKeys();
    String[] values = null;
    if (keys != null && keys.length > 0) {
      values = new String[keys.length];
      for (int i = 0; i < keys.length; i++) {
        Object value = e.getMDC(keys[i]);
        values[i] = value == null ? null : value.toString();
      }
    }
    tracer.log(
        logLevel, name, e.getRenderedMessage(), info == null ? null : info.getThrowable(), values);
  }

  /** The {@link LogLevel} of a Log4j 1 {@code Priority.toInt()} value. */
  static int level(int priority) {
    if (priority >= Priority.ERROR_INT) {
      return LogLevel.ERROR;
    }
    if (priority >= Priority.WARN_INT) {
      return LogLevel.WARN;
    }
    return priority >= Priority.INFO_INT ? LogLevel.INFO : LogLevel.NONE;
  }
}
