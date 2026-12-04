/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.export.TransactionRecord;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * T-AG-083o~q (ADR-0010 C-281 (2), F-A37): shop-messaging with the release agent jar, Spring AMQP
 * 3.2.12 against a RabbitMQ container pinned by digest (development only, 512 MiB). One run of the
 * first {@code shop-messaging} combination of {@code -Pagent.e2e} (none in the default matrix:
 * skipped with the reason).
 */
@Tag("req:F-A37")
@Timeout(value = 8, unit = TimeUnit.MINUTES)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RabbitE2eTest {
  /** rabbitmq:4.1.7-alpine (server MPL-2.0, dev-only tool row), index digest of 2026-12-04. */
  static final String RABBIT_IMAGE =
      "rabbitmq:4.1.7-alpine"
          + "@sha256:c8e32371895304c4fd8d2a42a50b04f932677ef5bd42db184a893eae2a4a53d4";

  private GenericContainer<?> rabbit;
  private MessagingRun run;
  private String amqpHost;

  @BeforeAll
  void start() throws Exception {
    String combo = MessagingRun.combo();
    Assumptions.assumeTrue(
        combo != null,
        "no shop-messaging combination in -Pagent.e2e (the default matrix has none), e.g."
            + " -Pagent.e2e=shop-messaging@21");
    Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Docker is not available: the RabbitMQ suite needs a RabbitMQ container");
    rabbit =
        MessagingRun.limited(
            new GenericContainer<>(DockerImageName.parse(RABBIT_IMAGE))
                .withExposedPorts(5672)
                .waitingFor(
                    Wait.forLogMessage(".*Server startup complete.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3))));
    rabbit.start();
    amqpHost = "amqp://" + rabbit.getHost() + ":" + rabbit.getMappedPort(5672);
    run =
        MessagingRun.start(
            "rabbit",
            combo,
            Map.of(
                "SAMPLE_RABBIT_HOST", rabbit.getHost(),
                "SAMPLE_RABBIT_PORT", String.valueOf(rabbit.getMappedPort(5672)),
                "SAMPLE_RABBIT_LISTENERS", "true"));
    System.out.println("[c281-rabbit] " + combo + ": port " + run.app.port() + ", " + amqpHost);
  }

  @AfterAll
  void stop() {
    try {
      if (run != null) {
        run.close();
      }
    } finally {
      if (rabbit != null) {
        rabbit.stop();
      }
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-AG-083o: a RabbitTemplate send is a MESSAGE step of amqp://host:port (operation"
          + " '(default)/shop.orders') and the @RabbitListener invocation is a MESSAGE transaction"
          + " 'rabbitmq:shop.orders' in the same trace, child of the sending transaction")
  void producerToConsumer() throws Exception {
    run.call("POST", "/api/rabbit/send?routingKey=shop.orders", 200);
    run.printTransformed("amqp");
    TransactionRecord producer =
        run.awaitOne(t -> "/api/rabbit/send".equals(t.path()) && "HTTP".equals(t.kind()));
    List<TransactionRecord.StepRecord> sends =
        producer.steps("MESSAGE").stream().filter(s -> amqpHost.equals(s.name())).toList();
    assertThat(sends).as("send steps of %s", producer.steps()).hasSize(1);
    assertThat(sends.get(0).detail()).isEqualTo("(default)/shop.orders");
    assertThat(sends.get(0).error()).isFalse();

    TransactionRecord consumer =
        run.awaitOne(t -> "MESSAGE".equals(t.kind()) && "rabbitmq:shop.orders".equals(t.service()));
    System.out.println(
        "[c281-rabbit] producer " + producer.traceId() + " consumer " + consumer.traceId());
    assertThat(consumer.traceId()).isEqualTo(producer.traceId());
    assertThat(consumer.field("incoming_trace")).isEqualTo(true);
    assertThat(consumer.field("parent_span_id")).isEqualTo(producer.field("span_id"));
    assertThat(consumer.error()).isFalse();
    assertThat(run.awaitExtHost(amqpHost)).contains(amqpHost);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-AG-083p: a send through the direct exchange 'shop.events' with the routing key 'audit'"
          + " reaches the plain MessageListener of 'shop.audit': operation 'shop.events/audit',"
          + " consumer transaction 'rabbitmq:shop.audit' in the same trace")
  void exchangeToPlainListener() throws Exception {
    run.call("POST", "/api/rabbit/send?exchange=shop.events&routingKey=audit", 200);
    TransactionRecord producer =
        run.awaitOne(
            t ->
                "/api/rabbit/send".equals(t.path())
                    && t.steps("MESSAGE").stream()
                        .anyMatch(s -> "shop.events/audit".equals(s.detail())));
    TransactionRecord consumer =
        run.awaitOne(t -> "MESSAGE".equals(t.kind()) && "rabbitmq:shop.audit".equals(t.service()));
    assertThat(consumer.traceId()).isEqualTo(producer.traceId());
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-AG-083q: a batch listener invocation is one MESSAGE transaction"
          + " 'rabbitmq:shop.orders.batch' for the whole batch")
  void batch() throws Exception {
    run.call("POST", "/api/rabbit/send?routingKey=shop.orders.batch&count=5", 200);
    long invocations = 0;
    long messages = 0;
    long deadline = System.nanoTime() + MessagingRun.WAIT.toNanos();
    String received = "";
    Pattern pattern =
        Pattern.compile(
            "\"rabbitmq-batch:shop.orders.batch\"\\s*:\\s*\\{\"messages\"\\s*:\\s*(\\d+),"
                + "\"invocations\"\\s*:\\s*(\\d+)");
    while (messages < 5 && System.nanoTime() < deadline) {
      received = run.call("GET", "/api/received", 200).body();
      Matcher m = pattern.matcher(received);
      if (m.find()) {
        messages = Long.parseLong(m.group(1));
        invocations = Long.parseLong(m.group(2));
      }
      Thread.sleep(250);
    }
    System.out.println("[c281-rabbit-batch] " + received);
    assertThat(messages).as("messages the batch listener received: %s", received).isEqualTo(5);
    List<TransactionRecord> all =
        run.awaitAtLeast(t -> "rabbitmq:shop.orders.batch".equals(t.service()), (int) invocations);
    assertThat(all).as("one transaction per batch invocation").hasSize((int) invocations);
    assertThat(all).allMatch(t -> "MESSAGE".equals(t.kind()));
  }
}
