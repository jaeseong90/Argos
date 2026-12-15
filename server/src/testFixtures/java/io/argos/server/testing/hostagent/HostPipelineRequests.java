/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.hostagent;

import static io.argos.server.testing.hostagent.OtlpRequests.attr;
import static io.argos.server.testing.hostagent.OtlpRequests.nanos;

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
import java.util.List;
import java.util.Map;

/**
 * Resources of the host agent's top, check, custom and self pipelines (docs/27 section 3.3.12,
 * ADR-0011 C-343) in the shapes otelcol-contrib 0.166.0 sends them (taken from the real binary with
 * a file exporter): every attribute the collector puts on them, including the pid, command line,
 * executable path and the check URL in {@code httpcheck.error} that the server must never store.
 */
public final class HostPipelineRequests {

  /** A URL a check resource carries only in the error message the server must not read. */
  public static final String SECRET_URL = "http://127.0.0.1:9/argos-seed-check-url?token=s3cr3t";

  private HostPipelineRequests() {}

  /** The resource attributes every pipeline of a host carries. */
  public static List<KeyValue> hostAttributes(
      String hostName, String pipeline, int settingsVersion, String mode) {
    List<KeyValue> a = new ArrayList<>();
    a.add(attr("host.name", hostName));
    a.add(attr("os.type", "linux"));
    a.add(attr("argos.agent.version", "0.166.0"));
    a.add(attr("argos.settings.version", Integer.toString(settingsVersion)));
    a.add(attr("argos.settings.mode", mode));
    if (pipeline != null) {
      a.add(attr("argos.pipeline", pipeline));
    }
    return a;
  }

  /**
   * One process of the {@code top} pipeline: the process scraper's resource with pid, parent pid,
   * executable name and path, command and command line, and its CPU utilisation per state and
   * resident memory.
   */
  public static ResourceMetrics topProcess(
      String hostName,
      Instant at,
      long pid,
      String executable,
      String commandLine,
      double cpuUser,
      double cpuSystem,
      long rssBytes) {
    List<KeyValue> a = hostAttributes(hostName, "top", 3, "remote");
    a.add(attr("process.pid", pid));
    a.add(attr("process.parent_pid", 1));
    if (executable != null) {
      a.add(attr("process.executable.name", executable));
      a.add(attr("process.executable.path", "/opt/argos-seed-bin/" + executable));
    }
    a.add(attr("process.command", commandLine.split(" ", 2)[0]));
    a.add(attr("process.command_line", commandLine));
    a.add(attr("process.owner", "argos-seed-owner"));
    Metric cpu =
        Metric.newBuilder()
            .setName("process.cpu.utilization")
            .setUnit("1")
            .setGauge(
                Gauge.newBuilder()
                    .addDataPoints(number(at, at, cpuUser, attr("state", "user")))
                    .addDataPoints(number(at, at, cpuSystem, attr("state", "system")))
                    .addDataPoints(number(at, at, 0, attr("state", "wait"))))
            .build();
    Metric memory =
        Metric.newBuilder()
            .setName("process.memory.usage")
            .setUnit("By")
            .setSum(
                Sum.newBuilder()
                    .setIsMonotonic(false)
                    .setAggregationTemporality(
                        AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                    .addDataPoints(number(at.minusSeconds(600), at, (double) rssBytes)))
            .build();
    return resource(a, List.of(cpu, memory));
  }

  /**
   * The {@code check} pipeline's metrics of one check: {@code httpcheck.status} one point per
   * status class (1 on the response's class with its code; all 0 without a response), {@code
   * httpcheck.duration} in ms and, without a response, {@code httpcheck.error} whose message names
   * the URL.
   *
   * @param status the response's status code, 0 for a connection error
   */
  public static List<Metric> check(String name, Instant at, int status, long durationMs) {
    Sum.Builder statuses =
        Sum.newBuilder()
            .setIsMonotonic(false)
            .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE);
    for (String cls : List.of("1xx", "2xx", "3xx", "4xx", "5xx")) {
      boolean matched = status > 0 && cls.charAt(0) == Integer.toString(status).charAt(0);
      List<KeyValue> attrs = new ArrayList<>();
      attrs.add(attr("argos.check", name));
      attrs.add(attr("http.method", "GET"));
      attrs.add(attr("http.status_class", cls));
      if (matched) {
        attrs.add(attr("http.status_code", status));
      }
      statuses.addDataPoints(
          number(at.minusSeconds(60), at, matched ? 1 : 0, attrs.toArray(KeyValue[]::new)));
    }
    List<Metric> out = new ArrayList<>();
    out.add(Metric.newBuilder().setName("httpcheck.status").setUnit("1").setSum(statuses).build());
    out.add(
        Metric.newBuilder()
            .setName("httpcheck.duration")
            .setUnit("ms")
            .setGauge(
                Gauge.newBuilder()
                    .addDataPoints(
                        NumberDataPoint.newBuilder()
                            .setTimeUnixNano(nanos(at))
                            .setAsInt(durationMs)
                            .addAttributes(attr("argos.check", name))))
            .build());
    if (status == 0) {
      out.add(
          Metric.newBuilder()
              .setName("httpcheck.error")
              .setUnit("{error}")
              .setSum(
                  Sum.newBuilder()
                      .setIsMonotonic(false)
                      .setAggregationTemporality(
                          AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                      .addDataPoints(
                          number(
                              at.minusSeconds(60),
                              at,
                              1,
                              attr("argos.check", name),
                              attr(
                                  "error.message",
                                  "Get \""
                                      + SECRET_URL
                                      + "\": dial tcp 127.0.0.1:9: connect:"
                                      + " connection refused"))))
              .build());
    }
    return out;
  }

  /** A {@code check} resource of the given checks' metrics. */
  public static ResourceMetrics checks(String hostName, List<Metric> metrics) {
    return resource(hostAttributes(hostName, "check", 3, "remote"), metrics);
  }

  /**
   * The {@code self} pipeline's resource: the collector's internal telemetry as the {@code
   * prometheus} receiver reads it from 127.0.0.1:8888 (otelcol-contrib 0.166.0, level normal).
   *
   * @param logQueueBytes the persistent log queue's size in bytes (capacity 1 MiB)
   * @param failedMetricPoints the metric points the exporter gave up sending so far (cumulative)
   */
  public static ResourceMetrics self(
      String hostName, Instant start, Instant at, long logQueueBytes, long failedMetricPoints) {
    List<KeyValue> a = hostAttributes(hostName, "self", 3, "remote");
    a.add(attr("service.name", "otelcol-contrib"));
    a.add(attr("service.instance.id", "b7f9c3a0-1111-4c4c-8888-000000000001"));
    a.add(attr("service.version", "0.166.0"));
    a.add(attr("server.port", "8888"));
    a.add(attr("url.scheme", "http"));
    List<Metric> m = new ArrayList<>();
    m.add(
        gauge(
            "otelcol_exporter_queue_size",
            number(
                at,
                at,
                (double) logQueueBytes,
                attr("exporter", "otlp_grpc/logs"),
                attr("data_type", "logs")),
            number(at, at, 1, attr("exporter", "otlp_grpc"), attr("data_type", "metrics"))));
    m.add(
        gauge(
            "otelcol_exporter_queue_capacity",
            number(
                at, at, 1_048_576, attr("exporter", "otlp_grpc/logs"), attr("data_type", "logs")),
            number(at, at, 100, attr("exporter", "otlp_grpc"), attr("data_type", "metrics"))));
    m.add(
        counter(
            "otelcol_exporter_send_failed_metric_points",
            number(
                start,
                at,
                (double) failedMetricPoints,
                attr("exporter", "otlp_grpc"),
                attr("server.address", "argos.example.internal"),
                attr("server.port", "4317"),
                attr("error.type", "Unavailable"),
                attr("error.permanent", "false"))));
    m.add(
        counter(
            "otelcol_receiver_refused_metric_points",
            number(start, at, 0, attr("receiver", "hostmetrics"), attr("transport", ""))));
    m.add(gauge("otelcol_process_memory_rss", number(at, at, 83_886_080)));
    m.add(counter("otelcol_process_uptime", number(start, at, 3_600.5)));
    m.add(
        counter(
            "otelcol_exporter_sent_metric_points",
            number(start, at, 123_456, attr("exporter", "otlp_grpc"))));
    m.add(gauge("up", number(at, at, 1)));
    m.add(gauge("scrape_duration_seconds", number(at, at, 0.01)));
    return resource(a, m);
  }

  /**
   * A {@code custom} resource as the otlp or statsd receiver forwards an application's metrics: the
   * application's own resource attributes and no host attributes but the host name the agent adds.
   */
  public static ResourceMetrics custom(
      String hostName, Map<String, String> resource, List<Metric> metrics) {
    List<KeyValue> a = hostAttributes(hostName, "custom", 3, "remote");
    resource.forEach((k, v) -> a.add(attr(k, v)));
    return resource(a, metrics);
  }

  /** A data point with attributes. */
  public static NumberDataPoint number(Instant start, Instant at, double value, KeyValue... attrs) {
    return NumberDataPoint.newBuilder()
        .setStartTimeUnixNano(nanos(start))
        .setTimeUnixNano(nanos(at))
        .setAsDouble(value)
        .addAllAttributes(List.of(attrs))
        .build();
  }

  /** A gauge. */
  public static Metric gauge(String name, NumberDataPoint... points) {
    return Metric.newBuilder()
        .setName(name)
        .setGauge(Gauge.newBuilder().addAllDataPoints(List.of(points)))
        .build();
  }

  /** A cumulative monotonic sum, as the prometheus receiver reads a counter. */
  public static Metric counter(String name, NumberDataPoint... points) {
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

  /** A resource of attributes and metrics in one scope. */
  public static ResourceMetrics resource(List<KeyValue> attributes, List<Metric> metrics) {
    return ResourceMetrics.newBuilder()
        .setResource(Resource.newBuilder().addAllAttributes(attributes))
        .addScopeMetrics(ScopeMetrics.newBuilder().addAllMetrics(metrics))
        .build();
  }
}
