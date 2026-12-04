/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined around the write of a logging framework's stream appender (ADR-0010 C-280 (11) 3):
 * Logback's {@code OutputStreamAppender.subAppend}, Log4j 2's {@code
 * AbstractOutputStreamAppender.append} and Log4j 1's {@code WriterAppender.subAppend} (their
 * console appenders included). While it runs, console capture ignores this thread's writes to
 * {@code System.out} and {@code System.err}: the line is the framework's own and is collected
 * already. Works on any thread, an asynchronous appender's worker included. Nothing is changed.
 */
public final class AppenderWriteAdvice {
  private AppenderWriteAdvice() {}

  /** Non-null (a constant string, no allocation) when the appender depth was raised. */
  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static Object enter() {
    if (Argos.skip(LoggingModule.MODULE_ID)) {
      return null;
    }
    Argos.tracer().consoleAppender(true);
    return "appender";
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(@Advice.Enter Object entered) {
    if (entered == null) {
      return;
    }
    Argos.tracer().consoleAppender(false);
  }
}
