/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.hostagent;

import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.otlp.proto.common.v1.AnyValue;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.AggregationTemporality;
import io.argos.server.otlp.proto.metrics.v1.Gauge;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.NumberDataPoint;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.otlp.proto.metrics.v1.ScopeMetrics;
import io.argos.server.otlp.proto.metrics.v1.Sum;
import io.argos.server.otlp.proto.resource.v1.Resource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds OTLP metrics requests shaped like the output of otelcol-contrib v0.166.0's hostmetrics and
 * nginx receivers with the Argos host agent configuration (docs/27 section 3.3), for the host
 * intake tests (ADR-0011 C-336).
 */
public final class OtlpRequests {

  private OtlpRequests() {}

  /** A string attribute. */
  public static KeyValue attr(String key, String value) {
    return KeyValue.newBuilder()
        .setKey(key)
        .setValue(AnyValue.newBuilder().setStringValue(value))
        .build();
  }

  /** An integer attribute. */
  public static KeyValue attr(String key, long value) {
    return KeyValue.newBuilder()
        .setKey(key)
        .setValue(AnyValue.newBuilder().setIntValue(value))
        .build();
  }

  /** The time of {@code at} in Unix nanoseconds. */
  public static long nanos(Instant at) {
    return at.getEpochSecond() * 1_000_000_000L + at.getNano();
  }

  /** A data point with attributes {@code k1, v1, k2, v2 ...}. */
  public static NumberDataPoint point(Instant start, Instant at, double value, String... attrs) {
    NumberDataPoint.Builder b =
        NumberDataPoint.newBuilder()
            .setStartTimeUnixNano(nanos(start))
            .setTimeUnixNano(nanos(at))
            .setAsDouble(value);
    for (int i = 0; i + 1 < attrs.length; i += 2) {
      b.addAttributes(attr(attrs[i], attrs[i + 1]));
    }
    return b.build();
  }

  /** A gauge metric. */
  public static Metric gauge(String name, NumberDataPoint... points) {
    return Metric.newBuilder()
        .setName(name)
        .setGauge(Gauge.newBuilder().addAllDataPoints(List.of(points)))
        .build();
  }

  /** A cumulative monotonic sum. */
  public static Metric sum(String name, NumberDataPoint... points) {
    return Metric.newBuilder()
        .setName(name)
        .setSum(
            Sum.newBuilder()
                .setIsMonotonic(true)
                .setAggregationTemporality(
                    AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                .addAllDataPoints(List.of(points)))
        .build();
  }

  /** A non-monotonic cumulative sum (usage figures). */
  public static Metric usage(String name, NumberDataPoint... points) {
    return Metric.newBuilder()
        .setName(name)
        .setSum(
            Sum.newBuilder()
                .setIsMonotonic(false)
                .setAggregationTemporality(
                    AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                .addAllDataPoints(List.of(points)))
        .build();
  }

  /** A resource with its metrics in one scope. */
  public static ResourceMetrics resource(Map<String, String> attributes, List<Metric> metrics) {
    Resource.Builder r = Resource.newBuilder();
    attributes.forEach((k, v) -> r.addAttributes(attr(k, v)));
    return ResourceMetrics.newBuilder()
        .setResource(r)
        .addScopeMetrics(ScopeMetrics.newBuilder().addAllMetrics(metrics))
        .build();
  }

  /** A request of resources. */
  public static ExportMetricsServiceRequest request(ResourceMetrics... resources) {
    return ExportMetricsServiceRequest.newBuilder()
        .addAllResourceMetrics(List.of(resources))
        .build();
  }

  /**
   * The resource attributes of a host as the Argos configuration's detectors set them: {@code
   * os.description} as the collector's system detector writes it on Linux, the os-release
   * PRETTY_NAME and the whole uname.
   */
  public static Map<String, String> host(String hostName, String... extra) {
    Map<String, String> a = new LinkedHashMap<>();
    a.put("host.name", hostName);
    a.put("os.type", "linux");
    a.put(
        "os.description",
        "Rocky Linux 9.4 (Blue Onyx) (Linux "
            + hostName
            + " 5.14.0-427.13.1.el9_4.x86_64 #1 SMP PREEMPT_DYNAMIC Wed May 1 19:11:28 UTC 2024"
            + " x86_64)");
    a.put("argos.agent.version", "0.166.0");
    for (int i = 0; i + 1 < extra.length; i += 2) {
      a.put(extra[i], extra[i + 1]);
    }
    return a;
  }

  /**
   * The host pipeline's metrics of one scrape: CPU time per state (4 CPUs share {@code cpuSeconds}
   * per state), load, memory, a root filesystem, a disk, an interface, processes and uptime.
   *
   * @param start the receiver start (the cumulative start time)
   * @param at the scrape time
   * @param cpuSeconds CPU seconds per state (summed over the CPUs)
   * @param counters a scale of the cumulative counters (disk, network)
   */
  public static List<Metric> hostScrape(
      Instant start, Instant at, Map<String, Double> cpuSeconds, double counters) {
    List<Metric> m = new ArrayList<>();
    List<NumberDataPoint> cpu = new ArrayList<>();
    cpuSeconds.forEach((state, v) -> cpu.add(point(start, at, v, "state", state)));
    m.add(sum("system.cpu.time", cpu.toArray(NumberDataPoint[]::new)));
    m.add(usage("system.cpu.logical.count", point(start, at, 4)));
    m.add(gauge("system.cpu.load_average.1m", point(start, at, 1.5)));
    m.add(gauge("system.cpu.load_average.5m", point(start, at, 2.0)));
    m.add(gauge("system.cpu.load_average.15m", point(start, at, 2.5)));
    m.add(
        usage(
            "system.memory.usage",
            point(start, at, 6e9, "state", "used"),
            point(start, at, 1e9, "state", "free"),
            point(start, at, 0.5e9, "state", "buffered"),
            point(start, at, 0.5e9, "state", "cached")));
    m.add(usage("system.memory.limit", point(start, at, 8e9)));
    m.add(usage("system.linux.memory.available", point(start, at, 2e9)));
    m.add(
        usage(
            "system.paging.usage",
            point(start, at, 1e9, "device", "/dev/dm-1", "state", "used"),
            point(start, at, 3e9, "device", "/dev/dm-1", "state", "free")));
    m.add(
        usage(
            "system.filesystem.usage",
            fs(start, at, "/", "used", 90e9),
            fs(start, at, "/", "free", 10e9),
            fs(start, at, "/", "reserved", 5e9),
            point(
                start,
                at,
                1e6,
                "device",
                "tmpfs",
                "mountpoint",
                "/dev/shm",
                "type",
                "tmpfs",
                "mode",
                "rw",
                "state",
                "used")));
    m.add(
        usage(
            "system.filesystem.inodes.usage",
            fs(start, at, "/", "used", 300),
            fs(start, at, "/", "free", 700)));
    m.add(
        sum(
            "system.disk.io",
            point(start, at, 1000 * counters, "device", "nvme0n1", "direction", "read"),
            point(start, at, 2000 * counters, "device", "nvme0n1", "direction", "write")));
    m.add(
        sum(
            "system.disk.operations",
            point(start, at, 10 * counters, "device", "nvme0n1", "direction", "read"),
            point(start, at, 20 * counters, "device", "nvme0n1", "direction", "write")));
    m.add(sum("system.disk.io_time", point(start, at, 3 * counters, "device", "nvme0n1")));
    m.add(
        sum(
            "system.network.io",
            point(start, at, 5000 * counters, "device", "eth0", "direction", "receive"),
            point(start, at, 7000 * counters, "device", "eth0", "direction", "transmit"),
            point(start, at, 99 * counters, "device", "lo", "direction", "receive")));
    m.add(
        sum(
            "system.network.errors",
            point(start, at, counters, "device", "eth0", "direction", "receive")));
    m.add(
        usage(
            "system.network.connections",
            point(start, at, 12, "protocol", "tcp", "state", "ESTABLISHED"),
            point(start, at, 3, "protocol", "tcp", "state", "LISTEN")));
    m.add(
        usage(
            "system.processes.count",
            point(start, at, 2, "status", "running"),
            point(start, at, 180, "status", "sleeping")));
    m.add(gauge("system.uptime", point(start, at, 86400)));
    return m;
  }

  private static NumberDataPoint fs(
      Instant start, Instant at, String mount, String state, double v) {
    return point(
        start,
        at,
        v,
        "device",
        "/dev/mapper/rl-root",
        "mountpoint",
        mount,
        "type",
        "xfs",
        "mode",
        "rw",
        "state",
        state);
  }

  /**
   * A process resource of the process pipeline: the attributes the scraper would set if the
   * configuration did not disable them (command line, owner, pid with {@code sentinel}), which the
   * server must never store.
   */
  public static ResourceMetrics process(
      Map<String, String> hostAttributes,
      String watchName,
      String sentinel,
      Instant start,
      Instant at,
      double cpuRatio,
      double rss) {
    Map<String, String> a = new LinkedHashMap<>(hostAttributes);
    if (watchName != null) {
      a.put("argos.process", watchName);
    }
    a.put("process.command_line", "/usr/bin/java -Dpassword=" + sentinel + " -jar app.jar");
    a.put("process.command_args", "-Dpassword=" + sentinel);
    a.put("process.owner", "owner-" + sentinel);
    a.put("process.pid", "4242");
    a.put("process.executable.path", "/opt/" + sentinel + "/java");
    return resource(
        a,
        List.of(
            gauge("process.cpu.utilization", point(start, at, cpuRatio, "state", "user")),
            usage("process.memory.usage", point(start, at, rss))));
  }

  /** An nginx stub_status scrape of the nginx receiver. */
  public static ResourceMetrics nginx(
      Map<String, String> hostAttributes,
      String label,
      Instant start,
      Instant at,
      double accepted,
      double handled,
      double requests,
      double active) {
    Map<String, String> a = new LinkedHashMap<>(hostAttributes);
    a.put("argos.nginx", label);
    return resource(
        a,
        List.of(
            sum("nginx.connections_accepted", point(start, at, accepted)),
            sum("nginx.connections_handled", point(start, at, handled)),
            sum("nginx.requests", point(start, at, requests)),
            usage(
                "nginx.connections_current",
                point(start, at, active, "state", "active"),
                point(start, at, 1, "state", "reading"),
                point(start, at, 2, "state", "writing"),
                point(start, at, active - 3, "state", "waiting"))));
  }
}
