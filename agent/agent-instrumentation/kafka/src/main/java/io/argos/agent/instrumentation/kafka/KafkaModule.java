/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.kafka;

import static io.argos.agent.instrumentation.api.SafeMatchers.safeImplements;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.InstrumentationModule;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import io.argos.agent.instrumentation.api.TypeTransformer;
import io.argos.agent.instrumentation.api.Witness;
import java.util.Arrays;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Kafka (F-A16, ADR-0010 C-279 A (2), (3)):
 *
 * <ul>
 *   <li>Producer ({@code kafka-clients}): the {@code KafkaProducer(ProducerConfig, ...)}
 *       constructors keep the first bootstrap server ({@link KafkaProducerConstructorAdvice});
 *       {@code doSend(ProducerRecord, Callback)} records a {@code MESSAGE} outgoing-call step and
 *       statistic for {@code kafka://host:port} with the topic as its operation and puts {@code
 *       traceparent}/{@code tracestate} into the record headers ({@link KafkaSendAdvice}, {@link
 *       KafkaProducerHelper}).
 *   <li>Consumer (Spring Kafka): {@code onMessage(ConsumerRecord | List, ...)} of every {@code
 *       GenericMessageListener} class ({@code @KafkaListener} adapters, record and batch
 *       listeners): one invocation, one MESSAGE transaction {@code kafka:<topic>} that adopts the
 *       record's trace context ({@link KafkaListenerAdvice}, {@link KafkaConsumerHelper}). A plain
 *       {@code KafkaConsumer.poll()} loop has no invocation boundary and gets no transaction.
 * </ul>
 *
 * Library types appear only in the helpers; Spring Kafka types only in the matchers, by name.
 */
public final class KafkaModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.KAFKA;

  static final String KAFKA_PRODUCER = "org.apache.kafka.clients.producer.KafkaProducer";
  static final String PRODUCER_CONFIG = "org.apache.kafka.clients.producer.ProducerConfig";
  static final String PRODUCER_RECORD = "org.apache.kafka.clients.producer.ProducerRecord";
  static final String CONSUMER_RECORD = "org.apache.kafka.clients.consumer.ConsumerRecord";
  static final String GENERIC_MESSAGE_LISTENER =
      "org.springframework.kafka.listener.GenericMessageListener";

  @Override
  public String id() {
    return "kafka";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  /** A loader that sees kafka-clients (producer; Spring Kafka needs it too). */
  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(KAFKA_PRODUCER, CONSUMER_RECORD);
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Arrays.<TypeInstrumentation>asList(new Producer(), new Listeners());
  }

  @Override
  public List<String> helperClassNames() {
    return HelperClasses.of(KafkaModule.class, "KafkaProducerHelper", "KafkaConsumerHelper");
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {
      "org.apache.kafka:kafka-clients 3.1-4.2 (tested 3.1.2, 3.9.2, 4.2.2)",
      "org.springframework.kafka:spring-kafka 2.8-4.1 (tested 2.8.11, 3.3.16, 4.1.2)"
    };
  }

  /** {@code KafkaProducer(ProducerConfig, ...)}. */
  static ElementMatcher.Junction<MethodDescription> producerConstructor() {
    return isConstructor().and(takesArgument(0, named(PRODUCER_CONFIG)));
  }

  /** {@code doSend(ProducerRecord, Callback)}. */
  static ElementMatcher.Junction<MethodDescription> doSend() {
    return named("doSend").and(takesArguments(2)).and(takesArgument(0, named(PRODUCER_RECORD)));
  }

  /** {@code onMessage} of a listener class whose first parameter is a record or a list. */
  static ElementMatcher.Junction<MethodDescription> onMessage() {
    return named("onMessage")
        .and(not(isAbstract()))
        .and(not(isBridge()))
        .and(not(isStatic()))
        .and(
            takesArgument(0, named(CONSUMER_RECORD)).or(takesArgument(0, named("java.util.List"))));
  }

  /** Base with a readable name for the agent's debug output. */
  abstract static class Named implements TypeInstrumentation {
    private final String name;

    Named(String name) {
      this.name = name;
    }

    @Override
    public String toString() {
      return "kafka(" + name + ")";
    }
  }

  /** The producer. */
  static final class Producer extends Named {
    Producer() {
      super("KafkaProducer");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return named(KAFKA_PRODUCER);
    }

    @Override
    public void transform(TypeTransformer transformer) {
      // Inline isConstructor(): archTest A-7 sees that this advice is applied to constructors only.
      transformer.applyAdvice(
          isConstructor().and(takesArgument(0, named(PRODUCER_CONFIG))),
          KafkaProducerConstructorAdvice.class.getName());
      transformer.applyAdvice(doSend(), KafkaSendAdvice.class.getName());
    }
  }

  /** Spring Kafka listener classes. */
  static final class Listeners extends Named {
    Listeners() {
      super("GenericMessageListener.onMessage");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return not(isInterface()).and(safeImplements(named(GENERIC_MESSAGE_LISTENER)));
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(onMessage(), KafkaListenerAdvice.class.getName());
    }
  }
}
