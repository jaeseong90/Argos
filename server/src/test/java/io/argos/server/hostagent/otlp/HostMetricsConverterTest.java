/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static io.argos.server.testing.hostagent.OtlpRequests.gauge;
import static io.argos.server.testing.hostagent.OtlpRequests.host;
import static io.argos.server.testing.hostagent.OtlpRequests.hostScrape;
import static io.argos.server.testing.hostagent.OtlpRequests.nginx;
import static io.argos.server.testing.hostagent.OtlpRequests.point;
import static io.argos.server.testing.hostagent.OtlpRequests.process;
import static io.argos.server.testing.hostagent.OtlpRequests.resource;
import static io.argos.server.testing.hostagent.OtlpRequests.sum;
import static io.argos.server.testing.hostagent.OtlpRequests.usage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The conversion of hostmetrics and nginx receiver output into the docs/27 section 2.2 series
 * (ADR-0011 C-336): CPU from cumulative CPU time, memory and swap, filesystems, disks and network
 * counters, watched processes and their zeros, nginx, and that process command lines, owners and
 * pids never reach a series (SEC-143).
 */
class HostMetricsConverterTest {

  private static final long HOST = 77L;
  private static final Instant START = Instant.parse("2026-12-13T00:00:00Z");
  private static final Instant T0 = Instant.parse("2026-12-13T01:00:00Z");
  private static final Instant T1 = T0.plusSeconds(15);

  private final HostMetricsConverter converter = new HostMetricsConverter();

  private static Map<String, Double> cpu(double user, double system, double idle, double wait) {
    Map<String, Double> m = new LinkedHashMap<>();
    m.put("user", user);
    m.put("system", system);
    m.put("idle", idle);
    m.put("wait", wait);
    return m;
  }

  private List<MetricPoint> convert(Instant now, ResourceMetrics... resources) {
    return converter.convert(HOST, List.of(resources), now).points();
  }

  private static Optional<MetricPoint> find(
      List<MetricPoint> points, String name, String... labels) {
    return points.stream()
        .filter(p -> p.name().equals(name))
        .filter(
            p -> {
              for (int i = 0; i + 1 < labels.length; i += 2) {
                if (!labels[i + 1].equals(p.labels().get(labels[i]))) {
                  return false;
                }
              }
              return true;
            })
        .findFirst();
  }

  private static double value(List<MetricPoint> points, String name, String... labels) {
    return find(points, name, labels)
        .orElseThrow(
            () -> new AssertionError("no " + name + " " + List.of(labels) + " in " + points))
        .value();
  }

  @Test
  @DisplayName("T-SV-671: CPU percent from cumulative CPU time deltas, none on the first scrape")
  void cpuFromTimeDeltas() {
    List<MetricPoint> first =
        convert(T0, resource(host("web-1"), hostScrape(START, T0, cpu(100, 50, 800, 50), 1)));
    assertThat(find(first, "host_cpu_utilization")).isEmpty();
    assertThat(value(first, "host_cpu_count")).isEqualTo(4);

    // 60 CPU seconds in 15 s on 4 CPUs: user +30, system +6, idle +18, wait +6
    List<MetricPoint> second =
        convert(T1, resource(host("web-1"), hostScrape(START, T1, cpu(130, 56, 818, 56), 2)));
    assertThat(value(second, "host_cpu_utilization")).isCloseTo(70.0, within(1e-9));
    assertThat(value(second, "host_cpu_state_percent", "state", "user"))
        .isCloseTo(50.0, within(1e-9));
    assertThat(value(second, "host_cpu_state_percent", "state", "iowait"))
        .isCloseTo(10.0, within(1e-9));
    assertThat(find(second, "host_cpu_state_percent", "state", "wait")).isEmpty();
    assertThat(find(second, "host_cpu_utilization").orElseThrow().ts()).isEqualTo(T1);
    assertThat(find(second, "host_cpu_utilization").orElseThrow().unit()).isEqualTo("percent");
  }

  @Test
  @DisplayName("T-SV-672: load per CPU, memory from limit and available, swap")
  void loadMemorySwap() {
    List<MetricPoint> p =
        convert(T0, resource(host("web-1"), hostScrape(START, T0, cpu(1, 1, 1, 1), 1)));
    assertThat(value(p, "host_load_5m")).isEqualTo(2.0);
    assertThat(value(p, "host_load_5m_per_cpu")).isCloseTo(0.5, within(1e-9));
    assertThat(value(p, "host_memory_total_bytes")).isEqualTo(8e9);
    assertThat(value(p, "host_memory_available_bytes")).isEqualTo(2e9);
    assertThat(value(p, "host_memory_used_bytes")).isEqualTo(6e9);
    assertThat(value(p, "host_memory_utilization")).isCloseTo(75.0, within(1e-9));
    assertThat(value(p, "host_swap_used_bytes")).isEqualTo(1e9);
    assertThat(value(p, "host_swap_utilization")).isCloseTo(25.0, within(1e-9));
    assertThat(value(p, "host_uptime_seconds")).isEqualTo(86400);
    assertThat(value(p, "host_tcp_connections", "state", "established")).isEqualTo(12);
    assertThat(value(p, "host_processes", "status", "sleeping")).isEqualTo(180);
  }

  @Test
  @DisplayName("T-SV-672: without the memory limit, total = used + free + buffered + cached")
  void memoryWithoutLimit() {
    List<MetricPoint> p =
        convert(
            T0,
            resource(
                host("web-1"),
                List.of(
                    usage(
                        "system.memory.usage",
                        point(START, T0, 6, "state", "used"),
                        point(START, T0, 2, "state", "free"),
                        point(START, T0, 1, "state", "buffered"),
                        point(START, T0, 1, "state", "cached")))));
    assertThat(value(p, "host_memory_total_bytes")).isEqualTo(10);
    assertThat(value(p, "host_memory_available_bytes")).isEqualTo(4);
    assertThat(value(p, "host_memory_utilization")).isCloseTo(60.0, within(1e-9));
  }

  @Test
  @DisplayName("T-SV-673: filesystems (tmpfs skipped, used / (used + free)), inodes, labels")
  void filesystems() {
    List<MetricPoint> p =
        convert(T0, resource(host("web-1"), hostScrape(START, T0, cpu(1, 1, 1, 1), 1)));
    assertThat(value(p, "host_filesystem_utilization", "mountpoint", "/"))
        .isCloseTo(90.0, within(1e-9));
    assertThat(value(p, "host_filesystem_inodes_utilization", "mountpoint", "/"))
        .isCloseTo(30.0, within(1e-9));
    MetricPoint size = find(p, "host_filesystem_size_bytes", "mountpoint", "/").orElseThrow();
    assertThat(size.value()).isEqualTo(105e9);
    assertThat(size.labels())
        .containsEntry("fs_device", "/dev/mapper/rl-root")
        .containsEntry("fstype", "xfs")
        .doesNotContainKey("device");
    assertThat(find(p, "host_filesystem_utilization", "mountpoint", "/dev/shm")).isEmpty();
    assertThat(p).noneMatch(x -> x.labels().containsKey("device"));
    assertThat(p).noneMatch(x -> x.labels().containsKey("interface"));
  }

  @Test
  @DisplayName("T-SV-673: disk and network counters as interval increases, lo skipped, resets")
  void counters() {
    convert(T0, resource(host("web-1"), hostScrape(START, T0, cpu(1, 1, 1, 1), 1)));
    List<MetricPoint> p =
        convert(T1, resource(host("web-1"), hostScrape(START, T1, cpu(2, 2, 2, 2), 3)));
    MetricPoint read = find(p, "host_disk_read_bytes", "disk_device", "nvme0n1").orElseThrow();
    assertThat(read.kind()).isEqualTo(MetricKind.COUNTER);
    assertThat(read.value()).isEqualTo(2000);
    assertThat(value(p, "host_disk_write_ops", "disk_device", "nvme0n1")).isEqualTo(40);
    // io_time +6 s in 15 s
    assertThat(value(p, "host_disk_busy_percent", "disk_device", "nvme0n1"))
        .isCloseTo(40.0, within(1e-9));
    assertThat(value(p, "host_network_receive_bytes", "net_interface", "eth0")).isEqualTo(10000);
    assertThat(value(p, "host_network_transmit_bytes", "net_interface", "eth0")).isEqualTo(14000);
    assertThat(value(p, "host_network_errors", "net_interface", "eth0", "direction", "receive"))
        .isEqualTo(2);
    assertThat(find(p, "host_network_receive_bytes", "net_interface", "lo")).isEmpty();

    // a counter going down (agent restart without a new start time) is a reset: no point
    List<MetricPoint> reset =
        convert(
            T1.plusSeconds(15),
            resource(host("web-1"), hostScrape(START, T1.plusSeconds(15), cpu(3, 3, 3, 3), 1)));
    assertThat(find(reset, "host_disk_read_bytes", "disk_device", "nvme0n1")).isEmpty();
    // an older data point than the baseline is ignored
    List<MetricPoint> old =
        convert(
            T1.plusSeconds(20), resource(host("web-1"), hostScrape(START, T1, cpu(9, 9, 9, 9), 9)));
    assertThat(find(old, "host_disk_read_bytes")).isEmpty();
  }

  @Test
  @DisplayName("T-SV-673: point times outside the accepted range are written at the server time")
  void timeClamp() {
    Instant now = T0.plus(Duration.ofHours(1));
    List<MetricPoint> p =
        convert(now, resource(host("web-1"), List.of(gauge("system.uptime", point(START, T0, 5)))));
    assertThat(find(p, "host_uptime_seconds").orElseThrow().ts()).isEqualTo(now);
    List<MetricPoint> ok =
        convert(
            T0.plusSeconds(30),
            resource(host("web-1"), List.of(gauge("system.uptime", point(START, T0, 5)))));
    assertThat(find(ok, "host_uptime_seconds").orElseThrow().ts()).isEqualTo(T0);
  }

  @Test
  @DisplayName(
      "T-SV-674: watched processes summed by name, CPU ratio x100, missing watched name = 0,"
          + " no command line, owner or pid (SEC-143)")
  void processes() {
    String sentinel = "ARGOS_SEED_PROC_7f3a";
    Map<String, String> attrs =
        host("web-1", HostMetricsConverter.WATCH_ATTRIBUTE, "java,nginx,redis");
    List<MetricPoint> p =
        convert(
            T0,
            process(attrs, "java", sentinel, START, T0, 0.25, 100),
            process(attrs, "java", sentinel, START, T0, 0.5, 300),
            process(attrs, "nginx", sentinel, START, T0, 0.0, 10),
            process(attrs, null, sentinel, START, T0, 0.9, 999));
    assertThat(value(p, "host_process_count", "process", "java")).isEqualTo(2);
    assertThat(value(p, "host_process_cpu_percent", "process", "java"))
        .isCloseTo(75.0, within(1e-9));
    assertThat(value(p, "host_process_memory_rss_bytes", "process", "java")).isEqualTo(400);
    assertThat(value(p, "host_process_count", "process", "nginx")).isEqualTo(1);
    assertThat(value(p, "host_process_count", "process", "redis")).isZero();
    assertThat(value(p, "host_process_memory_rss_bytes", "process", "redis")).isZero();
    assertThat(p).allMatch(x -> x.labels().keySet().equals(java.util.Set.of("process")));
    assertThat(p.toString()).doesNotContain(sentinel).doesNotContain("4242");
    assertThat(p).noneMatch(x -> x.labels().containsValue("999"));
  }

  @Test
  @DisplayName(
      "T-SV-674: a host report without process data writes 0 for watched names unseen for 35 s")
  void processAbsentOnHostReports() {
    Map<String, String> attrs = host("web-1", HostMetricsConverter.WATCH_ATTRIBUTE, "java,redis");
    convert(T0, resource(attrs, hostScrape(START, T0, cpu(1, 1, 1, 1), 1)));
    convert(T0, process(attrs, "java", "s", START, T0, 0.1, 1));
    // within 35 s of the first report: nothing for redis (never seen) or java (seen)
    List<MetricPoint> early =
        convert(
            T0.plusSeconds(20),
            resource(attrs, hostScrape(START, T0.plusSeconds(20), cpu(2, 2, 2, 2), 1)));
    assertThat(find(early, "host_process_count")).isEmpty();
    // 40 s later: redis never seen and the host is settled, java seen 40 s ago
    List<MetricPoint> later =
        convert(
            T0.plusSeconds(40),
            resource(attrs, hostScrape(START, T0.plusSeconds(40), cpu(3, 3, 3, 3), 1)));
    assertThat(value(later, "host_process_count", "process", "redis")).isZero();
    assertThat(value(later, "host_process_count", "process", "java")).isZero();
  }

  @Test
  @DisplayName("T-SV-675: nginx gauges, counters as increases, dropped = accepted - handled")
  void nginxSeries() {
    Map<String, String> attrs = host("web-1");
    HostMetricsConverter.Converted first =
        converter.convert(
            HOST, List.of(nginx(attrs, "127.0.0.1:8080", START, T0, 100, 100, 500, 10)), T0);
    assertThat(first.nginx()).containsExactly("127.0.0.1:8080");
    assertThat(value(first.points(), "nginx_connections_active", "nginx", "127.0.0.1:8080"))
        .isEqualTo(10);
    assertThat(find(first.points(), "nginx_requests")).isEmpty();
    List<MetricPoint> p = convert(T1, nginx(attrs, "127.0.0.1:8080", START, T1, 160, 150, 900, 12));
    assertThat(value(p, "nginx_requests", "nginx", "127.0.0.1:8080")).isEqualTo(400);
    assertThat(value(p, "nginx_connections_accepted", "nginx", "127.0.0.1:8080")).isEqualTo(60);
    assertThat(value(p, "nginx_connections_handled", "nginx", "127.0.0.1:8080")).isEqualTo(50);
    MetricPoint dropped = find(p, "nginx_connections_dropped").orElseThrow();
    assertThat(dropped.value()).isEqualTo(10);
    assertThat(dropped.kind()).isEqualTo(MetricKind.COUNTER);
    assertThat(value(p, "nginx_connections_waiting", "nginx", "127.0.0.1:8080")).isEqualTo(9);
    // a label outside the allowed characters is ignored
    HostMetricsConverter.Converted bad =
        converter.convert(HOST, List.of(nginx(attrs, "<b>", START, T1, 1, 1, 1, 4)), T1);
    assertThat(bad.nginx()).isEmpty();
    assertThat(bad.points()).isEmpty();
  }

  @Test
  @DisplayName("T-SV-673: metrics outside the system, process and nginx families are not kept")
  void unknownMetrics() {
    List<MetricPoint> p =
        convert(
            T0,
            resource(
                host("web-1"),
                List.of(
                    sum("otelcol_exporter_sent_metric_points", point(START, T0, 5)),
                    gauge("system.cpu.frequency", point(START, T0, 3e9)))));
    assertThat(p).isEmpty();
  }
}
