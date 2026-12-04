/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T-SV-061e: the stored snapshot (ADR-0010 C-275 (3)): snake_case JSON with {@code schema_version},
 * ISO-8601 times, read back unchanged, and at most 512 KiB (application rows are dropped from the
 * end, with a note, when a report would be larger).
 */
@Tag("req:F-S12")
class ReportBodyJsonTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  @DisplayName("T-SV-061e the snapshot round-trips through its JSON unchanged")
  void roundTrip() {
    ReportBody body = ReportSamples.app();
    String json = ReportService.json(body);
    assertThat(ReportService.read(json)).isEqualTo(body);
    JsonNode tree = JSON.readTree(json);
    assertThat(tree.path("schema_version").asInt()).isEqualTo(1);
    assertThat(tree.path("period").path("from").asString()).isEqualTo("2026-12-02T15:00:00Z");
    assertThat(tree.path("kpis").path("error_rate").path("current").asDouble()).isEqualTo(0.02);
    assertThat(tree.path("top_services").path(0).path("service_id").asString()).isEqualTo("123");
    assertThat(tree.path("top_errors").path(0).path("is_new").asBoolean()).isTrue();
    assertThat(ReportService.read(ReportService.json(ReportSamples.all())))
        .isEqualTo(ReportSamples.all());
  }

  @Test
  @DisplayName("T-SV-061e a snapshot over 512 KiB keeps the busiest applications and says so")
  void fits() {
    ReportBody all = ReportSamples.all();
    List<ReportBody.AppRow> apps = new ArrayList<>();
    for (int i = 0; i < 4_000; i++) {
      apps.add(
          new ReportBody.AppRow(
              i,
              "application-" + "x".repeat(100) + i,
              "prod",
              new ReportBody.Count(4_000 - i, 1),
              0,
              new ReportBody.Value(0.0, 0.0),
              new ReportBody.Value(1.0, 1.0),
              0,
              0));
    }
    ReportBody big =
        new ReportBody(
            all.schemaVersion(),
            all.kind(),
            all.scope(),
            all.period(),
            all.previous(),
            all.transactionKind(),
            all.kpis(),
            all.trend(),
            apps,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            all.alerts(),
            List.of(),
            all.notes());
    assertThat(ReportService.json(big).getBytes(StandardCharsets.UTF_8).length)
        .isGreaterThan(ReportService.MAX_BODY_BYTES);
    ReportBody fit = ReportService.fit(big);
    assertThat(ReportService.json(fit).getBytes(StandardCharsets.UTF_8).length)
        .isLessThanOrEqualTo(ReportService.MAX_BODY_BYTES);
    assertThat(fit.notes().appsTruncated()).isTrue();
    assertThat(fit.apps().get(0).appId()).isZero();
    assertThat(ReportService.fit(all)).isSameAs(all);
  }
}
