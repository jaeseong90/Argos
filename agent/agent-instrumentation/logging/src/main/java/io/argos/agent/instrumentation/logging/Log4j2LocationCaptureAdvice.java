/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code log(Level level, Marker marker, String fqcn, StackTraceElement
 * location, Message message, Throwable throwable)} of Log4j 2's {@code
 * org.apache.logging.log4j.core.Logger} and {@code AsyncLogger} (ADR-0010 C-280): the path of the
 * Log4j API's own logging calls ({@code logIfEnabled}, {@code LogBuilder}) since 2.13; it never
 * goes through {@code logMessage}, so each event is captured once. Nothing is changed.
 */
public final class Log4j2LocationCaptureAdvice {
  private Log4j2LocationCaptureAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(
      @Advice.This Object logger,
      @Advice.Argument(0) Object level,
      @Advice.Argument(4) Object message,
      @Advice.Argument(5) Throwable throwable) {
    if (Argos.skip(LoggingModule.MODULE_ID)) {
      return;
    }
    Log4j2Helper.capture(Argos.tracer(), logger, level, message, throwable);
  }
}
