/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code AbstractRedisAsyncCommands.dispatch(RedisCommand)}, the method every command
 * of the asynchronous API, and through it of the synchronous API (Spring Data Redis included),
 * passes: at the entry the command's step opens in the thread's transaction ({@link
 * LettuceHelper#start}); it closes when the command completes ({@link LettuceCompleteAdvice},
 * {@link LettuceFailAdvice}, {@link LettuceCancelAdvice}), or at this exit when {@code dispatch}
 * throws. The returned future and the exception reach the application unchanged.
 */
public final class LettuceDispatchAdvice {
  private LettuceDispatchAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static Object enter(@Advice.This Object commands, @Advice.Argument(0) Object command) {
    if (Argos.skip(RedisLettuceModule.MODULE_ID)) {
      return null;
    }
    return LettuceHelper.start(commands, command);
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(@Advice.Enter Object started, @Advice.Thrown Throwable error) {
    if (started == null || error == null) {
      return;
    }
    LettuceHelper.end(started, error);
  }
}
