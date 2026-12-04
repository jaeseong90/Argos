/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redisjedis;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into Jedis' command funnel of {@code redis.clients.jedis.Connection}: {@code
 * sendCommand(CommandArguments)} (Jedis 4 and later) or {@code sendCommand(ProtocolCommand,
 * byte[][])} (Jedis 3). At the entry of the outermost send the command's step opens in the thread's
 * transaction ({@link JedisHelper#send}; a step still pending on the connection, a pipelined
 * command, closes first); it closes when the connection reads the reply ({@link JedisReadAdvice})
 * or at this exit when sending throws (a refused connection). A send inside it (the handshake of a
 * lazily connecting connection) is not recorded. The connection's {@code socketFactory} field is
 * read for the host (read-only). No Jedis type appears here; the helper casts.
 */
public final class JedisSendAdvice {
  private JedisSendAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static Object enter(
      @Advice.This Object connection,
      @Advice.Argument(0) Object command,
      @Advice.FieldValue("socketFactory") Object socketFactory) {
    if (Argos.skip(RedisJedisModule.MODULE_ID)) {
      return null;
    }
    return JedisHelper.send(connection, command, socketFactory);
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(
      @Advice.Enter Object entered,
      @Advice.This Object connection,
      @Advice.Thrown Throwable error) {
    if (entered == null) {
      return;
    }
    JedisHelper.sent(connection, error);
  }
}
