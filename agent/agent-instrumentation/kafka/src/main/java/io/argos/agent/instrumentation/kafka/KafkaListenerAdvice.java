/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.kafka;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code onMessage} of every Spring Kafka listener class (an implementation of {@code
 * GenericMessageListener}: the adapters behind {@code @KafkaListener}, record and batch listeners)
 * whose first parameter is a {@code ConsumerRecord} or a {@code List} of them: one invocation is
 * one MESSAGE transaction that adopts the record's {@code traceparent} ({@link
 * KafkaConsumerHelper#enter}); a listener that the container's adapters call inside it, or one
 * called inside another transaction, adds nothing. The exception of the listener passes unchanged.
 */
public final class KafkaListenerAdvice {
  private KafkaListenerAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static TraceContext enter(@Advice.Argument(0) Object data) {
    if (Argos.skip(KafkaModule.MODULE_ID)) {
      return null;
    }
    return KafkaConsumerHelper.enter(data);
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(@Advice.Enter TraceContext context, @Advice.Thrown Throwable error) {
    if (context == null) {
      return;
    }
    KafkaConsumerHelper.exit(context, error);
  }
}
