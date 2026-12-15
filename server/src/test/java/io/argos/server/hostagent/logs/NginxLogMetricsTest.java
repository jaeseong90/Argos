/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The log-based nginx metrics (ADR-0011 C-340, docs/23 section 6). */
@Tag("req:C-340")
class NginxLogMetricsTest {

  private static final long T0 = Instant.parse("2026-12-14T01:00:00Z").toEpochMilli();

  private static double value(List<MetricPoint> points, String name, String key, String label) {
    return points.stream()
        .filter(p -> p.name().equals(name))
        .filter(p -> key == null || label.equals(p.labels().get(key)))
        .mapToDouble(MetricPoint::value)
        .sum();
  }

  @Test
  @DisplayName(
      "T-SV-759: per host and 10 s of line time: nginx_http_requests by status_class (counter,"
          + " unit 1), nginx_request_time avg, p95 and max in ms (gauge), nginx_http_5xx_percent;"
          + " a bucket is written 15 s after it starts, the rest at stop")
  void buckets() {
    NginxLogMetrics m = new NginxLogMetrics();
    for (int i = 1; i <= 100; i++) {
      // 100 requests of 10 ms to 1,000 ms; every tenth a 502
      m.record(1, T0 + i * 10, i % 10 == 0 ? 502 : 200, i / 100.0, T0 + 2_000);
    }
    m.record(1, T0 + 500, 404, Double.NaN, T0 + 2_000);
    m.record(2, T0 + 12_000, 200, 0.1, T0 + 13_000);
    assertThat(m.drain(T0 + 14_999)).isEmpty();
    List<MetricPoint> first = m.drain(T0 + 15_000);
    assertThat(first).allMatch(p -> p.entityId() == 1);
    assertThat(first).allMatch(p -> p.ts().equals(Instant.ofEpochMilli(T0)));
    assertThat(value(first, NginxLogMetrics.REQUESTS, "status_class", "2xx")).isEqualTo(90);
    assertThat(value(first, NginxLogMetrics.REQUESTS, "status_class", "5xx")).isEqualTo(10);
    assertThat(value(first, NginxLogMetrics.REQUESTS, "status_class", "4xx")).isEqualTo(1);
    assertThat(first)
        .filteredOn(p -> p.name().equals(NginxLogMetrics.REQUESTS))
        .allMatch(p -> p.kind() == MetricKind.COUNTER && p.unit().equals("1"));
    assertThat(value(first, NginxLogMetrics.FIVE_XX_PERCENT, null, null))
        .isCloseTo(100.0 * 10 / 101, org.assertj.core.data.Offset.offset(1e-9));
    assertThat(value(first, NginxLogMetrics.REQUEST_TIME, "stat", "avg"))
        .isCloseTo(505.0, org.assertj.core.data.Offset.offset(1e-6));
    assertThat(value(first, NginxLogMetrics.REQUEST_TIME, "stat", "p95"))
        .isCloseTo(950.0, org.assertj.core.data.Offset.offset(1e-6));
    assertThat(value(first, NginxLogMetrics.REQUEST_TIME, "stat", "max"))
        .isCloseTo(1000.0, org.assertj.core.data.Offset.offset(1e-6));
    assertThat(first)
        .filteredOn(p -> p.name().equals(NginxLogMetrics.REQUEST_TIME))
        .allMatch(p -> p.kind() == MetricKind.GAUGE && p.unit().equals("ms"));
    assertThat(m.open()).isEqualTo(1);
    List<MetricPoint> rest = m.drainAll();
    assertThat(rest).allMatch(p -> p.entityId() == 2);
    assertThat(value(rest, NginxLogMetrics.REQUESTS, "status_class", "2xx")).isEqualTo(1);
    assertThat(m.open()).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-759b: the 5xx share is written only for a bucket of at least 10 responses; a quieter"
          + " bucket still writes its request counters and times")
  void fiveXxPercentNeedsTenResponses() {
    NginxLogMetrics m = new NginxLogMetrics();
    m.record(1, T0, 502, 0.2, T0 + 1_000);
    for (int i = 1; i <= 8; i++) {
      m.record(1, T0 + i, 200, 0.1, T0 + 1_000);
    }
    for (int i = 0; i < 10; i++) {
      m.record(2, T0 + i, i == 0 ? 503 : 200, 0.1, T0 + 1_000);
    }
    List<MetricPoint> points = m.drain(T0 + 15_000);
    List<MetricPoint> quiet = points.stream().filter(p -> p.entityId() == 1).toList();
    assertThat(quiet).noneMatch(p -> p.name().equals(NginxLogMetrics.FIVE_XX_PERCENT));
    assertThat(value(quiet, NginxLogMetrics.REQUESTS, "status_class", "5xx")).isEqualTo(1);
    assertThat(value(quiet, NginxLogMetrics.REQUESTS, "status_class", "2xx")).isEqualTo(8);
    assertThat(value(quiet, NginxLogMetrics.REQUEST_TIME, "stat", "max"))
        .isCloseTo(200.0, org.assertj.core.data.Offset.offset(1e-6));
    List<MetricPoint> busy = points.stream().filter(p -> p.entityId() == 2).toList();
    assertThat(value(busy, NginxLogMetrics.FIVE_XX_PERCENT, null, null))
        .isCloseTo(10.0, org.assertj.core.data.Offset.offset(1e-9));
  }

  @Test
  @DisplayName(
      "T-SV-759a: lines older than 23 h or more than a minute ahead are not counted; a replayed"
          + " bucket opens again; at most 20,000 open buckets, the overflow counted")
  void bounds() {
    NginxLogMetrics m = new NginxLogMetrics();
    long now = T0 + 86_400_000L;
    m.record(1, now - NginxLogMetrics.MAX_AGE.toMillis() - 1, 200, 0.1, now);
    m.record(1, now + 61_000, 200, 0.1, now);
    assertThat(m.open()).isZero();
    m.record(1, T0 + 86_400_000L - 3_600_000L, 200, 0.1, now);
    assertThat(m.drain(now)).isNotEmpty();
    m.record(1, T0 + 86_400_000L - 3_600_000L, 500, 0.1, now);
    List<MetricPoint> again = m.drain(now);
    assertThat(value(again, NginxLogMetrics.REQUESTS, "status_class", "5xx")).isEqualTo(1);
    for (int i = 0; i < NginxLogMetrics.MAX_BUCKETS + 5; i++) {
      m.record(i, now - 1_000, 200, 0.1, now);
    }
    assertThat(m.open()).isEqualTo(NginxLogMetrics.MAX_BUCKETS);
    assertThat(m.overflow()).isEqualTo(5);
    assertThat(
            m.drainAll().stream()
                .filter(p -> p.name().equals(NginxLogMetrics.REQUESTS))
                .map(MetricPoint::labels))
        .allMatch(l -> l.equals(Map.of("status_class", "2xx")));
  }
}
