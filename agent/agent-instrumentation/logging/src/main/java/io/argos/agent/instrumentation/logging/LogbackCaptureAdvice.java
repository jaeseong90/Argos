/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the exit of Logback's {@code LoggingEvent(String fqcn, Logger logger, Level level,
 * String message, Throwable throwable, Object[] argArray)} (ADR-0010 C-280, 10 §6.9.1, constructor
 * exit only, A-7): Logback creates the event on the logging thread after the level check, so every
 * event is a line the application logs. {@link LogbackHelper#capture} applies the collection gate
 * first and formats nothing for a refused line. The event is never changed.
 */
public final class LogbackCaptureAdvice {
  private LogbackCaptureAdvice() {}

  @Advice.OnMethodExit(suppress = Throwable.class)
  public static void exit(
      @Advice.Argument(1) Object logger,
      @Advice.Argument(2) Object level,
      @Advice.Argument(3) String message,
      @Advice.Argument(4) Throwable throwable,
      @Advice.Argument(5) Object[] arguments) {
    if (Argos.skip(LoggingModule.MODULE_ID)) {
      return;
    }
    LogbackHelper.capture(Argos.tracer(), logger, level, message, throwable, arguments);
  }
}
