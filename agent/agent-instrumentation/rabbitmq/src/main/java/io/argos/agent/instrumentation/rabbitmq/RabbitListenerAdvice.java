/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.rabbitmq;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code onMessage(Message[, Channel])} and {@code onMessageBatch(List[, Channel])} of
 * every Spring AMQP listener class (an implementation of {@code MessageListener}: the adapters
 * behind {@code @RabbitListener}, {@code MessageListener} and {@code ChannelAwareMessageListener}
 * classes, batch listeners): one invocation is one MESSAGE transaction that adopts the message's
 * {@code traceparent} ({@link RabbitConsumerHelper#enter}); a listener that an adapter calls inside
 * it, or one called inside another transaction, adds nothing. The exception of the listener passes
 * unchanged.
 */
public final class RabbitListenerAdvice {
  private RabbitListenerAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static TraceContext enter(@Advice.Argument(0) Object data) {
    if (Argos.skip(RabbitModule.MODULE_ID)) {
      return null;
    }
    return RabbitConsumerHelper.enter(data);
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(@Advice.Enter TraceContext context, @Advice.Thrown Throwable error) {
    if (context == null) {
      return;
    }
    RabbitConsumerHelper.exit(context, error);
  }
}
