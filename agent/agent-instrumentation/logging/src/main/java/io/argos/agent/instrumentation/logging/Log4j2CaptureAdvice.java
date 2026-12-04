/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code logMessage(String fqcn, Level level, Marker marker, Message
 * message, Throwable t)} of Log4j 2's {@code org.apache.logging.log4j.core.Logger} and {@code
 * AsyncLogger} (ADR-0010 C-280, 10 §6.9.1): Log4j calls it on the logging thread once per enabled
 * event (bridges call it directly). {@link Log4j2Helper#capture} applies the collection gate first.
 * Nothing is changed.
 */
public final class Log4j2CaptureAdvice {
  private Log4j2CaptureAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(
      @Advice.This Object logger,
      @Advice.Argument(1) Object level,
      @Advice.Argument(3) Object message,
      @Advice.Argument(4) Throwable throwable) {
    if (Argos.skip(LoggingModule.MODULE_ID)) {
      return;
    }
    Log4j2Helper.capture(Argos.tracer(), logger, level, message, throwable);
  }
}
