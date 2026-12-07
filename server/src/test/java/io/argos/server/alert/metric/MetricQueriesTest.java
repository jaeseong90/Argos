/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.rule.RuleSpec.MetricQuerySpec;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The pure parts of a {@code metric_query} evaluation (ADR-0011 C-295 (3)): the query of one
 * evaluation, the reduction of a group's steps over the window, unit keys and display text.
 */
@Tag("req:C-292")
class MetricQueriesTest {

  private static final MetricQuerySpec SPEC =
      new MetricQuerySpec(
          "argos_integration_status",
          Map.of("env", List.of("prod")),
          Aggregation.LAST,
          Aggregation.MAX,
          List.of("db_instance", "env"));

  @Test
  @DisplayName(
      "T-SV-131 the query of one evaluation: the rule window before now, the rule's aggregations"
          + " and group-by, automatic step")
  void request() {
    long now = Instant.parse("2026-12-07T10:00:00Z").toEpochMilli();
    MetricQuery q = MetricQueries.request(SPEC, Duration.ofMinutes(5), now);
    assertThat(q.name()).isEqualTo("argos_integration_status");
    assertThat(q.from()).isEqualTo(Instant.parse("2026-12-07T09:55:00Z"));
    assertThat(q.to()).isEqualTo(Instant.parse("2026-12-07T10:00:00Z"));
    assertThat(q.step()).isNull();
    assertThat(q.timeAggregation()).isEqualTo(Aggregation.LAST);
    assertThat(q.spaceAggregation()).isEqualTo(Aggregation.MAX);
    assertThat(q.groupBy()).containsExactly("db_instance", "env");
    assertThat(q.filters()).containsEntry("env", List.of("prod"));
  }

  @Test
  @DisplayName(
      "T-SV-131 a group's value over the window: avg of the steps with a value, min, max, sum, the"
          + " last step with a value, count of steps; null when no step has a value")
  void reduce() {
    List<Double> v = Arrays.asList(1.0, null, 4.0, 3.0, null);
    assertThat(MetricQueries.reduce(v, Aggregation.AVG)).isCloseTo(8.0 / 3, within());
    assertThat(MetricQueries.reduce(v, Aggregation.MIN)).isEqualTo(1.0);
    assertThat(MetricQueries.reduce(v, Aggregation.MAX)).isEqualTo(4.0);
    assertThat(MetricQueries.reduce(v, Aggregation.SUM)).isEqualTo(8.0);
    assertThat(MetricQueries.reduce(v, Aggregation.LAST)).isEqualTo(3.0);
    assertThat(MetricQueries.reduce(v, Aggregation.COUNT)).isEqualTo(3.0);
    assertThat(MetricQueries.reduce(Arrays.asList(null, null), Aggregation.AVG)).isNull();
    assertThat(MetricQueries.reduce(List.of(), Aggregation.LAST)).isNull();
    assertThat(MetricQueries.reduce(Arrays.asList(Double.NaN, 2.0), Aggregation.AVG))
        .isEqualTo(2.0);
  }

  private static org.assertj.core.data.Offset<Double> within() {
    return org.assertj.core.data.Offset.offset(1e-9);
  }

  @Test
  @DisplayName(
      "T-SV-131 the groups of a result in the result's order (worst first), their values in the"
          + " rule's group-by order, a group without a step value has no value")
  void groups() {
    MetricQueryResult r =
        new MetricQueryResult(
            "argos_integration_status",
            MetricKind.GAUGE,
            "1",
            Duration.ofSeconds(15),
            "raw",
            List.of(Instant.EPOCH, Instant.EPOCH.plusSeconds(15)),
            List.of(
                new MetricQueryResult.Series(
                    Map.of("env", "prod", "db_instance", "postgresql://db1:5432"),
                    Arrays.asList(1.0, 2.0)),
                new MetricQueryResult.Series(
                    Map.of("env", "prod", "db_instance", "mysql://db2:3306"),
                    Arrays.asList(null, null))),
            false);
    List<MetricQueries.Group> g = MetricQueries.groups(r, SPEC);
    assertThat(g).hasSize(2);
    assertThat(g.get(0).group().keySet()).containsExactly("db_instance", "env");
    assertThat(g.get(0).value()).isEqualTo(2.0);
    assertThat(g.get(1).value()).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-131 unit keys: 'query' without group-by; 'group:' and 16 hex digits otherwise, the"
          + " same for the same values in any order, different for other values, at most 64"
          + " characters whatever the values")
  void unitKeys() {
    assertThat(MetricQueries.unitKey(Map.of())).isEqualTo("query");
    Map<String, String> a = new LinkedHashMap<>();
    a.put("db_instance", "postgresql://db1:5432");
    a.put("env", "prod");
    Map<String, String> b = new LinkedHashMap<>();
    b.put("env", "prod");
    b.put("db_instance", "postgresql://db1:5432");
    String key = MetricQueries.unitKey(a);
    assertThat(key).matches("group:[0-9a-f]{16}");
    assertThat(MetricQueries.unitKey(b)).isEqualTo(key);
    assertThat(MetricQueries.unitKey(Map.of("db_instance", "postgresql://db2:5432")))
        .isNotEqualTo(key);
    // A key=value boundary inside a value does not collide with another split.
    assertThat(MetricQueries.unitKey(Map.of("a", "b=c")))
        .isNotEqualTo(MetricQueries.unitKey(Map.of("a=b", "c")));
    assertThat(MetricQueries.unitKey(Map.of("k", "x".repeat(256)))).hasSizeLessThanOrEqualTo(64);
    assertThat(MetricQueries.isUnitKey("query")).isTrue();
    assertThat(MetricQueries.isUnitKey(key)).isTrue();
    assertThat(MetricQueries.isUnitKey("instance:7")).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-131 display text: key=value pairs in group-by order, at most 256 characters; the"
          + " metric name without group-by; values formatted with the metric's unit")
  void textAndFormat() {
    Map<String, String> g = new LinkedHashMap<>();
    g.put("db_instance", "postgresql://db1:5432");
    g.put("env", "prod");
    assertThat(MetricQueries.text(g, "m")).isEqualTo("db_instance=postgresql://db1:5432, env=prod");
    assertThat(MetricQueries.text(Map.of(), "argos_integration_status"))
        .isEqualTo("argos_integration_status");
    assertThat(MetricQueries.text(Map.of("k", "x".repeat(400)), "m")).hasSize(256);
    assertThat(MetricQueries.format(2.0, "1")).isEqualTo("2");
    assertThat(MetricQueries.format(12.5, "ms")).isEqualTo("12.5 ms");
    assertThat(MetricQueries.format(93.0, "percent")).isEqualTo("93%");
    assertThat(MetricQueries.format(1234.56, "bytes")).isEqualTo("1234.6 bytes");
    assertThat(MetricQueries.format(null, "ms")).isNull();
  }
}
