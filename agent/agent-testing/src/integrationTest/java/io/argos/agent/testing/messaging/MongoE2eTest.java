/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.export.TransactionRecord;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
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
 * T-AG-083m~n (ADR-0010 C-281 (1), F-A37): shop-messaging with the release agent jar, Spring Data
 * MongoDB on the sync driver 5.5.2 against a MongoDB container pinned by digest (development only,
 * 512 MiB). One run of the first {@code shop-messaging} combination of {@code -Pagent.e2e} (none in
 * the default matrix: skipped with the reason).
 */
@Tag("req:F-A37")
@Timeout(value = 8, unit = TimeUnit.MINUTES)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MongoE2eTest {
  /** mongo:8.0.17 (server SSPL-1.0, dev-only tool row), index digest of 2026-12-04. */
  static final String MONGO_IMAGE =
      "mongo:8.0.17@sha256:9814652e33f0cf8b9fddea8b46dfc9d8e19b130dcfdd7b510ca58bb0d40c8b71";

  /** The customer value of shop-messaging's {@code ?seed=true} (MessagingController). */
  static final String SENTINEL = "ARGOS_SEED_MONGO_c281";

  private GenericContainer<?> mongo;
  private MessagingRun run;
  private String mongoHost;

  @BeforeAll
  void start() throws Exception {
    String combo = MessagingRun.combo();
    Assumptions.assumeTrue(
        combo != null,
        "no shop-messaging combination in -Pagent.e2e (the default matrix has none), e.g."
            + " -Pagent.e2e=shop-messaging@21");
    Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Docker is not available: the MongoDB suite needs a MongoDB container");
    mongo =
        MessagingRun.limited(
            new GenericContainer<>(DockerImageName.parse(MONGO_IMAGE))
                .withExposedPorts(27017)
                .withCommand("--wiredTigerCacheSizeGB", "0.25")
                .waitingFor(
                    Wait.forLogMessage(".*Waiting for connections.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3))));
    mongo.start();
    String address = mongo.getHost() + ":" + mongo.getMappedPort(27017);
    mongoHost = "mongodb://" + address;
    run =
        MessagingRun.start(
            "mongo", combo, Map.of("SAMPLE_MONGO_URI", "mongodb://" + address + "/shop"));
    System.out.println("[c281-mongo] " + combo + ": port " + run.app.port() + ", " + mongoHost);
  }

  @AfterAll
  void stop() {
    try {
      if (run != null) {
        run.close();
      }
    } finally {
      if (mongo != null) {
        mongo.stop();
      }
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-AG-083m: Spring Data MongoDB commands (insert, count, find) are external-call steps and"
          + " statistics of mongodb://host:port with the operation '<command> <collection>'")
  void commands() throws Exception {
    run.call("GET", "/api/mongo/orders", 200);
    run.printTransformed("mongodb");
    TransactionRecord tx =
        run.awaitOne(t -> "/api/mongo/orders".equals(t.path()) && "HTTP".equals(t.kind()));
    List<TransactionRecord.StepRecord> calls =
        tx.steps("HTTP").stream().filter(s -> mongoHost.equals(s.name())).toList();
    System.out.println("[c281-mongo] steps " + calls);
    assertThat(calls).as("mongodb steps of %s", tx.steps()).hasSizeGreaterThanOrEqualTo(3);
    assertThat(calls)
        .extracting(TransactionRecord.StepRecord::detail)
        .contains("insert orders", "aggregate orders", "find orders");
    assertThat(calls).noneMatch(TransactionRecord.StepRecord::error);
    assertThat(run.awaitExtHost(mongoHost)).contains(mongoHost);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-AG-083n: a document value and a filter value (sentinel) reach MongoDB but nothing the"
          + " collector received, nor the agent log")
  void noValues() throws Exception {
    run.call("GET", "/api/mongo/orders?seed=true", 200);
    run.awaitAtLeast(t -> "/api/mongo/orders".equals(t.path()) && "HTTP".equals(t.kind()), 2);
    String received = run.receivedText();
    assertThat(received).as("what the collector received").isNotEmpty();
    assertThat(received.contains(SENTINEL))
        .as("%s in what the collector received", SENTINEL)
        .isFalse();
    assertThat(run.app.agentLog().contains(SENTINEL)).as("%s in the agent log", SENTINEL).isFalse();
  }
}
