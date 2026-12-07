/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.metricstore.PointValidation.DropReason;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** T-SV-120e (ADR-0011 C-295 (2)): the checks of a point before its series is looked at. */
@Tag("req:C-290")
class PointValidationTest {

  private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

  private static MetricPoint point(String name, Map<String, String> labels, String unit, double v) {
    return new MetricPoint(7, name, labels, MetricKind.GAUGE, unit, NOW, v);
  }

  private static MetricPoint at(Instant ts) {
    return new MetricPoint(7, "x", Map.of(), MetricKind.GAUGE, null, ts, 1);
  }

  @Test
  @DisplayName(
      "T-SV-120e names, labels (reserved keys, length, control characters, count), units, values,"
          + " times and the zero entity are checked; a valid point passes")
  void rules() {
    assertThat(
            PointValidation.check(point("pg_connections", Map.of("database", "shop"), "1", 3), NOW))
        .isNull();
    assertThat(PointValidation.check(point("Bad-Name", Map.of(), null, 1), NOW))
        .isEqualTo(DropReason.INVALID_NAME);
    assertThat(PointValidation.check(point("x".repeat(129), Map.of(), null, 1), NOW))
        .isEqualTo(DropReason.INVALID_NAME);
    assertThat(PointValidation.check(point("x", Map.of("env", "prod"), null, 1), NOW))
        .as("a reserved key is an entity tag, never a label")
        .isEqualTo(DropReason.INVALID_LABEL);
    assertThat(PointValidation.check(point("x", Map.of("Bad", "v"), null, 1), NOW))
        .isEqualTo(DropReason.INVALID_LABEL);
    assertThat(PointValidation.check(point("x", Map.of("k", "a".repeat(257)), null, 1), NOW))
        .isEqualTo(DropReason.INVALID_LABEL);
    assertThat(PointValidation.check(point("x", Map.of("k", ""), null, 1), NOW))
        .isEqualTo(DropReason.INVALID_LABEL);
    assertThat(PointValidation.check(point("x", Map.of("k", "a\nb"), null, 1), NOW))
        .isEqualTo(DropReason.INVALID_LABEL);
    Map<String, String> many = new HashMap<>();
    for (int i = 0; i < 17; i++) {
      many.put("k" + i, "v");
    }
    assertThat(PointValidation.check(point("x", many, null, 1), NOW))
        .isEqualTo(DropReason.INVALID_LABEL);
    assertThat(PointValidation.check(point("x", Map.of(), "m s", 1), NOW))
        .isEqualTo(DropReason.INVALID_UNIT);
    assertThat(PointValidation.check(point("x", Map.of(), null, Double.NaN), NOW))
        .isEqualTo(DropReason.INVALID_VALUE);
    assertThat(PointValidation.check(point("x", Map.of(), null, Double.POSITIVE_INFINITY), NOW))
        .isEqualTo(DropReason.INVALID_VALUE);
    assertThat(PointValidation.check(at(NOW.minus(Duration.ofHours(25))), NOW))
        .isEqualTo(DropReason.INVALID_TIMESTAMP);
    assertThat(PointValidation.check(at(NOW.plus(Duration.ofMinutes(6))), NOW))
        .isEqualTo(DropReason.INVALID_TIMESTAMP);
    assertThat(PointValidation.check(at(NOW.minus(Duration.ofHours(23))), NOW)).isNull();
    assertThat(
            PointValidation.check(
                new MetricPoint(0, "x", Map.of(), MetricKind.GAUGE, null, NOW, 1), NOW))
        .isEqualTo(DropReason.UNKNOWN_ENTITY);
  }

  @Test
  @DisplayName("T-SV-120e series ids do not depend on label order and keep values apart")
  void seriesIds() {
    Map<String, String> ab = new HashMap<>();
    ab.put("a", "1");
    ab.put("b", "2");
    Map<String, String> ba = new java.util.LinkedHashMap<>();
    ba.put("b", "2");
    ba.put("a", "1");
    assertThat(MetricSeriesIds.of(1, "m", ab)).isEqualTo(MetricSeriesIds.of(1, "m", ba));
    assertThat(MetricSeriesIds.of(1, "m", Map.of("a", "1|b=2")))
        .isNotEqualTo(MetricSeriesIds.of(1, "m", ab));
    assertThat(MetricSeriesIds.of(1, "m", Map.of()))
        .isNotEqualTo(MetricSeriesIds.of(2, "m", Map.of()));
    assertThat(MetricSeriesIds.canonical(-1L, "m", Map.of("a", "x")))
        .isEqualTo("18446744073709551615|m|a=1:x");
  }
}
