/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redisjedis;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the exit of {@code Connection.readProtocolWithCheckingBroken()} (Jedis 3 and later),
 * where every reply is read: the step pending on the connection closes ({@link JedisHelper#reply});
 * an error reply ({@code JedisDataException}) or a broken connection fails it. The reply and the
 * exception reach Jedis unchanged.
 */
public final class JedisReadAdvice {
  private JedisReadAdvice() {}

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(@Advice.This Object connection, @Advice.Thrown Throwable error) {
    if (Argos.skip(RedisJedisModule.MODULE_ID)) {
      return;
    }
    JedisHelper.reply(connection, error);
  }
}
