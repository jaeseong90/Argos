/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The recommendation monitor's metrics (ADR-0011 C-323). */
@Tag("req:C-323")
class DbmRecommendationMonitorTest {

  private static final Instant AT = Instant.parse("2026-12-09T10:00:00Z");

  private static DbmViews.Recommendation rec(String kind, String severity, String table) {
    return new DbmViews.Recommendation(
        kind, severity, "shop", "public", table, null, null, null, Map.of("source", "x"));
  }

  private static Map<String, Double> series(List<MetricPoint> points, String name) {
    java.util.Map<String, Double> out = new java.util.TreeMap<>();
    for (MetricPoint p : points) {
      if (p.name().equals(name)) {
        assertThat(p.entityId()).isEqualTo(77L);
        assertThat(p.kind()).isEqualTo(MetricKind.GAUGE);
        assertThat(p.labels()).containsEntry("db_entity", "77");
        String sev = p.labels().get("severity");
        out.put(p.labels().get("kind") + (sev == null ? "" : "/" + sev), p.value());
      }
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-427 the recommendation monitor: db_recommendations counts per kind and severity"
          + " (a kind that had some is written 0 once it has none); db_recommendations_new for"
          + " every kind every run, the warning and critical ones not seen in the previous run"
          + " (the first run is the baseline, info ones never count)")
  void evaluate() {
    DbmRecommendationMonitor.Evaluation first =
        DbmRecommendationMonitor.evaluate(
            77L,
            List.of(
                rec("missing_index", "warning", "orders"),
                rec("unused_index", "info", "orders"),
                rec("unused_index", "info", "items")),
            null,
            AT);
    assertThat(series(first.points(), "db_recommendations"))
        .containsExactly(
            Map.entry("missing_index/warning", 1.0), Map.entry("unused_index/info", 2.0));
    Map<String, Double> fresh = series(first.points(), "db_recommendations_new");
    assertThat(fresh).hasSize(DbmRecommendationMonitor.KINDS.size());
    assertThat(fresh.values()).containsOnly(0.0);
    assertThat(first.fresh()).isZero();

    DbmRecommendationMonitor.Evaluation second =
        DbmRecommendationMonitor.evaluate(
            77L,
            List.of(
                rec("missing_index", "warning", "orders"),
                rec("missing_index", "warning", "items"),
                rec("long_running", "critical", "orders"),
                rec("unused_index", "info", "lines")),
            first.next(),
            AT.plusSeconds(300));
    assertThat(second.fresh()).isEqualTo(2);
    assertThat(series(second.points(), "db_recommendations_new"))
        .containsEntry("missing_index", 1.0)
        .containsEntry("long_running", 1.0)
        .containsEntry("unused_index", 0.0);

    DbmRecommendationMonitor.Evaluation third =
        DbmRecommendationMonitor.evaluate(77L, List.of(), second.next(), AT.plusSeconds(600));
    assertThat(series(third.points(), "db_recommendations"))
        .containsExactly(
            Map.entry("long_running/critical", 0.0),
            Map.entry("missing_index/warning", 0.0),
            Map.entry("unused_index/info", 0.0));
    assertThat(series(third.points(), "db_recommendations_new").values()).containsOnly(0.0);
    DbmRecommendationMonitor.Evaluation fourth =
        DbmRecommendationMonitor.evaluate(77L, List.of(), third.next(), AT.plusSeconds(900));
    assertThat(series(fourth.points(), "db_recommendations")).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-427 a recommendation's identity: kind, database, schema, table, index, query and"
          + " evidence source")
  void key() {
    DbmViews.Recommendation a =
        new DbmViews.Recommendation(
            "missing_index",
            "warning",
            "shop",
            "public",
            "orders",
            null,
            "11",
            null,
            Map.of("source", "seq_scan"));
    DbmViews.Recommendation b =
        new DbmViews.Recommendation(
            "missing_index",
            "warning",
            "shop",
            "public",
            "orders",
            null,
            "11",
            null,
            Map.of("source", "optimizer"));
    assertThat(DbmRecommendationMonitor.key(a)).isNotEqualTo(DbmRecommendationMonitor.key(b));
    assertThat(DbmRecommendationMonitor.key(a))
        .isEqualTo(
            DbmRecommendationMonitor.key(
                new DbmViews.Recommendation(
                    "missing_index",
                    "info",
                    "shop",
                    "public",
                    "orders",
                    null,
                    "11",
                    "other",
                    Map.of("source", "seq_scan"))));
  }
}
