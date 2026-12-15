/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static io.argos.server.testing.hostagent.HostPipelineRequests.SECRET_URL;
import static io.argos.server.testing.hostagent.HostPipelineRequests.check;
import static io.argos.server.testing.hostagent.HostPipelineRequests.checks;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The host agent's local HTTP checks (docs/27 section 3.3.12, ADR-0011 C-343 (2)). */
@Tag("req:C-343")
@Tag("req:SEC-143")
class HttpChecksTest {

  private static final Instant AT = Instant.parse("2026-12-14T08:00:00Z");
  private static final Instant NOW = AT.plusSeconds(1);

  private static double value(List<MetricPoint> points, String name, String check) {
    return points.stream()
        .filter(p -> p.name().equals(name) && check.equals(p.labels().get("check")))
        .findFirst()
        .orElseThrow(() -> new AssertionError(name + " " + check))
        .value();
  }

  @Test
  @DisplayName(
      "T-SV-804: the httpcheck receiver's status classes give host_http_check_up (1 for 100 to"
          + " 399), host_http_check_status (the code, 0 without a response) and"
          + " host_http_check_duration_ms per check; the error message and the URL are never"
          + " read")
  void statusUpAndDuration() {
    List<Metric> m = new ArrayList<>();
    m.addAll(check("api", AT, 200, 12));
    m.addAll(check("redirect", AT, 302, 3));
    m.addAll(check("missing", AT, 404, 5));
    m.addAll(check("broken", AT, 503, 40));
    m.addAll(check("down", AT, 0, 10_000));
    HttpChecks.Result r = HttpChecks.convert(5, List.of(checks("web-1", m)), NOW);
    assertThat(r.dropped()).isZero();
    List<MetricPoint> p = r.points();
    assertThat(p).hasSize(15);
    assertThat(value(p, "host_http_check_up", "api")).isEqualTo(1);
    assertThat(value(p, "host_http_check_status", "api")).isEqualTo(200);
    assertThat(value(p, "host_http_check_duration_ms", "api")).isEqualTo(12);
    assertThat(value(p, "host_http_check_up", "redirect")).isEqualTo(1);
    assertThat(value(p, "host_http_check_up", "missing")).isZero();
    assertThat(value(p, "host_http_check_status", "missing")).isEqualTo(404);
    assertThat(value(p, "host_http_check_up", "broken")).isZero();
    assertThat(value(p, "host_http_check_status", "broken")).isEqualTo(503);
    assertThat(value(p, "host_http_check_up", "down")).isZero();
    assertThat(value(p, "host_http_check_status", "down")).isZero();
    assertThat(value(p, "host_http_check_duration_ms", "down")).isEqualTo(10_000);
    for (MetricPoint x : p) {
      assertThat(x.entityId()).isEqualTo(5);
      assertThat(x.kind()).isEqualTo(MetricKind.GAUGE);
      assertThat(x.labels()).containsOnlyKeys("check");
      assertThat(x.ts()).isEqualTo(AT);
      assertThat(x.toString()).doesNotContain(SECRET_URL).doesNotContain("127.0.0.1:9");
    }
    assertThat(HttpChecks.up(100)).isTrue();
    assertThat(HttpChecks.up(399)).isTrue();
    assertThat(HttpChecks.up(400)).isFalse();
    assertThat(HttpChecks.up(0)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-805: a point without argos.check or with an invalid name is dropped and counted, as"
          + " is every check beyond 20 of a host; the receiver's other name (http_check.*) is"
          + " read as well")
  void namesAndCap() {
    List<Metric> m = new ArrayList<>();
    m.addAll(check("Bad Name", AT, 200, 1));
    m.addAll(check("x".repeat(33), AT, 200, 1));
    for (int i = 0; i < 21; i++) {
      m.addAll(check(String.format("c%02d", i), AT, 200, 1));
    }
    HttpChecks.Result r = HttpChecks.convert(5, List.of(checks("web-1", m)), NOW);
    // 2 invalid names x 6 points, the 21st check's 6 points
    assertThat(r.dropped()).isEqualTo(18);
    assertThat(r.points().stream().map(x -> x.labels().get("check")).distinct()).hasSize(20);
    assertThat(HttpChecks.NAME.matcher("api.v1_health-2").matches()).isTrue();
    assertThat(HttpChecks.NAME.matcher("_api").matches()).isFalse();

    List<Metric> renamed = new ArrayList<>();
    for (Metric x : check("alt", AT, 500, 7)) {
      renamed.add(x.toBuilder().setName(x.getName().replace("httpcheck.", "http_check.")).build());
    }
    List<MetricPoint> p = HttpChecks.convert(5, List.of(checks("web-1", renamed)), NOW).points();
    assertThat(value(p, "host_http_check_status", "alt")).isEqualTo(500);
    assertThat(value(p, "host_http_check_duration_ms", "alt")).isEqualTo(7);
    assertThat(p).allSatisfy(x -> assertThat(x.labels()).isEqualTo(Map.of("check", "alt")));
  }
}
