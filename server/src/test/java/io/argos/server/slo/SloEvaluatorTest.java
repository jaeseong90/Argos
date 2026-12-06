/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.metric.MetricRequest;
import io.argos.server.alert.metric.MetricValue;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import io.argos.server.storage.postgres.slo.SloRepository;
import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryResult;
import io.argos.server.storage.query.QueryRow;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * The batch evaluation of {@link SloEvaluator} and the alert metrics of {@link SloMetricProvider}
 * over stubbed rollup rows (the queries themselves run against ClickHouse in {@code SloApiIT}).
 */
@Tag("req:C-285")
class SloEvaluatorTest {

  private static final Instant NOW = Instant.parse("2026-12-06T10:37:42Z");
  private static final int APP = 7;
  private static final long SERVICE = 0x8000_0000_0000_0001L;

  private final QueryExecutor executor = mock(QueryExecutor.class);
  private final SloRepository repository = mock(SloRepository.class);
  private final SloEvaluator evaluator =
      new SloEvaluator(repository, executor, Clock.fixed(NOW, ZoneOffset.UTC));

  static SloRow row(
      long id, Long serviceId, String sli, String threshold, String target, int days) {
    Instant t = Instant.parse("2026-12-01T00:00:00Z");
    return new SloRow(
        id,
        "slo-" + id,
        null,
        APP,
        "shop",
        "prod",
        serviceId,
        null,
        sli,
        threshold,
        new BigDecimal(target),
        days,
        null,
        null,
        null,
        null,
        t,
        t);
  }

  /** A row of slos/minutes or slos/hours: every window gets {@code base} scaled by its index. */
  private static QueryRow rollupRow(
      long app, long svc, boolean service, Map<String, long[]> windows) {
    Map<String, Object> m = new HashMap<>();
    m.put("app_id", app);
    m.put("svc", svc);
    m.put("is_service", service ? 1L : 0L);
    windows.forEach(
        (suffix, v) -> {
          m.put("c_" + suffix, v[0]);
          m.put("e_" + suffix, v[1]);
          m.put("s_" + suffix, v[2]);
          m.put("t_" + suffix, v[3]);
        });
    return new QueryRow() {
      @Override
      public List<String> columns() {
        return List.copyOf(m.keySet());
      }

      @Override
      public Object get(String column) {
        return m.get(column);
      }
    };
  }

  private static QueryResult result(QueryRow... rows) {
    return new QueryResult("q", List.of(), List.of(), List.of(rows));
  }

  private void stub(QueryRow minutes, QueryRow hours) {
    when(executor.query(eq("slos/minutes"), any(QueryParams.class), any(QueryOptions.class)))
        .thenReturn(minutes == null ? result() : result(minutes));
    when(executor.query(eq("slos/hours"), any(QueryParams.class), any(QueryOptions.class)))
        .thenReturn(hours == null ? result() : result(hours));
  }

  @Test
  @DisplayName(
      "T-SV-100 one batch of two statements for every SLO; the window is the whole hours of its"
          + " length plus the current hour from the minute rollup; burn windows from the minute"
          + " sums; time bounds on the minute and hour grid")
  void batch() {
    Map<String, long[]> minuteWindows = new HashMap<>();
    // c, e, s, t per window.
    minuteWindows.put("m5", new long[] {100, 10, 90, 5});
    minuteWindows.put("m30", new long[] {600, 12, 550, 30});
    minuteWindows.put("h1", new long[] {1_200, 14, 1_100, 60});
    minuteWindows.put("h2", new long[] {2_400, 16, 2_200, 120});
    minuteWindows.put("h6", new long[] {7_200, 18, 6_600, 360});
    minuteWindows.put("h24", new long[] {28_800, 20, 26_400, 1_440});
    minuteWindows.put("cur", new long[] {760, 13, 700, 40});
    Map<String, long[]> hourWindows = new HashMap<>();
    hourWindows.put("d7", new long[] {200_000, 100, 190_000, 8_000});
    hourWindows.put("d28", new long[] {800_000, 300, 760_000, 32_000});
    hourWindows.put("d30", new long[] {860_000, 320, 817_000, 34_000});
    stub(rollupRow(APP, 0, false, minuteWindows), rollupRow(APP, 0, false, hourWindows));
    SloRow availability = row(1, null, "availability", null, "99.90", 28);
    SloRow latency = row(2, null, "latency", "apdex_t", "99.00", 7);

    Map<Long, SloStatus> out = evaluator.evaluate(List.of(availability, latency), NOW);

    SloStatus a = out.get(1L);
    assertThat(a.total()).isEqualTo(800_760);
    assertThat(a.bad()).isEqualTo(313);
    assertThat(a.sli()).isCloseTo(1 - 313.0 / 800_760, within(1e-12));
    assertThat(a.remaining()).isCloseTo(1 - 313 / (0.001 * 800_760), within(1e-9));
    assertThat(a.burnRate(BurnWindow.M5)).isCloseTo(0.1 / 0.001, within(1e-6));
    assertThat(a.burnRate(BurnWindow.H1)).isCloseTo((14.0 / 1_200) / 0.001, within(1e-6));
    assertThat(a.burnTotal(BurnWindow.H6)).isEqualTo(7_200);
    assertThat(a.windowFrom()).isEqualTo(Instant.parse("2026-11-08T10:00:00Z"));
    assertThat(a.windowTo()).isEqualTo(Instant.parse("2026-12-06T10:38:00Z"));
    assertThat(a.state())
        .as("61% left, but the 1-hour burn rate is above 1")
        .isEqualTo(SloMath.State.AT_RISK);

    SloStatus l = out.get(2L);
    assertThat(l.total()).isEqualTo(200_760);
    assertThat(l.good()).as("satisfied of 7 days + current hour").isEqualTo(190_700);
    assertThat(l.burnRate(BurnWindow.M5)).isCloseTo((10.0 / 100) / 0.01, within(1e-9));

    ArgumentCaptor<QueryParams> minuteParams = ArgumentCaptor.forClass(QueryParams.class);
    verify(executor, times(1))
        .query(eq("slos/minutes"), minuteParams.capture(), any(QueryOptions.class));
    Map<String, Object> m = minuteParams.getValue().asMap();
    assertThat(m.get("to")).isEqualTo("2026-12-06 10:38:00");
    assertThat(m.get("from")).isEqualTo("2026-12-05 10:38:00");
    assertThat(m.get("f_m5")).isEqualTo("2026-12-06 10:33:00");
    assertThat(m.get("f_h6")).isEqualTo("2026-12-06 04:38:00");
    assertThat(m.get("hour_now")).isEqualTo("2026-12-06 10:00:00");
    assertThat(m.get("apps").toString()).isEqualTo("[7]");
    assertThat(m.get("services").toString())
        .as("no service SLO: a key that matches nothing")
        .isEqualTo("[0]");
    ArgumentCaptor<QueryParams> hourParams = ArgumentCaptor.forClass(QueryParams.class);
    verify(executor, times(1))
        .query(eq("slos/hours"), hourParams.capture(), any(QueryOptions.class));
    Map<String, Object> h = hourParams.getValue().asMap();
    assertThat(h.get("to")).isEqualTo("2026-12-06 10:00:00");
    assertThat(h.get("from")).isEqualTo("2026-11-06 10:00:00");
    assertThat(h.get("f_d7")).isEqualTo("2026-11-29 10:00:00");
  }

  @Test
  @DisplayName(
      "T-SV-100 a service SLO reads its own row (not the application's); no row at all is no"
          + " data, never 100%")
  void serviceAndNoData() {
    Map<String, long[]> serviceWindows = new HashMap<>();
    serviceWindows.put("h1", new long[] {50, 5, 40, 5});
    serviceWindows.put("cur", new long[] {50, 5, 40, 5});
    stub(rollupRow(APP, SERVICE, true, serviceWindows), null);
    SloRow service = row(3, SERVICE, "latency", "apdex_4t", "99.00", 30);
    SloRow app = row(4, null, "availability", null, "99.00", 30);

    Map<Long, SloStatus> out = evaluator.evaluate(List.of(service, app), NOW);

    assertThat(out.get(3L).total()).isEqualTo(50);
    assertThat(out.get(3L).bad()).isEqualTo(5);
    assertThat(out.get(4L).total()).isZero();
    assertThat(out.get(4L).sli()).isNull();
    assertThat(out.get(4L).remaining()).isNull();
    assertThat(out.get(4L).burnRate(BurnWindow.H1)).isNull();
    assertThat(out.get(4L).state()).isEqualTo(SloMath.State.NO_DATA);
  }

  @Test
  @DisplayName(
      "T-SV-102 slo_burn_rate is min(long, short) over 1h/5m, 6h/30m or 24h/2h with the long"
          + " window's requests as samples; slo_budget_remaining is the window's remaining budget;"
          + " unknown, stale or other windows are unavailable, no request is no data")
  void alertMetrics() {
    Map<String, long[]> minuteWindows = new HashMap<>();
    minuteWindows.put("m5", new long[] {100, 20, 0, 0});
    minuteWindows.put("m30", new long[] {600, 6, 0, 0});
    minuteWindows.put("h1", new long[] {1_000, 30, 0, 0});
    minuteWindows.put("h6", new long[] {6_000, 30, 0, 0});
    minuteWindows.put("cur", new long[] {1_000, 30, 0, 0});
    stub(rollupRow(APP, 0, false, minuteWindows), null);
    when(repository.list(null, SloEvaluator.MAX_SLOS))
        .thenReturn(List.of(row(5, null, "availability", null, "99.90", 7)));
    assertThat(evaluator.refreshAll()).isEqualTo(1);
    SloMetricProvider provider = new SloMetricProvider(evaluator);

    MetricValue fast = provider.read(request(AlertMetric.SLO_BURN_RATE, "5", Duration.ofHours(1)));
    // 1 h: 3% bad = 30; 5 min: 20% = 200 → min 30.
    assertThat(fast.value()).isCloseTo(30.0, within(1e-6));
    assertThat(fast.samples()).isEqualTo(1_000);
    MetricValue slow = provider.read(request(AlertMetric.SLO_BURN_RATE, "5", Duration.ofHours(6)));
    // 6 h: 0.5% = 5; 30 min: 1% = 10 → min 5.
    assertThat(slow.value()).isCloseTo(5.0, within(1e-6));
    MetricValue day = provider.read(request(AlertMetric.SLO_BURN_RATE, "5", Duration.ofHours(24)));
    assertThat(day.status())
        .as("no request in 24 h (h24 row empty)")
        .isEqualTo(MetricValue.Status.NO_DATA);
    assertThat(
            provider.read(request(AlertMetric.SLO_BURN_RATE, "5", Duration.ofMinutes(30))).status())
        .isEqualTo(MetricValue.Status.UNAVAILABLE);
    MetricValue budget =
        provider.read(request(AlertMetric.SLO_BUDGET_REMAINING, "5", Duration.ofMinutes(1)));
    assertThat(budget.value()).isCloseTo(1 - 30 / (0.001 * 1_000), within(1e-9));
    assertThat(
            provider.read(request(AlertMetric.SLO_BURN_RATE, "99", Duration.ofHours(1))).status())
        .as("unknown SLO")
        .isEqualTo(MetricValue.Status.UNAVAILABLE);
    MetricRequest stale =
        new MetricRequest(
            AlertMetric.SLO_BURN_RATE,
            APP,
            RuleSpec.Kind.HTTP,
            TargetType.SLO,
            "5",
            Duration.ofHours(1),
            NOW.plus(Duration.ofMinutes(6)).toEpochMilli(),
            Set.of());
    assertThat(provider.read(stale).status()).isEqualTo(MetricValue.Status.UNAVAILABLE);
  }

  @Test
  @DisplayName(
      "T-SV-100 a missing SLO is computed on demand and kept; a failing storage keeps the previous"
          + " snapshot and leaves new SLOs without a status")
  void onDemandAndFailure() {
    stub(null, null);
    SloRow r = row(6, null, "availability", null, "99.90", 7);
    assertThat(evaluator.statuses(List.of(r))).containsKey(6L);
    assertThat(evaluator.status(6)).isNotNull();
    when(executor.query(eq("slos/minutes"), any(QueryParams.class), any(QueryOptions.class)))
        .thenThrow(new IllegalStateException("down"));
    when(repository.list(null, SloEvaluator.MAX_SLOS)).thenReturn(List.of(r));
    assertThat(evaluator.refreshAll()).isEqualTo(-1);
    assertThat(evaluator.status(6)).as("previous snapshot kept").isNotNull();
    SloRow fresh = row(7, null, "availability", null, "99.90", 7);
    assertThat(evaluator.statuses(new ArrayList<>(List.of(r, fresh)))).containsOnlyKeys(6L);
  }

  private static MetricRequest request(AlertMetric metric, String sloId, Duration window) {
    return new MetricRequest(
        metric,
        APP,
        RuleSpec.Kind.HTTP,
        TargetType.SLO,
        sloId,
        window,
        NOW.toEpochMilli(),
        Set.of());
  }
}
