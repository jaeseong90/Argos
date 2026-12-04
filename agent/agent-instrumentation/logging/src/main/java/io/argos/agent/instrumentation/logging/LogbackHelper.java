/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import io.argos.agent.bootstrap.LogLevel;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import org.slf4j.Logger;
import org.slf4j.MDC;
import org.slf4j.helpers.MessageFormatter;

/**
 * Helper of the Logback advice (10 §6.9): reads the {@code mdc:<key>} user id source when a Logback
 * event is created (ADR-0010 C-125 (3)). Logback events take their MDC from the thread's SLF4J MDC
 * adapter, so the value read here is the one the event's MDC copy holds; the read has no side
 * effect (SLF4J is initialized: a Logback logger is creating the event). Uses the SLF4J API only
 * (MIT), never Logback types, and never logs.
 */
public final class LogbackHelper {
  private LogbackHelper() {}

  /** The user id of the MDC key {@code key} of the current thread, handed to the tracer. */
  public static void userId(Tracer tracer, TraceContext context, String key) {
    LoggingHelper.userId(tracer, context, MDC.get(key));
  }

  /**
   * Log collection of one Logback event (ADR-0010 C-280): the level from {@code Level.toString()},
   * the logger name through the SLF4J {@code Logger} interface, the gate ({@link Tracer#logAdmit}),
   * and only for an admitted line the message formatted as Logback formats it (SLF4J's {@code
   * MessageFormatter}; a message without arguments is used as it is) with the logged throwable (the
   * argument, else a throwable last argument, as Logback extracts it) and the values of {@code
   * logs.mdc-keys}. Never logs.
   */
  public static void capture(
      Tracer tracer,
      Object logger,
      Object level,
      String message,
      Throwable throwable,
      Object[] arguments) {
    int logLevel = LogLevel.of(level == null ? null : level.toString());
    if (logLevel == LogLevel.NONE) {
      return;
    }
    String name = logger instanceof Logger ? ((Logger) logger).getName() : null;
    if (!tracer.logAdmit(logLevel, name)) {
      return;
    }
    Throwable error = throwable;
    if (error == null
        && arguments != null
        && arguments.length > 0
        && arguments[arguments.length - 1] instanceof Throwable) {
      error = (Throwable) arguments[arguments.length - 1];
    }
    String text =
        arguments == null || arguments.length == 0 || message == null
            ? message
            : MessageFormatter.arrayFormat(message, arguments).getMessage();
    tracer.log(logLevel, name, text, error, mdc(tracer.logMdcKeys()));
  }

  /** The values of {@code keys} in the thread's SLF4J MDC, or null without keys. */
  static String[] mdc(String[] keys) {
    if (keys == null || keys.length == 0) {
      return null;
    }
    String[] values = new String[keys.length];
    for (int i = 0; i < keys.length; i++) {
      values[i] = MDC.get(keys[i]);
    }
    return values;
  }
}
