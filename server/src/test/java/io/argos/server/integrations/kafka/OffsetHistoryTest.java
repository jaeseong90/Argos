/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** T-SV-619 (docs/27 section 3.2.3): the estimated time lag from the kept end offsets. */
@Tag("req:C-335")
class OffsetHistoryTest {

  private static final Instant T0 = Instant.parse("2026-12-13T09:00:00Z");

  @Test
  @DisplayName(
      "T-SV-619a a committed offset between two kept end offsets is interpolated; caught up is 0;"
          + " no samples is null")
  void interpolation() {
    OffsetHistory h = new OffsetHistory();
    assertThat(h.estimate(0, T0)).isNull();
    h.add(T0, 100);
    h.add(T0.plusSeconds(60), 160);
    h.add(T0.plusSeconds(120), 220);
    // Offset 130 was produced between 0 s (end 100) and 60 s (end 160): about 31 s.
    OffsetHistory.Estimate e = h.estimate(130, T0.plusSeconds(120));
    assertThat(e).isNotNull();
    assertThat(e.lowerBound()).isFalse();
    assertThat(e.seconds()).isCloseTo(120 - 31.0, within(0.5));
    assertThat(h.estimate(220, T0.plusSeconds(120)).seconds()).isZero();
    assertThat(h.estimate(500, T0.plusSeconds(120)).seconds()).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-619b a position older than every kept sample gives the age of the oldest sample as a"
          + " lower bound")
  void lowerBound() {
    OffsetHistory h = new OffsetHistory();
    h.add(T0, 1_000);
    h.add(T0.plusSeconds(30), 1_100);
    OffsetHistory.Estimate e = h.estimate(10, T0.plusSeconds(90));
    assertThat(e.lowerBound()).isTrue();
    assertThat(e.seconds()).isEqualTo(90.0);
  }

  @Test
  @DisplayName(
      "T-SV-619c the ring keeps 60 distinct end offsets (an unchanged end only moves its time),"
          + " and an end offset that goes back (topic recreated) clears it")
  void ring() {
    OffsetHistory h = new OffsetHistory();
    for (int i = 0; i < 100; i++) {
      h.add(T0.plusSeconds(30L * i), i * 10L);
    }
    assertThat(h.size()).isEqualTo(OffsetHistory.CAPACITY);
    assertThat(h.span(T0.plusSeconds(30L * 99))).isEqualTo(Duration.ofSeconds(30L * 59));
    h.add(T0.plusSeconds(30L * 100), 990);
    assertThat(h.size()).isEqualTo(OffsetHistory.CAPACITY);
    h.add(T0.plusSeconds(30L * 101), 5);
    assertThat(h.size()).isEqualTo(1);
    assertThat(h.newestEnd()).isEqualTo(5);
  }
}
