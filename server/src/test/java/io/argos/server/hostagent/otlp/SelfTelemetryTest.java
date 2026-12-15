/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static io.argos.server.testing.hostagent.HostPipelineRequests.counter;
import static io.argos.server.testing.hostagent.HostPipelineRequests.hostAttributes;
import static io.argos.server.testing.hostagent.HostPipelineRequests.number;
import static io.argos.server.testing.hostagent.HostPipelineRequests.resource;
import static io.argos.server.testing.hostagent.HostPipelineRequests.self;
import static io.argos.server.testing.hostagent.OtlpRequests.attr;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The host agent's own health (docs/27 section 3.3.12, ADR-0011 C-343 (4)). */
@Tag("req:C-343")
class SelfTelemetryTest {

  private static final Instant START = Instant.parse("2026-12-14T07:00:00Z");
  private static final Instant T0 = Instant.parse("2026-12-14T08:00:00Z");
  private static final Instant T1 = T0.plusSeconds(30);

  private static MetricPoint find(List<MetricPoint> points, String name, String... labels) {
    Map<String, String> want = new java.util.HashMap<>();
    for (int i = 0; i + 1 < labels.length; i += 2) {
      want.put(labels[i], labels[i + 1]);
    }
    return points.stream()
        .filter(p -> p.name().equals(name) && p.labels().equals(want))
        .findFirst()
        .orElseThrow(() -> new AssertionError(name + " " + want + " in " + points));
  }

  @Test
  @DisplayName(
      "T-SV-808: the otelcol-contrib 0.166.0 internal telemetry gives host_agent_queue_size,"
          + " _capacity and _percent per exporter and signal, host_agent_memory_bytes and"
          + " host_agent_uptime_seconds; other names (sent, up, scrape_*) are ignored and the"
          + " server address, error type and receiver never become labels")
  void gauges() {
    SelfTelemetry s = new SelfTelemetry();
    List<MetricPoint> p = s.convert(3, List.of(self("web-1", START, T0, 524_288, 0)), T0);
    assertThat(p.stream().map(MetricPoint::name).collect(Collectors.toSet()))
        .isEqualTo(
            Set.of(
                "host_agent_queue_size",
                "host_agent_queue_capacity",
                "host_agent_queue_percent",
                "host_agent_memory_bytes",
                "host_agent_uptime_seconds"));
    assertThat(
            find(p, "host_agent_queue_size", "exporter", "otlp_grpc/logs", "signal", "logs")
                .value())
        .isEqualTo(524_288);
    assertThat(
            find(p, "host_agent_queue_capacity", "exporter", "otlp_grpc/logs", "signal", "logs")
                .value())
        .isEqualTo(1_048_576);
    assertThat(
            find(p, "host_agent_queue_percent", "exporter", "otlp_grpc/logs", "signal", "logs")
                .value())
        .isCloseTo(50.0, within(1e-9));
    assertThat(
            find(p, "host_agent_queue_percent", "exporter", "otlp_grpc", "signal", "metrics")
                .value())
        .isCloseTo(1.0, within(1e-9));
    assertThat(find(p, "host_agent_memory_bytes").value()).isEqualTo(83_886_080);
    assertThat(find(p, "host_agent_memory_bytes").unit()).isEqualTo("bytes");
    assertThat(find(p, "host_agent_uptime_seconds").value()).isEqualTo(3_600.5);
    for (MetricPoint x : p) {
      assertThat(x.kind()).isEqualTo(MetricKind.GAUGE);
      assertThat(x.labels().keySet()).isSubsetOf("exporter", "signal");
      assertThat(x.toString()).doesNotContain("argos.example.internal");
    }
    assertThat(SelfTelemetry.normalise("otelcol_process_uptime_seconds_total"))
        .isEqualTo("otelcol_process_uptime");
    assertThat(SelfTelemetry.normalise("otelcol_exporter_send_failed_log_records_total"))
        .isEqualTo("otelcol_exporter_send_failed_log_records");
    assertThat(
            SelfTelemetry.signalOf("otelcol_receiver_refused_spans", "otelcol_receiver_refused_"))
        .isEqualTo("traces");
  }

  @Test
  @DisplayName(
      "T-SV-809: host_agent_send_failed and host_agent_refused are counters per signal of the"
          + " increases of the collector's cumulative counters, summed over exporters and error"
          + " types; the first value only sets the baseline, a restart starts a new one")
  void counters() {
    SelfTelemetry s = new SelfTelemetry();
    assertThat(s.convert(3, List.of(self("web-1", START, T0, 0, 10)), T0))
        .noneMatch(x -> x.name().equals("host_agent_send_failed"));
    List<MetricPoint> second =
        s.convert(
            3,
            List.of(
                self("web-1", START, T1, 0, 25),
                resource(
                    hostAttributes("web-1", "self", 3, "remote"),
                    List.of(
                        counter(
                            "otelcol_exporter_send_failed_log_records_total",
                            number(START, T0, 5, attr("exporter", "otlp_grpc/logs")))))),
            T1);
    MetricPoint failed = find(second, "host_agent_send_failed", "signal", "metrics");
    assertThat(failed.kind()).isEqualTo(MetricKind.COUNTER);
    assertThat(failed.value()).isEqualTo(15);
    // the log counter's first value: no increase yet
    assertThat(second)
        .noneMatch(
            x ->
                x.name().equals("host_agent_send_failed")
                    && "logs".equals(x.labels().get("signal")));
    assertThat(find(second, "host_agent_refused", "signal", "metrics").value()).isZero();

    // a restart (new start time, lower value) gives no increase
    Instant restart = T1.plusSeconds(10);
    List<MetricPoint> third =
        s.convert(3, List.of(self("web-1", restart, restart.plusSeconds(30), 0, 1)), restart);
    assertThat(third).noneMatch(x -> x.name().equals("host_agent_send_failed"));
  }
}
