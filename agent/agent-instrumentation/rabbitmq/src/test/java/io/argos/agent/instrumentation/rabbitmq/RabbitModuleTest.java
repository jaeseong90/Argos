/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.rabbitmq;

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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-083l: RabbitModule identity, helpers, witness and the matchers on the real Spring AMQP class
 * files of the version under test (described with a type pool, nothing loaded), and the operation
 * and host texts.
 */
@Tag("req:F-A37")
class RabbitModuleTest {
  private final RabbitModule module = new RabbitModule();
  private final TypePool pool = TypePool.Default.of(getClass().getClassLoader());

  /** Installs the module before anything of the library can load (the advice tests check it). */
  @BeforeAll
  static void install() {
    RabbitTestSupport.installed();
  }

  @Test
  void identity() {
    assertThat(module.id()).isEqualTo("rabbitmq");
    assertThat(module.moduleId()).isEqualTo(ModuleIds.RABBITMQ);
    assertThat(module.helperClassNames())
        .containsExactly(
            RabbitModule.class.getPackage().getName() + ".RabbitProducerHelper",
            RabbitModule.class.getPackage().getName() + ".RabbitConsumerHelper");
    assertThat(HelperClasses.problems(module)).isEmpty();
    assertThat(module.libraryVersionRange()).hasSize(2);
  }

  @Test
  @DisplayName(
      "T-AG-083l witness: a loader that sees Spring AMQP and amqp-client, not an empty one")
  void witness() throws Exception {
    assertThat(module.witness().matches(getClass().getClassLoader())).isTrue();
    try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
      assertThat(module.witness().matches(empty)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "T-AG-083l matchers: RabbitTemplate doSend and send(exchange, routingKey, Message,"
          + " CorrelationData); onMessage/onMessageBatch of the listener adapters (not of the"
          + " interfaces, not of RabbitTemplate's reply listener)")
  void matchers() {
    List<TypeInstrumentation> rules = module.types();
    assertThat(rules).hasSize(2);
    TypeDescription template = pool.describe(RabbitModule.RABBIT_TEMPLATE).resolve();
    assertThat(rules.get(0).typeMatcher().matches(template)).isTrue();
    assertThat(matching(template, RabbitModule.doSend())).hasSize(1);
    assertThat(matching(template, RabbitModule.send())).hasSize(1);
    assertThat(rules.get(1).typeMatcher().matches(template)).isFalse();

    TypeDescription adapter =
        pool.describe(
                "org.springframework.amqp.rabbit.listener.adapter.MessagingMessageListenerAdapter")
            .resolve();
    TypeDescription batchAdapter =
        pool.describe(
                "org.springframework.amqp.rabbit.listener.adapter"
                    + ".BatchMessagingMessageListenerAdapter")
            .resolve();
    TypeDescription listener = pool.describe(RabbitModule.MESSAGE_LISTENER).resolve();
    assertThat(rules.get(1).typeMatcher().matches(adapter)).isTrue();
    assertThat(rules.get(1).typeMatcher().matches(batchAdapter)).isTrue();
    assertThat(rules.get(1).typeMatcher().matches(listener)).isFalse();
    assertThat(matching(adapter, RabbitModule.onMessage()))
        .isNotEmpty()
        .allMatch(d -> d.contains("org.springframework.amqp.core.Message"));
    assertThat(matching(batchAdapter, RabbitModule.onMessage()))
        .isNotEmpty()
        .anyMatch(d -> d.contains("onMessageBatch(java.util.List"));
  }

  @Test
  @DisplayName(
      "T-AG-083g texts: '<exchange>/<routing key>', '(default)' for the empty exchange, control"
          + " characters replaced, names cut at 255; the connection's host name without a lookup")
  void texts() throws Exception {
    assertThat(RabbitProducerHelper.operation("", "orders")).isEqualTo("(default)/orders");
    assertThat(RabbitProducerHelper.operation(null, null)).isEqualTo("(default)/");
    assertThat(RabbitProducerHelper.operation("ex\u0001", "k")).isEqualTo("ex?/k");
    StringBuilder name = new StringBuilder();
    for (int i = 0; i < 300; i++) {
      name.append('x');
    }
    assertThat(RabbitProducerHelper.operation(name.toString(), "k")).hasSize(255 + 2);
    assertThat(
            RabbitProducerHelper.hostName(
                java.net.InetAddress.getByAddress("mq.internal", new byte[] {10, 0, 0, 7})))
        .isEqualTo("mq.internal");
    assertThat(
            RabbitProducerHelper.hostName(
                java.net.InetAddress.getByAddress(new byte[] {10, 0, 0, 7})))
        .isEqualTo("10.0.0.7");
    assertThat(RabbitProducerHelper.connectFailure(new java.net.ConnectException("refused")))
        .isTrue();
    assertThat(
            RabbitProducerHelper.connectFailure(
                new IllegalStateException(
                    new java.net.SocketTimeoutException("connect timed out"))))
        .isTrue();
    assertThat(
            RabbitProducerHelper.connectFailure(
                new IllegalStateException(new java.io.IOException("closed"))))
        .isFalse();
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
