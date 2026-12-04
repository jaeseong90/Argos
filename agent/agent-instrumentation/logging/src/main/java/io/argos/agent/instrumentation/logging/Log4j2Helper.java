/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import io.argos.agent.bootstrap.LogLevel;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.message.Message;
import org.apache.logging.log4j.util.StringMap;

/**
 * Helper of the Log4j 2 advice (10 §6.9): the context data a {@code ThreadContextDataInjector}
 * returned for a new log event gets the two Argos keys when it is mutable. A frozen map (the
 * thread's own read-only context of the copy-on-write and default injectors, 10 §18 U-13) is never
 * changed: those events carry no Argos keys (module README). Log4j API types only ({@code
 * StringMap}, Apache-2.0); never logs.
 */
public final class Log4j2Helper {
  private Log4j2Helper() {}

  /**
   * Reads the {@code mdc:<key>} user id from {@code contextData} and adds the trace and transaction
   * ids when the map is a mutable {@code StringMap} without them.
   *
   * @return true when the keys were added
   */
  public static boolean inject(Tracer tracer, TraceContext context, Object contextData) {
    if (!(contextData instanceof StringMap)) {
      return false;
    }
    StringMap map = (StringMap) contextData;
    String userIdKey = LoggingHelper.userIdKey(tracer);
    if (userIdKey != null) {
      LoggingHelper.userId(tracer, context, map.getValue(userIdKey));
    }
    if (map.isFrozen() || map.getValue(LoggingHelper.TRACE_ID_KEY) != null) {
      return false;
    }
    try {
      map.putValue(LoggingHelper.TRACE_ID_KEY, LoggingHelper.traceId(context));
      map.putValue(LoggingHelper.TX_ID_KEY, LoggingHelper.txId(context));
      return true;
    } catch (UnsupportedOperationException readOnly) {
      // A read-only view that does not report itself frozen: left unchanged.
      return false;
    }
  }

  /**
   * Log collection of one Log4j 2 event (ADR-0010 C-280): the level from {@code Level.intLevel()}
   * (FATAL and ERROR are ERROR, up to 300 WARN, up to 400 INFO, anything finer is not collected),
   * the logger name, the gate ({@link Tracer#logAdmit}), and only for an admitted line the
   * formatted message ({@code Message.getFormattedMessage()}), the throwable (the argument, else
   * the message's own) and the values of {@code logs.mdc-keys} in the {@code ThreadContext}. Never
   * logs.
   */
  public static void capture(
      Tracer tracer, Object logger, Object level, Object message, Throwable throwable) {
    if (!(level instanceof Level)) {
      return;
    }
    int logLevel = level(((Level) level).intLevel());
    if (logLevel == LogLevel.NONE) {
      return;
    }
    String name = logger instanceof Logger ? ((Logger) logger).getName() : null;
    if (!tracer.logAdmit(logLevel, name)) {
      return;
    }
    String text = null;
    Throwable error = throwable;
    if (message instanceof Message) {
      Message m = (Message) message;
      text = m.getFormattedMessage();
      if (error == null) {
        error = m.getThrowable();
      }
    }
    tracer.log(logLevel, name, text, error, mdc(tracer.logMdcKeys()));
  }

  /** The {@link LogLevel} of a Log4j 2 {@code intLevel} ({@code OFF} 0 is not a line). */
  static int level(int intLevel) {
    if (intLevel <= 0) {
      return LogLevel.NONE;
    }
    if (intLevel <= 200) {
      return LogLevel.ERROR;
    }
    if (intLevel <= 300) {
      return LogLevel.WARN;
    }
    return intLevel <= 400 ? LogLevel.INFO : LogLevel.NONE;
  }

  private static String[] mdc(String[] keys) {
    if (keys == null || keys.length == 0) {
      return null;
    }
    String[] values = new String[keys.length];
    for (int i = 0; i < keys.length; i++) {
      values[i] = ThreadContext.get(keys[i]);
    }
    return values;
  }
}
