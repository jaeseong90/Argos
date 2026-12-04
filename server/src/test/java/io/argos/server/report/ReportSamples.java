/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Report snapshots for the unit tests, with collected strings that try to break out of HTML. */
final class ReportSamples {

  /** A collected service name that is a script element. */
  static final String SCRIPT_SERVICE = "GET /orders<script>alert('x')</script>";

  /** A collected SQL text with an image that loads from outside. */
  static final String IMG_SQL =
      "SELECT * FROM t WHERE c = ? <img src=\"https://evil.example/p.png\" onerror=\"x()\">";

  /** A collected exception class with quotes and an attribute break. */
  static final String QUOTE_ERROR = "com.example.Boom\"><a href=\"http://evil.example\">";

  /** A collected host that is longer than a message keeps. */
  static final String LONG_HOST = "h".repeat(300) + ".example";

  private ReportSamples() {}

  static ReportBody.Period period(String from, String to, String first, String last) {
    return new ReportBody.Period(Instant.parse(from), Instant.parse(to), "Asia/Seoul", first, last);
  }

  /** A daily report of one application. */
  static ReportBody app() {
    List<ReportBody.Bucket> buckets = new ArrayList<>();
    Instant t = Instant.parse("2026-12-02T15:00:00Z");
    for (int i = 0; i < 24; i++) {
      buckets.add(
          new ReportBody.Bucket(
              t.plusSeconds(3600L * i), t.plusSeconds(3600L * (i + 1)), 100, 2, 0.02, 120.5));
    }
    return new ReportBody(
        ReportBody.SCHEMA_VERSION,
        "daily",
        new ReportBody.Scope(3, "shop<b>", "prod"),
        period("2026-12-02T15:00:00Z", "2026-12-03T15:00:00Z", "2026-12-03", "2026-12-03"),
        period("2026-12-01T15:00:00Z", "2026-12-02T15:00:00Z", "2026-12-02", "2026-12-02"),
        "HTTP",
        new ReportBody.Kpis(
            new ReportBody.Count(2_400, 2_000),
            new ReportBody.Count(48, 20),
            new ReportBody.Value(0.02, 0.01),
            new ReportBody.Value(812.0, 700.0),
            new ReportBody.Value(0.94, 0.95),
            new ReportBody.Value(12.5, 0.0)),
        new ReportBody.Trend("1h", buckets),
        List.of(),
        List.of(
            new ReportBody.ServiceRow(
                "123", SCRIPT_SERVICE, 1_000, 10, 0.01, 500_000, 500.0, 900.0, 0.9)),
        List.of(
            new ReportBody.SqlRow(
                "456", IMG_SQL, false, "jdbc:h2:mem", 5_000, 0, 90_000, 18.0, 40.0)),
        List.of(
            new ReportBody.ErrorRow(
                "789",
                QUOTE_ERROR,
                "Order <id> not found",
                33,
                true,
                false,
                Instant.parse("2026-12-03T01:00:00Z"),
                Instant.parse("2026-12-03T09:00:00Z"))),
        List.of(new ReportBody.HostRow("321", LONG_HOST, 400, 12, 3, 1, 80_000, 200.0, 450.0)),
        new ReportBody.Alerts(
            1,
            2,
            1,
            List.of(
                new ReportBody.AlertRule("6f9d6c1e-1d4c-4c87-9f43-3f2c3a7d1e11", "p95 > 1s", 2)),
            300.0,
            1_800.0,
            1),
        List.of(
            new ReportBody.Deploy(
                Instant.parse("2026-12-03T02:00:00Z"), 3, "shop", "1.4.2&<x>", "release")),
        new ReportBody.Notes(false, false, false, false));
  }

  /** A weekly report of every application. */
  static ReportBody all() {
    List<ReportBody.AppRow> apps = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      apps.add(
          new ReportBody.AppRow(
              10 + i,
              "app-" + i + "</td>",
              "prod",
              new ReportBody.Count(1_000L * (3 - i), 900),
              5,
              new ReportBody.Value(0.005, 0.004),
              new ReportBody.Value(300.0, 280.0),
              0.0,
              i));
    }
    return new ReportBody(
        ReportBody.SCHEMA_VERSION,
        "weekly",
        new ReportBody.Scope(null, null, null),
        period("2026-11-22T15:00:00Z", "2026-11-29T15:00:00Z", "2026-11-23", "2026-11-29"),
        period("2026-11-15T15:00:00Z", "2026-11-22T15:00:00Z", "2026-11-16", "2026-11-22"),
        "HTTP",
        new ReportBody.Kpis(
            new ReportBody.Count(6_000, 2_700),
            new ReportBody.Count(15, 12),
            new ReportBody.Value(0.0025, 0.0044),
            new ReportBody.Value(null, null),
            new ReportBody.Value(null, null),
            new ReportBody.Value(0.0, 0.0)),
        new ReportBody.Trend("1d", List.of()),
        apps,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        new ReportBody.Alerts(0, 0, 0, List.of(), null, null, 0),
        List.of(),
        new ReportBody.Notes(false, false, false, true));
  }
}
