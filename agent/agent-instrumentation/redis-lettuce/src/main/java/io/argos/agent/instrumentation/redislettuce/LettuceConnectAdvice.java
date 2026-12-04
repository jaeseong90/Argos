/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code connectStatefulAsync(connection, endpoint, redisURI, ...)} of
 * {@code RedisClient} and {@code RedisClusterClient} (Lettuce 6.1 to 7.x, private): the connection
 * object (argument 0) is about to be connected to the address of the {@code RedisURI} (argument 2),
 * so its outgoing-call host {@code redis://host:port} is attached to it ({@link
 * LettuceHelper#connected}). No Lettuce type appears here (the advice is described from the agent
 * jar); the helper casts.
 */
public final class LettuceConnectAdvice {
  private LettuceConnectAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(
      @Advice.Argument(0) Object connection, @Advice.Argument(2) Object redisUri) {
    if (Argos.skip(RedisLettuceModule.MODULE_ID)) {
      return;
    }
    LettuceHelper.connected(connection, redisUri);
  }
}
