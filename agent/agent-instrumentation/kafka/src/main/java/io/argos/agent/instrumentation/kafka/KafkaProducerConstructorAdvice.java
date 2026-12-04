/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.kafka;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the exit of the {@code KafkaProducer(ProducerConfig, ...)} constructors (every public
 * constructor delegates to one): the producer's outgoing-call host {@code kafka://<first bootstrap
 * server>} is attached to it ({@link KafkaProducerHelper#created}). Exit advice only (A-7) and
 * without {@code onThrowable}: a constructor that throws creates no producer. No Kafka type appears
 * here; the helper casts.
 */
public final class KafkaProducerConstructorAdvice {
  private KafkaProducerConstructorAdvice() {}

  @Advice.OnMethodExit(suppress = Throwable.class)
  public static void exit(@Advice.This Object producer, @Advice.Argument(0) Object config) {
    if (Argos.skip(KafkaModule.MODULE_ID)) {
      return;
    }
    KafkaProducerHelper.created(producer, config);
  }
}
