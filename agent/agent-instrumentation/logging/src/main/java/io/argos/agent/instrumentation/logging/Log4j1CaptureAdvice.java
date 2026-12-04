/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the exit of the logging constructors of {@code org.apache.log4j.spi.LoggingEvent}
 * (Log4j 1.2 and reload4j; the five and six argument forms that {@code Category.forcedLog} uses,
 * not the deserialization form) (ADR-0010 C-280, 10 §6.9.1, constructor exit only, A-7). {@link
 * Log4j1Helper#capture} applies the collection gate first; the rendered message it reads is the one
 * Log4j caches in the event for its appenders. Nothing is changed.
 */
public final class Log4j1CaptureAdvice {
  private Log4j1CaptureAdvice() {}

  @Advice.OnMethodExit(suppress = Throwable.class)
  public static void exit(@Advice.This Object event) {
    if (Argos.skip(LoggingModule.MODULE_ID)) {
      return;
    }
    Log4j1Helper.capture(Argos.tracer(), event);
  }
}
