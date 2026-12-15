/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static io.argos.server.testing.hostagent.HostPipelineRequests.custom;
import static io.argos.server.testing.hostagent.HostPipelineRequests.gauge;
import static io.argos.server.testing.hostagent.HostPipelineRequests.number;
import static io.argos.server.testing.hostagent.OtlpRequests.attr;
import static io.argos.server.testing.hostagent.OtlpRequests.nanos;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricTags;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.AggregationTemporality;
import io.argos.server.otlp.proto.metrics.v1.Histogram;
import io.argos.server.otlp.proto.metrics.v1.HistogramDataPoint;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.Sum;
import io.argos.server.otlp.proto.metrics.v1.Summary;
import io.argos.server.otlp.proto.metrics.v1.SummaryDataPoint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The host agent's local custom metrics (docs/27 section 3.3.12, ADR-0011 C-343 (3)). */
@Tag("req:C-343")
class CustomMetricsTest {

  private static final Instant START = Instant.parse("2026-12-14T07:00:00Z");
  private static final Instant T0 = Instant.parse("2026-12-14T08:00:00Z");
  private static final Instant T1 = T0.plusSeconds(30);
  private static final Map<String, String> APP = Map.of("service.name", "billing");

  private static Metric sum(String name, boolean delta, boolean monotonic, double... v) {
    Sum.Builder s =
        Sum.newBuilder()
            .setIsMonotonic(monotonic)
            .setAggregationTemporality(
                delta
                    ? AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA
                    : AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE);
    for (double x : v) {
      s.addDataPoints(number(START, T0, x, attr("queue", "high")));
    }
    return Metric.newBuilder().setName(name).setSum(s).build();
  }

  private static Metric histogram(Instant at, long count, double sum, double max) {
    HistogramDataPoint.Builder p =
        HistogramDataPoint.newBuilder()
            .setStartTimeUnixNano(nanos(START))
            .setTimeUnixNano(nanos(at))
            .setCount(count)
            .setSum(sum)
            .addAttributes(attr("route", "/pay"));
    if (max >= 0) {
      p.setMax(max);
    }
    return Metric.newBuilder()
        .setName("http.server.duration")
        .setUnit("ms")
        .setHistogram(
            Histogram.newBuilder()
                .setAggregationTemporality(
                    AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                .addDataPoints(p))
        .build();
  }

  private static MetricPoint only(List<MetricPoint> points, String name) {
    List<MetricPoint> m = points.stream().filter(p -> p.name().equals(name)).toList();
    assertThat(m).as(name).hasSize(1);
    return m.get(0);
  }

  @Test
  @DisplayName(
      "T-SV-806: names become custom_<sanitised>, label keys are sanitised (reserved entity tags"
          + " as tag_<key>, a leading digit with _), service.name becomes service_name; a point"
          + " with more than 10 labels or a value over 128 characters is dropped and counted")
  void namesAndLabels() {
    assertThat(CustomMetrics.name("jobs.queue.depth")).isEqualTo("custom_jobs_queue_depth");
    assertThat(CustomMetrics.name("Orders-Created/Total")).isEqualTo("custom_orders_created_total");
    assertThat(CustomMetrics.name("...")).isNull();
    assertThat(CustomMetrics.name("x".repeat(300)))
        .hasSize(CustomMetrics.PREFIX.length() + CustomMetrics.MAX_NAME_PART);
    assertThat(CustomMetrics.name("x".repeat(300)) + "_count").matches(MetricTags.NAME.pattern());
    assertThat(CustomMetrics.key("host")).isEqualTo("tag_host");
    assertThat(CustomMetrics.key("env")).isEqualTo("tag_env");
    assertThat(CustomMetrics.key("service_name")).isEqualTo("tag_service_name");
    assertThat(CustomMetrics.key("2xx")).isEqualTo("_2xx");
    assertThat(CustomMetrics.key("Http.Route")).isEqualTo("http_route");
    assertThat(CustomMetrics.key("---")).isNull();

    CustomMetrics c = new CustomMetrics();
    List<KeyValue> eleven = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      eleven.add(attr("k" + i, "v"));
    }
    Metric wide = gauge("wide", number(T0, T0, 1, eleven.toArray(KeyValue[]::new)));
    Metric fine =
        gauge(
            "ok",
            number(
                T0,
                T0,
                2,
                attr("host", "h1"),
                attr("Http.Route", "/pay"),
                attr("note", "x".repeat(128))));
    Metric longValue = gauge("long", number(T0, T0, 3, attr("note", "x".repeat(129))));
    CustomMetrics.Result r =
        c.convert(7, List.of(custom("web-1", APP, List.of(wide, fine, longValue))), T1);
    // service_name + 10 attributes = 11 labels
    assertThat(r.dropped())
        .isEqualTo(Map.of(CustomMetrics.TOO_MANY_LABELS, 1, CustomMetrics.VALUE_TOO_LONG, 1));
    MetricPoint ok = only(r.points(), "custom_ok");
    assertThat(ok.labels())
        .isEqualTo(
            Map.of(
                "service_name", "billing",
                "tag_host", "h1",
                "http_route", "/pay",
                "note", "x".repeat(128)));
    assertThat(ok.entityId()).isEqualTo(7);
    for (String k : ok.labels().keySet()) {
      assertThat(k).matches(MetricTags.KEY.pattern());
      assertThat(MetricTags.RESERVED).doesNotContain(k);
    }
  }

  @Test
  @DisplayName(
      "T-SV-807: a gauge is a gauge, a delta sum a counter, a cumulative monotonic sum a counter"
          + " of its increases (the first value sets the baseline, a reset restarts it), an"
          + " up-down counter a gauge, a histogram _count and _sum counters and _max gauge;"
          + " summaries are dropped and counted")
  void kinds() {
    CustomMetrics c = new CustomMetrics();
    Metric summary =
        Metric.newBuilder()
            .setName("rpc.latency")
            .setSummary(
                Summary.newBuilder()
                    .addDataPoints(
                        SummaryDataPoint.newBuilder().setTimeUnixNano(nanos(T0)).setCount(3)))
            .build();
    CustomMetrics.Result first =
        c.convert(
            7,
            List.of(
                custom(
                    "web-1",
                    APP,
                    List.of(
                        gauge("temp", number(T0, T0, 21.5)),
                        sum("statsd.hits", true, false, 4),
                        sum("orders.total", false, true, 100),
                        sum("inflight", false, false, 6),
                        histogram(T0, 10, 500, 90),
                        summary))),
            T1);
    assertThat(first.dropped()).isEqualTo(Map.of(CustomMetrics.UNSUPPORTED, 1));
    Map<String, MetricKind> kinds = new TreeMap<>();
    first.points().forEach(p -> kinds.put(p.name(), p.kind()));
    assertThat(kinds)
        .isEqualTo(
            Map.of(
                "custom_temp", MetricKind.GAUGE,
                "custom_statsd_hits", MetricKind.COUNTER,
                "custom_inflight", MetricKind.GAUGE,
                "custom_http_server_duration_max", MetricKind.GAUGE));
    assertThat(only(first.points(), "custom_statsd_hits").value()).isEqualTo(4);
    assertThat(only(first.points(), "custom_http_server_duration_max").unit()).isEqualTo("ms");

    Metric orders2 =
        Metric.newBuilder()
            .setName("orders.total")
            .setSum(
                Sum.newBuilder()
                    .setIsMonotonic(true)
                    .setAggregationTemporality(
                        AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                    .addDataPoints(number(START, T1, 130, attr("queue", "high"))))
            .build();
    CustomMetrics.Result second =
        c.convert(
            7,
            List.of(custom("web-1", APP, List.of(orders2, histogram(T1, 14, 700, -1)))),
            T1.plusSeconds(1));
    MetricPoint orders = only(second.points(), "custom_orders_total");
    assertThat(orders.kind()).isEqualTo(MetricKind.COUNTER);
    assertThat(orders.value()).isEqualTo(30);
    assertThat(only(second.points(), "custom_http_server_duration_count").value()).isEqualTo(4);
    assertThat(only(second.points(), "custom_http_server_duration_sum").value()).isEqualTo(200);
    assertThat(second.points()).noneMatch(p -> p.name().endsWith("_max"));

    // the same series on another host is another baseline
    CustomMetrics.Result other =
        c.convert(8, List.of(custom("web-2", APP, List.of(orders2))), T1.plusSeconds(1));
    assertThat(other.points()).isEmpty();
  }
}
