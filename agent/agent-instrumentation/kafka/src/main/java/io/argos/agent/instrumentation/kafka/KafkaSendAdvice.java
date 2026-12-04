/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.kafka;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code KafkaProducer.doSend(ProducerRecord, Callback)}, which every {@code send}
 * calls after the producer interceptors: at the entry the record gets the propagation headers and
 * the send's step opens in the thread's transaction ({@link KafkaProducerHelper#start}); at the
 * exit the step closes with the returned future (an already failed one, which {@code doSend}
 * returns for a metadata timeout, fails the step) or the exception ({@link
 * KafkaProducerHelper#end}). The step covers the hand-over to the producer, not the broker's
 * acknowledgement. The future, the callback and the exception reach the application unchanged.
 */
public final class KafkaSendAdvice {
  private KafkaSendAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static long[] enter(@Advice.This Object producer, @Advice.Argument(0) Object record) {
    if (Argos.skip(KafkaModule.MODULE_ID)) {
      return null;
    }
    return KafkaProducerHelper.start(producer, record);
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(
      @Advice.Enter long[] call, @Advice.Return Object future, @Advice.Thrown Throwable error) {
    if (call == null) {
      return;
    }
    KafkaProducerHelper.end(call, future, error);
  }
}
