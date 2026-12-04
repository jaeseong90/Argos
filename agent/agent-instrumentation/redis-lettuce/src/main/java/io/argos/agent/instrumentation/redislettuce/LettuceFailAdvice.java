/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code AsyncCommand.completeExceptionally(Throwable)}: the command failed
 * (a timeout of Lettuce's command expiry, a closed connection), so its step closes with that error
 * ({@link LettuceHelper#failed}). The error reaches the future unchanged.
 */
public final class LettuceFailAdvice {
  private LettuceFailAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.This Object command, @Advice.Argument(0) Throwable error) {
    if (Argos.skip(RedisLettuceModule.MODULE_ID)) {
      return;
    }
    LettuceHelper.failed(command, error);
  }
}
