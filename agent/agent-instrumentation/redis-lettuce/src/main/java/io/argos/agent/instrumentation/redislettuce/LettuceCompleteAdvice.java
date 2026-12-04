/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code AsyncCommand.completeResult()}: the reply arrived and the future
 * is about to complete, so the command's step closes now, before a waiting application thread wakes
 * up ({@link LettuceHelper#completed}; an error reply is a failed call). Commands the module did
 * not start (Lettuce's own handshake, a command outside a transaction) are not found and cost one
 * lookup.
 */
public final class LettuceCompleteAdvice {
  private LettuceCompleteAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.This Object command) {
    if (Argos.skip(RedisLettuceModule.MODULE_ID)) {
      return;
    }
    LettuceHelper.completed(command);
  }
}
