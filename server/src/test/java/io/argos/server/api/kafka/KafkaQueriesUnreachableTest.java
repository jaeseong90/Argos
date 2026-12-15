/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.runner.TargetHealth.ItemHealth;
import io.argos.server.integrations.spi.ItemStatus;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * When the brokers of a registered Kafka cluster are unknown (ADR-0011 C-341 (4)): the last poll
 * failed. The end-to-end check is KafkaCollectionIT T-SV-628 (the broker stops).
 */
@Tag("req:C-341")
class KafkaQueriesUnreachableTest {

  private static final Instant T0 = Instant.parse("2026-12-14T01:00:00Z");

  private static ItemHealth health(ItemStatus status, Instant lastRun, Instant lastOk) {
    return new ItemHealth(
        "kafka", status, null, null, null, Map.of(), lastRun, lastOk, 10, lastRun.plusSeconds(30));
  }

  @Test
  @DisplayName(
      "T-SV-747a the brokers are unknown after a failed poll (last run later than the last"
          + " success, or no success at all); known after a successful poll, also a critical one,"
          + " and before the first poll")
  void unreachable() {
    assertThat(KafkaQueries.unreachable(health(ItemStatus.OK, T0, T0))).isFalse();
    assertThat(KafkaQueries.unreachable(health(ItemStatus.CRITICAL, T0, T0)))
        .as("a successful poll that found a problem")
        .isFalse();
    assertThat(KafkaQueries.unreachable(health(ItemStatus.CRITICAL, T0.plusSeconds(30), T0)))
        .isTrue();
    assertThat(
            KafkaQueries.unreachable(
                new ItemHealth(
                    "kafka",
                    ItemStatus.CRITICAL,
                    "kafka_unreachable",
                    null,
                    null,
                    Map.of(),
                    T0,
                    null,
                    10,
                    T0.plusSeconds(30))))
        .as("never answered")
        .isTrue();
    assertThat(
            KafkaQueries.unreachable(
                new ItemHealth(
                    "kafka",
                    ItemStatus.UNKNOWN,
                    "pending",
                    null,
                    null,
                    Map.of(),
                    null,
                    null,
                    0,
                    T0)))
        .as("pending")
        .isFalse();
    assertThat(KafkaQueries.unreachable(null)).isFalse();
  }
}
