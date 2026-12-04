/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.console;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code java.io.PrintStream.write(byte[], int, int)} (ADR-0010 C-280
 * (11)): the bytes go to {@code Tracer.consoleWrite}, which keeps them only for the original {@code
 * System.out} / {@code System.err} with console capture on. Nothing of the call is changed.
 */
public final class PrintStreamWriteAdvice {
  private PrintStreamWriteAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(
      @Advice.This Object stream,
      @Advice.Argument(0) byte[] buf,
      @Advice.Argument(1) int off,
      @Advice.Argument(2) int len) {
    if (Argos.skip(ConsoleModule.MODULE_ID)) {
      return;
    }
    Argos.tracer().consoleWrite(stream, buf, off, len);
  }
}
