/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.SourceSelector;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The service side of the {@code metric_query} rules (ADR-0011 C-295 (3)): the cap of 200 rules,
 * the clone refusal, and the preview of a metric query over the generic metric store (one query as
 * the caller, firings per group, the store's refusals and failures).
 */
@Tag("req:C-292")
@Tag("req:F-S06")
class MetricQueryRulesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Instant NOW = Instant.parse("2026-12-07T10:00:30Z");

  private static JsonNode rule() {
    return JSON.readTree(
        "{\"name\":\"db status\",\"target\":{\"type\":\"metric\"},\"metric\":\"metric_query\","
            + "\"window\":\"5m\",\"for\":\"0s\",\"condition\":{\"operator\":\">=\",\"warn\":1,"
            + "\"critical\":2},\"query\":{\"name\":\"argos_integration_status\","
            + "\"time_aggregation\":\"last\",\"space_aggregation\":\"max\","
            + "\"group_by\":[\"db_instance\"]}}");
  }

  private static AlertRuleService service(AlertRuleRepository repo) {
    AlertEngine engine = mock(AlertEngine.class);
    when(engine.metricRuleStatus()).thenReturn(Map.of());
    return new AlertRuleService(repo, mock(TemplateService.class), engine);
  }

  @Test
  @DisplayName(
      "T-SV-137a the 201st metric query rule is refused with 400 limit_exceeded"
          + " (metric/max_metric_query_rules) and nothing is stored; a change of an existing rule"
          + " leaves itself out of the count")
  void ruleCap() {
    AlertRuleRepository repo = mock(AlertRuleRepository.class);
    when(repo.existingChannels(anyCollection())).thenReturn(Set.of());
    when(repo.countLiveByMetric(eq("metric_query"), isNull())).thenReturn(200);
    AlertRuleService s = service(repo);
    assertThatThrownBy(() -> s.create(rule(), UUID.randomUUID()))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e -> {
              ApiException a = (ApiException) e;
              assertThat(a.errorCode()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
              assertThat(a.details())
                  .extracting(ErrorBody.Detail::field, ErrorBody.Detail::reason)
                  .containsExactly(
                      org.assertj.core.groups.Tuple.tuple("metric", "max_metric_query_rules"));
            });
    verify(repo, never()).insert(any(), any());
    UUID id = UUID.randomUUID();
    when(repo.find(id))
        .thenReturn(
            java.util.Optional.of(
                new AlertRuleRepository.AlertRuleRow(
                    id, null, null, "db status", null, true, "{}", null, NOW, NOW, 1, null)));
    when(repo.countLiveByMetric("metric_query", id)).thenReturn(199);
    // The cap passes (the rule itself is not counted); the stub's update finds no row.
    assertThatThrownBy(() -> s.update(id, rule(), null))
        .isInstanceOf(ApiException.class)
        .satisfies(e -> assertThat(((ApiException) e).errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    verify(repo).update(any(), any());
    when(repo.find(id))
        .thenReturn(
            java.util.Optional.of(
                new AlertRuleRepository.AlertRuleRow(
                    id,
                    null,
                    null,
                    "db status",
                    null,
                    true,
                    io.argos.server.alert.rule.RuleCodec.toJsonText(
                        io.argos.server.alert.rule.RuleCodec.parse(rule())),
                    null,
                    NOW,
                    NOW,
                    1,
                    null)));
    assertThatThrownBy(() -> s.cloneRule(id, 1, null, null))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e ->
                assertThat(((ApiException) e).details())
                    .extracting(ErrorBody.Detail::reason)
                    .containsExactly("metric_query_rule"));
  }

  private static final class FakeStore implements MetricQueryService {
    final AtomicReference<MetricQuery> last = new AtomicReference<>();
    final AtomicReference<ArgosPrincipal> principal = new AtomicReference<>();
    volatile RuntimeException fail;

    @Override
    public MetricQueryResult query(MetricQuery query, ArgosPrincipal p) {
      last.set(query);
      principal.set(p);
      if (fail != null) {
        throw fail;
      }
      List<Instant> ts = new ArrayList<>();
      for (Instant t = query.from(); t.isBefore(query.to()); t = t.plus(query.step())) {
        ts.add(t);
      }
      int n = ts.size();
      List<Double> db1 = new ArrayList<>();
      List<Double> db2 = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        db1.add(i >= n - 3 ? 2.0 : 0.0);
        db2.add(i == 5 ? null : 0.0);
      }
      return new MetricQueryResult(
          query.name(),
          MetricKind.GAUGE,
          "1",
          query.step(),
          "1m",
          ts,
          List.of(
              new MetricQueryResult.Series(Map.of("db_instance", "postgresql://db1:5432"), db1),
              new MetricQueryResult.Series(Map.of("db_instance", "mysql://db2:3306"), db2)),
          false);
    }
  }

  @Test
  @DisplayName(
      "T-SV-133a the preview of a metric query rule: one query of the store as the caller, buckets"
          + " of at least days x 1440 / 300 minutes aggregated as the rule, firings per group with"
          + " the group, the groups' values worst first, the group count and the unit")
  void metricPreview() {
    FakeStore store = new FakeStore();
    RulePreviewService previews =
        new RulePreviewService(() -> null, Clock.fixed(NOW, ZoneOffset.UTC), () -> store);
    ArgosPrincipal caller = mock(ArgosPrincipal.class);
    RulePreviewService.Preview p = previews.preview(rule(), 1, caller);
    MetricQuery q = store.last.get();
    assertThat(store.principal.get()).isSameAs(caller);
    assertThat(q.name()).isEqualTo("argos_integration_status");
    assertThat(q.groupBy()).containsExactly("db_instance");
    assertThat(q.step()).isEqualTo(Duration.ofMinutes(5));
    assertThat(q.to()).isEqualTo(Instant.parse("2026-12-07T10:01:00Z"));
    assertThat(Duration.between(q.from(), q.to())).isEqualTo(Duration.ofDays(1));
    assertThat(p.groupCount()).isEqualTo(2);
    assertThat(p.groups()).hasSize(2);
    assertThat(p.groups().get(0).group()).containsEntry("db_instance", "postgresql://db1:5432");
    assertThat(p.groups().get(0).firings()).isEqualTo(1);
    assertThat(p.firings())
        .singleElement()
        .satisfies(
            f -> {
              assertThat(f.group()).containsEntry("db_instance", "postgresql://db1:5432");
              assertThat(f.peakValue()).isEqualTo(2.0);
              assertThat(Duration.between(f.start(), f.end())).isEqualTo(Duration.ofMinutes(15));
            });
    assertThat(p.unit()).isEqualTo("1");
    assertThat(p.values()).isEqualTo(p.groups().get(0).values());
    assertThat(p.groupsTruncated()).isFalse();
    assertThat(Arrays.asList(p.groups().get(1).values().toArray())).contains((Object) null);
  }

  @Test
  @DisplayName(
      "T-SV-133a the metric query preview asks only for steps the store accepts: the 7-day preview"
          + " of the rule editor uses 1h buckets (not 34 minutes), 2 days 15m, a 10-minute window"
          + " 15m, a window longer than a day 1d")
  void metricPreviewStepIsAcceptedByTheStore() {
    FakeStore store = new FakeStore();
    RulePreviewService previews =
        new RulePreviewService(() -> null, Clock.fixed(NOW, ZoneOffset.UTC), () -> store);
    previews.preview(rule(), 7, null);
    MetricQuery q = store.last.get();
    assertThat(q.step()).isEqualTo(Duration.ofHours(1));
    assertThat(Duration.between(q.from(), q.to())).isEqualTo(Duration.ofDays(7));
    assertThat(RulePreviewService.metricStep(2, 1)).isEqualTo(Duration.ofMinutes(5));
    assertThat(RulePreviewService.metricStep(1, 2)).isEqualTo(Duration.ofMinutes(15));
    assertThat(RulePreviewService.metricStep(10, 1)).isEqualTo(Duration.ofMinutes(15));
    assertThat(RulePreviewService.metricStep(2 * 1440, 1)).isEqualTo(Duration.ofDays(1));
    for (int days = 1; days <= RulePreviewService.MAX_DAYS; days++) {
      for (long window = 1; window <= 1440; window++) {
        Duration step = RulePreviewService.metricStep(window, days);
        assertThat(SourceSelector.STEPS).contains(step);
        assertThat(step.toMinutes()).isGreaterThanOrEqualTo(window);
        assertThat(days * 1440L / step.toMinutes())
            .isLessThanOrEqualTo(RulePreviewService.MAX_METRIC_POINTS);
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-133a a refused query answers 400 query/invalid_query, a store failure 503"
          + " storage_unavailable, no store 503")
  void metricPreviewErrors() {
    FakeStore store = new FakeStore();
    RulePreviewService previews =
        new RulePreviewService(() -> null, Clock.fixed(NOW, ZoneOffset.UTC), () -> store);
    store.fail = new IllegalArgumentException("At most 4 group-by keys");
    assertThatThrownBy(() -> previews.preview(rule(), 7, null))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e -> {
              ApiException a = (ApiException) e;
              assertThat(a.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
              assertThat(a.details()).extracting(ErrorBody.Detail::field).containsExactly("query");
            });
    store.fail = new IllegalStateException("down");
    assertThatThrownBy(() -> previews.preview(rule(), 7, null))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e ->
                assertThat(((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.STORAGE_UNAVAILABLE));
    RulePreviewService none =
        new RulePreviewService(() -> null, Clock.fixed(NOW, ZoneOffset.UTC), () -> null);
    assertThatThrownBy(() -> none.preview(rule(), 7, null))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e ->
                assertThat(((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.STORAGE_UNAVAILABLE));
  }
}
