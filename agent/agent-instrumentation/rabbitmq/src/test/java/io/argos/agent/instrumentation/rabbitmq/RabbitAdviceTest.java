/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.rabbitmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.example.rabbitmq.RabbitFixtures;
import io.argos.agent.bootstrap.FailureKind;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.config.HttpSettings;
import io.argos.agent.core.trace.Transaction;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-083g~k (unit part, ADR-0010 C-281 (2)): a real {@code RabbitTemplate} (spring-rabbit 2.4.17
 * in {@code test}, 4.1.2 in {@code testModern}) publishing through a channel of the tests or
 * failing to connect to a port nobody listens on, and real Spring AMQP listener interfaces called
 * as the container calls them, with the real tracer.
 */
@Tag("req:F-A37")
@Timeout(60)
class RabbitAdviceTest extends RabbitTestSupport {
  static final String INCOMING = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

  @BeforeEach
  void reset() {
    RabbitFixtures.seen = null;
    RabbitFixtures.INVOCATIONS.set(0);
    tracer.setPropagation(
        HttpSettings.propagation(AgentConfig.of(Collections.<String, String>emptyMap())));
  }

  @Test
  @DisplayName(
      "T-AG-083g: a RabbitTemplate send is a MESSAGE external-call step of amqp://<broker host>:port"
          + " with the operation '<exchange>/<routing key>' ('(default)' for the default exchange);"
          + " the message carries the transaction's traceparent")
  void sendStepAndHeaders() throws Exception {
    Object template = RabbitFixtures.fakeTemplate("broker.internal", 5671);
    TraceContext ctx = beginHttp("/orders");
    String[] defaultExchange = RabbitFixtures.send(template, "", "shop.orders", null);
    String[] named = RabbitFixtures.send(template, "shop.events", "audit", null);
    Transaction tx = end(ctx);

    assertThat(defaultExchange[2]).isEqualTo("ok");
    assertThat(defaultExchange[0])
        .startsWith("00-" + String.format("%016x%016x", ctx.traceIdHi, ctx.traceIdLo) + "-");
    assertThat(defaultExchange[1]).as("no tracestate without an argos-state host").isNull();
    assertThat(named[0])
        .startsWith("00-" + String.format("%016x%016x", ctx.traceIdHi, ctx.traceIdLo) + "-");
    List<Integer> sends = stepsOf(tx, StepType.MESSAGE);
    assertThat(sends).hasSize(2);
    assertThat(dictionary.text(tx.steps().nameId(sends.get(0))))
        .isEqualTo("amqp://broker.internal:5671");
    assertThat(tx.steps().detail(sends.get(0))).isEqualTo("(default)/shop.orders");
    assertThat(tx.steps().detail(sends.get(1))).isEqualTo("shop.events/audit");
    assertThat(tx.steps().failure(sends.get(0))).isEqualTo(FailureKind.NONE);
    assertThat(ctx.extCount).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-AG-083g: the template's default exchange and routing key name a send that names none")
  void templateDefaults() throws Exception {
    Object template = RabbitFixtures.fakeTemplate("broker.internal", 5672);
    TraceContext ctx = beginHttp("/defaults");
    RabbitFixtures.sendDefaults(template, "shop.events", "created");
    Transaction tx = end(ctx);
    List<Integer> sends = stepsOf(tx, StepType.MESSAGE);
    assertThat(sends).hasSize(1);
    assertThat(tx.steps().detail(sends.get(0))).isEqualTo("shop.events/created");
  }

  @Test
  @DisplayName(
      "T-AG-083h: propagation.exclude-hosts sets no header; the application's own traceparent is"
          + " kept (propagation.preserve-incoming) and named in the step's operation")
  void propagationRules() throws Exception {
    Object template = RabbitFixtures.fakeTemplate("broker.internal", 5672);
    tracer.setPropagation(
        HttpSettings.propagation(
            AgentConfig.of(
                Collections.singletonMap("propagation.exclude-hosts", "broker.internal"))));
    TraceContext excluded = beginHttp("/excluded");
    String[] none = RabbitFixtures.send(template, "", "q", null);
    end(excluded);
    assertThat(none[0]).isNull();
    assertThat(none[1]).isNull();

    tracer.setPropagation(
        HttpSettings.propagation(AgentConfig.of(Collections.<String, String>emptyMap())));
    TraceContext ctx = beginHttp("/preserve");
    String[] kept = RabbitFixtures.send(template, "", "q", INCOMING);
    Transaction tx = end(ctx);
    assertThat(kept[0]).isEqualTo(INCOMING);
    int seq = stepsOf(tx, StepType.MESSAGE).get(0);
    assertThat(tx.steps().detail(seq)).isEqualTo("(default)/q " + INCOMING);
  }

  @Test
  @DisplayName(
      "T-AG-083i: a send that cannot connect to the broker is one failed step of the connection"
          + " factory's host, CONNECT_FAIL; the exception reaches the application unchanged")
  void connectFailure() throws IOException {
    int closed;
    try (ServerSocket free = new ServerSocket()) {
      free.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      closed = free.getLocalPort();
    }
    Object template = RabbitFixtures.refusedTemplate(closed);
    try {
      TraceContext ctx = beginHttp("/down");
      String[] result = RabbitFixtures.send(template, "", "shop.orders", null);
      Transaction tx = end(ctx);
      assertThat(result[2]).isEqualTo("org.springframework.amqp.AmqpConnectException");
      List<Integer> sends = stepsOf(tx, StepType.MESSAGE);
      assertThat(sends).hasSize(1);
      int seq = sends.get(0);
      assertThat(dictionary.text(tx.steps().nameId(seq))).isEqualTo("amqp://127.0.0.1:" + closed);
      assertThat(tx.steps().detail(seq)).isEqualTo("(default)/shop.orders");
      assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.CONNECT_FAIL);
      assertThat(ctx.extCount).isEqualTo(1);
    } finally {
      RabbitFixtures.destroy(template);
    }
  }

  @Test
  @DisplayName("T-AG-083g: outside a transaction a send records nothing and sets no header")
  void sendOutsideTransaction() throws Exception {
    Object template = RabbitFixtures.fakeTemplate("broker.internal", 5672);
    int before = ended.size();
    String[] result = RabbitFixtures.send(template, "", "q", null);
    assertThat(result[2]).isEqualTo("ok");
    assertThat(result[0]).isNull();
    assertThat(ended).hasSize(before);
  }

  @Test
  @DisplayName(
      "T-AG-083j: one listener invocation (MessageListener, ChannelAwareMessageListener) is one"
          + " MESSAGE transaction 'rabbitmq:<queue>' (fixed, status 0) that adopts the message's"
          + " traceparent")
  void listeners() throws Exception {
    RabbitFixtures.plain("shop.orders", "v", INCOMING);
    TraceContext seen = RabbitFixtures.seen;
    assertThat(seen).isNotNull();
    assertThat(seen.kind).isEqualTo(Kind.MESSAGE);
    assertThat(seen.serviceName).isEqualTo("rabbitmq:shop.orders");
    assertThat(seen.serviceFixed).isTrue();
    assertThat(String.format("%016x%016x", seen.traceIdHi, seen.traceIdLo))
        .isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    assertThat(seen.parentSpanId).isEqualTo(Long.parseUnsignedLong("00f067aa0ba902b7", 16));
    assertThat(tracer.current()).as("ended and unbound").isNull();
    Transaction tx = endedOf(seen);
    assertThat(tx.context().status).isZero();
    assertThat(tx.context().error).isFalse();

    RabbitFixtures.channelAware("shop.audit", null);
    assertThat(RabbitFixtures.seen.serviceName).isEqualTo("rabbitmq:shop.audit");
    int before = ended.size();
    RabbitFixtures.delegating("chain");
    assertThat(ended).hasSize(before + 1);
  }

  @Test
  @DisplayName(
      "T-AG-083k: a batch listener invocation is one transaction for the whole batch, named"
          + " after the first message's queue and adopting its traceparent")
  void batchListener() {
    int before = ended.size();
    RabbitFixtures.batch("shop.batch", 5, INCOMING);
    assertThat(ended).hasSize(before + 1);
    TraceContext seen = RabbitFixtures.seen;
    assertThat(seen.serviceName).isEqualTo("rabbitmq:shop.batch");
    assertThat(String.format("%016x%016x", seen.traceIdHi, seen.traceIdLo))
        .isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
  }

  @Test
  @DisplayName(
      "T-AG-083j: a listener exception marks the transaction as an error and reaches the"
          + " container unchanged; inside another transaction a listener adds nothing")
  void listenerErrorAndNesting() {
    Throwable thrown = catchThrowable(() -> RabbitFixtures.plain("shop.orders", "boom", null));
    assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage("listener failed");
    assertThat(endedOf(RabbitFixtures.seen).context().error).isTrue();

    TraceContext http = beginHttp("/inline");
    int before = ended.size();
    RabbitFixtures.plain("shop.orders", "v", null);
    assertThat(RabbitFixtures.seen).isSameAs(http);
    end(http);
    assertThat(ended).hasSize(before + 1);
  }

  private Transaction endedOf(TraceContext ctx) {
    synchronized (ended) {
      for (Transaction tx : ended) {
        if (tx.context() == ctx) {
          return tx;
        }
      }
    }
    throw new AssertionError("not ended: " + ctx.txId);
  }
}
