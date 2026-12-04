/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.rabbitmq;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code RabbitTemplate.doSend(Channel, exchange, routingKey, Message, mandatory,
 * CorrelationData)}, the publish of every send: at the entry the message gets the propagation
 * headers and the send's step opens in the thread's transaction ({@link
 * RabbitProducerHelper#start}); at the exit the step closes, failed when {@code doSend} threw
 * ({@link RabbitProducerHelper#end}). The step covers the hand-over to the channel, not a publisher
 * confirm, which arrives later on the connection's thread. The message, the channel and the
 * exception reach the template unchanged.
 */
public final class RabbitSendAdvice {
  private RabbitSendAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static long[] enter(
      @Advice.This Object template,
      @Advice.Argument(0) Object channel,
      @Advice.Argument(1) String exchange,
      @Advice.Argument(2) String routingKey,
      @Advice.Argument(3) Object message) {
    if (Argos.skip(RabbitModule.MODULE_ID)) {
      return null;
    }
    return RabbitProducerHelper.start(template, channel, exchange, routingKey, message);
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(@Advice.Enter long[] call, @Advice.Thrown Throwable error) {
    if (call == null) {
      return;
    }
    RabbitProducerHelper.end(call, error);
  }
}
