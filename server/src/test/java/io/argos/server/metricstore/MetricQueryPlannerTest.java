/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.auth.AuthTestProperties;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.storage.query.TableLevel;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** T-SV-127 (ADR-0011 C-295 (2)): the limits and plans of a metric query. */
@Tag("req:C-290")
class MetricQueryPlannerTest {

  private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");
  private final QuerySources sources =
      new QuerySources(AuthTestProperties.defaults(), Clock.fixed(NOW, ZoneOffset.UTC));

  private static MetricQuery query(
      Map<String, List<String>> filters,
      Aggregation time,
      Aggregation space,
      List<String> groupBy,
      Instant from,
      Instant to,
      Duration step) {
    return new MetricQuery("pg_connections", filters, time, space, groupBy, from, to, step);
  }

  private static MetricQuery last(Duration range) {
    return query(
        Map.of(), Aggregation.AVG, Aggregation.AVG, List.of(), NOW.minus(range), NOW, null);
  }

  private static void fails(ThrowingCallable call, ErrorCode code, String field, String reason) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            MetricQueryException.class,
            e -> {
              assertThat(e.code()).isEqualTo(code);
              assertThat(e.field()).isEqualTo(field);
              assertThat(e.reason()).isEqualTo(reason);
            });
  }

  @Test
  @DisplayName(
      "T-SV-127a the query limits answer 400 with a field and reason: 20 filter keys, 32 values,"
          + " 4 group-by keys, key format, count in time and last in space, the name format")
  void limits() {
    Map<String, List<String>> keys = new HashMap<>();
    for (int i = 0; i < 21; i++) {
      keys.put("k" + i, List.of("v"));
    }
    fails(
        () ->
            MetricQueryPlanner.validate(
                query(
                    keys,
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.LIMIT_EXCEEDED,
        "filters",
        "too_many_keys");
    List<String> values = java.util.Collections.nCopies(33, "v");
    fails(
        () ->
            MetricQueryPlanner.validate(
                query(
                    Map.of("db", values),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.LIMIT_EXCEEDED,
        "filters.db",
        "too_many_values");
    fails(
        () ->
            MetricQueryPlanner.validate(
                query(
                    Map.of("Bad", List.of("v")),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.INVALID_REQUEST,
        "filters",
        "invalid_key");
    fails(
        () ->
            MetricQueryPlanner.validate(
                query(
                    Map.of("db", List.of()),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.INVALID_REQUEST,
        "filters.db",
        "empty");
    fails(
        () ->
            MetricQueryPlanner.validate(
                query(
                    Map.of(),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of("a", "b", "c", "d", "e"),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.LIMIT_EXCEEDED,
        "group_by",
        "too_many");
    fails(
        () ->
            MetricQueryPlanner.validate(
                query(
                    Map.of(),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of("a", "a"),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.INVALID_REQUEST,
        "group_by",
        "duplicate");
    fails(
        () ->
            MetricQueryPlanner.validate(
                query(
                    Map.of(),
                    Aggregation.COUNT,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.INVALID_REQUEST,
        "time_aggregation",
        "unsupported");
    fails(
        () ->
            MetricQueryPlanner.validate(
                query(
                    Map.of(),
                    Aggregation.AVG,
                    Aggregation.LAST,
                    List.of(),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.INVALID_REQUEST,
        "space_aggregation",
        "unsupported");
    fails(
        () ->
            MetricQueryPlanner.validate(
                new MetricQuery(
                    "Bad Name",
                    Map.of(),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minusSeconds(60),
                    NOW,
                    null)),
        ErrorCode.INVALID_REQUEST,
        "name",
        "invalid");
    MetricQuery counterMax =
        query(
            Map.of(), Aggregation.MAX, Aggregation.SUM, List.of(), NOW.minusSeconds(60), NOW, null);
    fails(
        () -> MetricQueryPlanner.checkKind(counterMax, MetricKind.COUNTER),
        ErrorCode.INVALID_REQUEST,
        "time_aggregation",
        "gauge_only");
    MetricQueryPlanner.checkKind(counterMax, MetricKind.GAUGE);
  }

  @Test
  @DisplayName(
      "T-SV-127b the source follows the range (raw up to 6 h, 1m up to 7 d, 1h beyond) and the"
          + " automatic step keeps at most 300 steps on the source's grid")
  void plans() {
    SourcePlan hour =
        MetricQueryPlanner.plan(last(Duration.ofHours(1)), sources, sources.metrics(), null);
    assertThat(hour.level()).isEqualTo(TableLevel.RAW);
    assertThat(hour.step()).isEqualTo(Duration.ofSeconds(30));
    assertThat(hour.buckets()).isLessThanOrEqualTo(300);
    SourcePlan day =
        MetricQueryPlanner.plan(last(Duration.ofDays(1)), sources, sources.metrics(), null);
    assertThat(day.level()).isEqualTo(TableLevel.MINUTE);
    assertThat(day.step()).isEqualTo(Duration.ofMinutes(5));
    SourcePlan month =
        MetricQueryPlanner.plan(last(Duration.ofDays(30)), sources, sources.metrics(), null);
    assertThat(month.level()).isEqualTo(TableLevel.HOUR);
    assertThat(month.step()).isEqualTo(Duration.ofHours(3));
    SourcePlan year =
        MetricQueryPlanner.plan(last(Duration.ofDays(365)), sources, sources.metrics(), null);
    assertThat(year.step()).isEqualTo(Duration.ofDays(1));
    assertThat(MetricQueryPlanner.maxSeries(hour)).isEqualTo(500);
  }

  @Test
  @DisplayName(
      "T-SV-127c range and step errors: to before from, longer than 366 days, wholly outside the"
          + " retention, a step outside the list or finer than the source; 720 steps keep 263"
          + " series")
  void rangeAndStep() {
    fails(
        () ->
            MetricQueryPlanner.plan(
                query(Map.of(), Aggregation.AVG, Aggregation.AVG, List.of(), NOW, NOW, null),
                sources,
                sources.metrics(),
                null),
        ErrorCode.RANGE_INVALID,
        "to",
        "before_from");
    fails(
        () -> MetricQueryPlanner.plan(last(Duration.ofDays(367)), sources, sources.metrics(), null),
        ErrorCode.RANGE_INVALID,
        "to",
        "too_long");
    fails(
        () ->
            MetricQueryPlanner.plan(
                query(
                    Map.of(),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minus(Duration.ofDays(400)),
                    NOW.minus(Duration.ofDays(370)),
                    null),
                sources,
                sources.metrics(),
                null),
        ErrorCode.RANGE_INVALID,
        "from",
        "outside_retention");
    fails(
        () ->
            MetricQueryPlanner.plan(
                query(
                    Map.of(),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minus(Duration.ofHours(1)),
                    NOW,
                    Duration.ofSeconds(7)),
                sources,
                sources.metrics(),
                null),
        ErrorCode.INVALID_REQUEST,
        "step",
        "unsupported_value");
    fails(
        () ->
            MetricQueryPlanner.plan(
                query(
                    Map.of(),
                    Aggregation.AVG,
                    Aggregation.AVG,
                    List.of(),
                    NOW.minus(Duration.ofDays(30)),
                    NOW,
                    Duration.ofSeconds(10)),
                sources,
                sources.metrics(),
                null),
        ErrorCode.INVALID_REQUEST,
        "step",
        "finer_than_source");
    SourcePlan fine =
        MetricQueryPlanner.plan(
            query(
                Map.of(),
                Aggregation.AVG,
                Aggregation.AVG,
                List.of(),
                NOW.minus(Duration.ofHours(2)),
                NOW,
                Duration.ofSeconds(10)),
            sources,
            sources.metrics(),
            null);
    assertThat(fine.buckets()).isEqualTo(720);
    assertThat(MetricQueryPlanner.maxSeries(fine)).isEqualTo(263);
  }
}
