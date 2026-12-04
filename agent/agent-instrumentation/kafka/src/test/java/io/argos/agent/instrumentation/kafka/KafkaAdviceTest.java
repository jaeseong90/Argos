/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.example.kafka.KafkaFixtures;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-081e~f (unit part, ADR-0010 C-279 A (2), (3)): a real {@code KafkaProducer} (kafka-clients
 * 3.1.2 in {@code test}, 4.2.2 in {@code testModern}) towards a port nobody listens on (a send
 * waits for metadata and fails), and real Spring Kafka listener interfaces (2.8.11, 4.1.2) called
 * as the container calls them, with the real tracer.
 */
@Tag("req:F-A16")
@Timeout(60)
class KafkaAdviceTest extends KafkaTestSupport {
  static final String INCOMING = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

  private static int port;
  private static Object producer;

  @BeforeEach
  void createProducer() throws IOException {
    if (producer == null) {
      try (ServerSocket free = new ServerSocket()) {
        free.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        port = free.getLocalPort();
      }
      producer = KafkaFixtures.producer("127.0.0.1:" + port, 300);
    }
    KafkaFixtures.seen = null;
    KafkaFixtures.INVOCATIONS.set(0);
  }

  @AfterAll
  static void closeProducer() {
    if (producer != null) {
      KafkaFixtures.close(producer);
    }
  }

  @Test
  @DisplayName(
      "T-AG-081e: a send is a MESSAGE external-call step on kafka://<first bootstrap server> with"
          + " the topic as operation; the record carries the transaction's traceparent; a metadata"
          + " timeout fails the step (TIMEOUT) and reaches the application unchanged")
  void producerStepAndHeaders() {
    TraceContext ctx = beginHttp("/orders");
    String[] result = KafkaFixtures.send(producer, "orders", null);
    Transaction tx = end(ctx);

    assertThat(result[2]).isEqualTo("org.apache.kafka.common.errors.TimeoutException");
    assertThat(result[0]).as("traceparent header").isNotNull();
    assertThat(result[0])
        .startsWith("00-" + String.format("%016x%016x", ctx.traceIdHi, ctx.traceIdLo) + "-");
    assertThat(result[1]).as("no tracestate without an argos-state host or incoming one").isNull();
    List<Integer> calls = stepsOf(tx, StepType.MESSAGE);
    assertThat(calls).hasSize(1);
    int seq = calls.get(0);
    assertThat(dictionary.text(tx.steps().nameId(seq))).isEqualTo("kafka://127.0.0.1:" + port);
    assertThat(tx.steps().detail(seq)).isEqualTo("orders");
    assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.TIMEOUT);
    assertThat(ctx.extCount).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-AG-081e: propagation.exclude-hosts sets no header; the application's own traceparent is"
          + " kept (propagation.preserve-incoming) and named in the step's operation")
  void propagationRules() {
    tracer.setPropagation(
        HttpSettings.propagation(
            AgentConfig.of(Collections.singletonMap("propagation.exclude-hosts", "127.0.0.1"))));
    TraceContext excluded = beginHttp("/excluded");
    String[] none = KafkaFixtures.send(producer, "orders", null);
    end(excluded);
    assertThat(none[0]).isNull();
    assertThat(none[1]).isNull();

    tracer.setPropagation(
        HttpSettings.propagation(AgentConfig.of(Collections.<String, String>emptyMap())));
    TraceContext ctx = beginHttp("/preserve");
    String[] kept = KafkaFixtures.send(producer, "orders", INCOMING);
    Transaction tx = end(ctx);
    assertThat(kept[0]).isEqualTo(INCOMING);
    int seq = stepsOf(tx, StepType.MESSAGE).get(0);
    assertThat(tx.steps().detail(seq)).isEqualTo("orders " + INCOMING);
  }

  @Test
  @DisplayName("T-AG-081e: outside a transaction a send records nothing and sets no header")
  void producerOutsideTransaction() {
    int before = ended.size();
    String[] result = KafkaFixtures.send(producer, "orders", null);
    assertThat(result[0]).isNull();
    assertThat(ended).hasSize(before);
  }

  @Test
  @DisplayName(
      "T-AG-081f: one record listener invocation is one MESSAGE transaction 'kafka:<topic>'"
          + " (fixed, status 0) that adopts the record's traceparent")
  void recordListener() {
    KafkaFixtures.record("payments", "v", INCOMING);

    TraceContext seen = KafkaFixtures.seen;
    assertThat(seen).isNotNull();
    assertThat(seen.kind).isEqualTo(Kind.MESSAGE);
    assertThat(seen.serviceName).isEqualTo("kafka:payments");
    assertThat(seen.serviceFixed).isTrue();
    assertThat(String.format("%016x%016x", seen.traceIdHi, seen.traceIdLo))
        .isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    assertThat(seen.parentSpanId).isEqualTo(Long.parseUnsignedLong("00f067aa0ba902b7", 16));
    assertThat(tracer.current()).as("ended and unbound").isNull();
    Transaction tx = endedOf(seen);
    assertThat(tx.context().status).isZero();
    assertThat(tx.context().error).isFalse();
  }

  @Test
  @DisplayName(
      "T-AG-081f: the @KafkaListener adapter shape (record, acknowledgment, consumer) and a chain"
          + " of delegating listeners are one transaction each")
  void adapterShapes() {
    KafkaFixtures.acknowledging("audit", null);
    assertThat(KafkaFixtures.seen.serviceName).isEqualTo("kafka:audit");
    int before = ended.size();
    KafkaFixtures.delegating("chain");
    assertThat(KafkaFixtures.INVOCATIONS.get()).isEqualTo(2);
    assertThat(ended).hasSize(before + 1);
    assertThat(ended.get(ended.size() - 1).context().serviceName).isEqualTo("kafka:chain");
  }

  @Test
  @DisplayName(
      "T-AG-081f: a batch listener invocation is one transaction for the whole batch, named"
          + " after the first record's topic and adopting its traceparent")
  void batchListener() {
    int before = ended.size();
    KafkaFixtures.batch("invoices", 5, INCOMING);
    assertThat(ended).hasSize(before + 1);
    TraceContext seen = KafkaFixtures.seen;
    assertThat(seen.serviceName).isEqualTo("kafka:invoices");
    assertThat(String.format("%016x%016x", seen.traceIdHi, seen.traceIdLo))
        .isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
  }

  @Test
  @DisplayName(
      "T-AG-081f: a listener exception marks the transaction as an error and reaches the"
          + " container unchanged; inside another transaction a listener adds nothing")
  void listenerErrorAndNesting() {
    Throwable thrown = catchThrowable(() -> KafkaFixtures.record("payments", "boom", null));
    assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage("listener failed");
    assertThat(endedOf(KafkaFixtures.seen).context().error).isTrue();

    TraceContext http = beginHttp("/inline");
    int before = ended.size();
    KafkaFixtures.record("payments", "v", null);
    assertThat(KafkaFixtures.seen).isSameAs(http);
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
