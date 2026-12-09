/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.query.SourceSelector;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricQuery;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The availability figures of a device and an interface (docs/24 section 12.2) query the metric
 * store with a step it accepts. The window itself (7 or 30 days) is not a supported step, and a
 * query that passed it failed and showed the 7-day and 30-day figures empty.
 */
class NetworkAvailabilityQueryTest {

  @ParameterizedTest(name = "window {0} h")
  @ValueSource(longs = {24, 24 * 7, 24 * 30})
  @DisplayName(
      "T-SV-328k availability queries leave the step to the metric store for 24 h, 7 d and 30 d")
  void stepIsAutomaticOrSupported(long hours) {
    Instant to = Instant.parse("2026-12-10T00:00:00Z");
    Instant from = to.minus(Duration.ofHours(hours));
    MetricQuery q =
        NetworkQueries.availabilityQuery(
            "snmp_device_down", Map.of("device", List.of("core-1")), from, to);

    assertThat(q.step() == null || SourceSelector.STEPS.contains(q.step()))
        .as("step %s must be automatic or one of %s", q.step(), SourceSelector.STEPS)
        .isTrue();
    assertThat(q.from()).isEqualTo(from);
    assertThat(q.to()).isEqualTo(to);
    assertThat(q.timeAggregation()).isEqualTo(Aggregation.AVG);
    assertThat(q.spaceAggregation()).isEqualTo(Aggregation.AVG);
  }
}
