/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code AsyncCommand.cancel(boolean)}: Lettuce's synchronous API cancels a
 * command whose timeout passed ({@code LettuceFutures.awaitOrCancel}), so a cancelled command's
 * step closes as a timeout ({@link LettuceHelper#cancelled}).
 */
public final class LettuceCancelAdvice {
  private LettuceCancelAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.This Object command) {
    if (Argos.skip(RedisLettuceModule.MODULE_ID)) {
      return;
    }
    LettuceHelper.cancelled(command);
  }
}
