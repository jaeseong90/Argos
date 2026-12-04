/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * KafkaModule: identity, helpers, witness and the matchers on the real kafka-clients and Spring
 * Kafka class files (described with a type pool, nothing loaded), and the bootstrap address parser.
 */
class KafkaModuleTest {
  private final KafkaModule module = new KafkaModule();
  private final TypePool pool = TypePool.Default.of(getClass().getClassLoader());

  @Test
  void identity() {
    assertThat(module.id()).isEqualTo("kafka");
    assertThat(module.moduleId()).isEqualTo(ModuleIds.KAFKA);
    assertThat(module.helperClassNames())
        .containsExactly(KafkaProducerHelper.class.getName(), KafkaConsumerHelper.class.getName());
    assertThat(HelperClasses.problems(module)).isEmpty();
    assertThat(module.libraryVersionRange()).hasSize(2);
  }

  @Test
  @DisplayName("witness: a loader that sees kafka-clients, not an empty one")
  void witness() throws Exception {
    assertThat(module.witness().matches(getClass().getClassLoader())).isTrue();
    try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
      assertThat(module.witness().matches(empty)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "matchers: the KafkaProducer(ProducerConfig, ...) constructors and doSend; onMessage of"
          + " Spring Kafka's listener adapters (record and batch, not bridges, not the interfaces)")
  void matchers() {
    List<TypeInstrumentation> rules = module.types();
    assertThat(rules).hasSize(2);
    TypeDescription producer = pool.describe(KafkaModule.KAFKA_PRODUCER).resolve();
    assertThat(rules.get(0).typeMatcher().matches(producer)).isTrue();
    assertThat(count(producer, KafkaModule.producerConstructor())).isGreaterThanOrEqualTo(1);
    assertThat(count(producer, KafkaModule.doSend())).isEqualTo(1);

    TypeDescription recordAdapter =
        pool.describe(
                "org.springframework.kafka.listener.adapter.RecordMessagingMessageListenerAdapter")
            .resolve();
    TypeDescription batchAdapter =
        pool.describe(
                "org.springframework.kafka.listener.adapter.BatchMessagingMessageListenerAdapter")
            .resolve();
    TypeDescription listenerInterface =
        pool.describe("org.springframework.kafka.listener.MessageListener").resolve();
    assertThat(rules.get(1).typeMatcher().matches(recordAdapter)).isTrue();
    assertThat(rules.get(1).typeMatcher().matches(batchAdapter)).isTrue();
    assertThat(rules.get(1).typeMatcher().matches(listenerInterface)).isFalse();
    List<String> recordMethods = matching(recordAdapter, KafkaModule.onMessage());
    assertThat(recordMethods).isNotEmpty();
    assertThat(recordMethods).allMatch(d -> d.contains("ConsumerRecord"));
    assertThat(matching(batchAdapter, KafkaModule.onMessage()))
        .isNotEmpty()
        .allMatch(d -> d.contains("java.util.List"));
  }

  @Test
  @DisplayName(
      "bootstrap address: host:port, [v6]:port and a listener prefix; nothing without a port")
  void address() {
    assertThat(KafkaProducerHelper.address("broker-1:9092")).containsExactly("broker-1", "9092");
    assertThat(KafkaProducerHelper.address(" [::1]:19092 ")).containsExactly("::1", "19092");
    assertThat(KafkaProducerHelper.address("SASL_SSL://kafka.internal:9093"))
        .containsExactly("kafka.internal", "9093");
    assertThat(KafkaProducerHelper.address("broker-1")).isNull();
    assertThat(KafkaProducerHelper.address("broker-1:x")).isNull();
    assertThat(KafkaProducerHelper.address(null)).isNull();
  }

  private static int count(TypeDescription type, ElementMatcher<MethodDescription> matcher) {
    return matching(type, matcher).size();
  }

  private static List<String> matching(
      TypeDescription type, ElementMatcher<MethodDescription> matcher) {
    List<String> out = new ArrayList<String>();
    for (MethodDescription m : type.getDeclaredMethods()) {
      if (matcher.matches(m)) {
        out.add(m.toString());
      }
    }
    return out;
  }
}
