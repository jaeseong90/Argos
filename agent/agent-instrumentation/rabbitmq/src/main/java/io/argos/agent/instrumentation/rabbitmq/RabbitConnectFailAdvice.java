/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.rabbitmq;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code RabbitTemplate.send(exchange, routingKey, Message, CorrelationData)}, which
 * every {@code send} and {@code convertAndSend} reaches: the entry keeps the start time when the
 * thread runs a transaction ({@link RabbitProducerHelper#sendStart}); when the send throws because
 * no connection to the broker could be opened (a {@code ConnectException}, {@code
 * UnknownHostException}, {@code NoRouteToHostException} or connect timeout in the cause chain),
 * {@code doSend} never ran and the exit records one failed step of the connection factory's host
 * ({@link RabbitProducerHelper#sendFailed}). Any other outcome records nothing here: {@link
 * RabbitSendAdvice} recorded the publish. The exception reaches the application unchanged.
 */
public final class RabbitConnectFailAdvice {
  private RabbitConnectFailAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static long[] enter() {
    if (Argos.skip(RabbitModule.MODULE_ID)) {
      return null;
    }
    return RabbitProducerHelper.sendStart();
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(
      @Advice.Enter long[] start,
      @Advice.This Object template,
      @Advice.Argument(0) String exchange,
      @Advice.Argument(1) String routingKey,
      @Advice.Thrown Throwable error) {
    if (start == null) {
      return;
    }
    RabbitProducerHelper.sendFailed(template, exchange, routingKey, start, error);
  }
}
