/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.console;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code java.io.PrintStream.write(int)} (ADR-0010 C-280 (11)): one byte to
 * {@code Tracer.consoleWrite}. Nothing of the call is changed.
 */
public final class PrintStreamWriteByteAdvice {
  private PrintStreamWriteByteAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.This Object stream, @Advice.Argument(0) int b) {
    if (Argos.skip(ConsoleModule.MODULE_ID)) {
      return;
    }
    Argos.tracer().consoleWrite(stream, b);
  }
}
