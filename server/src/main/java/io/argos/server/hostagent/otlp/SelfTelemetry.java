/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.NumberDataPoint;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.otlp.proto.metrics.v1.ScopeMetrics;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The host agent's own health (docs/27 section 3.3.12, ADR-0011 C-343 (4)): the collector's
 * internal telemetry (Prometheus on 127.0.0.1:8888, scraped by the agent's {@code self} pipeline
 * every 30 s) becomes series on the host entity. The names are those of otelcol-contrib 0.166.0 as
 * its Prometheus endpoint exposes them (taken from the real binary, telemetry level {@code
 * normal}); a {@code _total} suffix and a unit suffix ({@code _bytes}, {@code _seconds}) are
 * tolerated.
 *
 * <ul>
 *   <li>{@code otelcol_exporter_queue_size}, {@code otelcol_exporter_queue_capacity} (label {@code
 *       exporter}, {@code data_type}): {@code host_agent_queue_size} and {@code
 *       host_agent_queue_capacity} with labels {@code exporter} and {@code signal} (metrics, logs
 *       or traces), and {@code host_agent_queue_percent} = size / capacity × 100. A queue sized in
 *       bytes (the persistent log queue) is in bytes on both.
 *   <li>{@code otelcol_exporter_send_failed_metric_points}, {@code _log_records}, {@code _spans}:
 *       {@code host_agent_send_failed{signal}}, a counter of the items the agent gave up sending
 *       (summed over exporters and error types).
 *   <li>{@code otelcol_receiver_refused_metric_points}, {@code _log_records}, {@code _spans}:
 *       {@code host_agent_refused{signal}}, a counter of the items a receiver refused (summed over
 *       receivers).
 *   <li>{@code otelcol_process_memory_rss}: {@code host_agent_memory_bytes}; {@code
 *       otelcol_process_uptime}: {@code host_agent_uptime_seconds}.
 * </ul>
 *
 * Every other metric of the endpoint is ignored. Only the {@code exporter} and {@code data_type}
 * attributes are read for labels; the counters' other attributes (error type, server address) only
 * tell their series apart for the increase and are never stored.
 */
public final class SelfTelemetry {

  /** An exporter name as the collector writes it ({@code otlp_grpc/argos_logs}). */
  static final Pattern EXPORTER = Pattern.compile("[A-Za-z0-9_./-]{1,64}");

  /** Exporters per host and report at most. */
  static final int MAX_EXPORTERS = 16;

  /** Attributes of one counter series read for its identity at most. */
  private static final int MAX_SERIES_ATTRIBUTES = 8;

  private static final int MAX_SERIES = 100_000;

  private final CumulativeBaselines baselines = new CumulativeBaselines(MAX_SERIES);

  private record Queue(String exporter, String signal) {}

  private static final class Gauges {
    double size = Double.NaN;
    double capacity = Double.NaN;
    @Nullable Instant at;
  }

  /** Converts the {@code self} resources of one host report. */
  public List<MetricPoint> convert(long entityId, List<ResourceMetrics> resources, Instant now) {
    List<MetricPoint> out = new ArrayList<>();
    Map<Queue, Gauges> queues =
        new TreeMap<>(
            (a, b) -> {
              int c = a.exporter().compareTo(b.exporter());
              return c != 0 ? c : a.signal().compareTo(b.signal());
            });
    Map<String, Double> failed = new TreeMap<>();
    Map<String, Double> refused = new TreeMap<>();
    Map<String, Instant> failedAt = new TreeMap<>();
    Map<String, Instant> refusedAt = new TreeMap<>();
    for (ResourceMetrics rm : resources) {
      for (ScopeMetrics sm : rm.getScopeMetricsList()) {
        for (Metric m : sm.getMetricsList()) {
          String name = normalise(m.getName());
          switch (name) {
            case "otelcol_exporter_queue_size", "otelcol_exporter_queue_capacity" -> {
              boolean size = name.endsWith("_size");
              for (NumberDataPoint p : Otlp.numbers(m)) {
                Queue q = queue(p.getAttributesList());
                double v = Otlp.value(p);
                if (q == null || !Double.isFinite(v) || v < 0) {
                  continue;
                }
                Gauges g = queues.get(q);
                if (g == null) {
                  if (queues.size() >= MAX_EXPORTERS) {
                    continue;
                  }
                  g = new Gauges();
                  queues.put(q, g);
                }
                Instant t = HostMetricsConverter.time(p, now);
                g.at = g.at == null || t.isAfter(g.at) ? t : g.at;
                if (size) {
                  g.size = v;
                } else {
                  g.capacity = v;
                }
              }
            }
            case "otelcol_process_memory_rss" -> {
              for (NumberDataPoint p : Otlp.numbers(m)) {
                gauge(out, entityId, "host_agent_memory_bytes", "bytes", p, now);
              }
            }
            case "otelcol_process_uptime" -> {
              for (NumberDataPoint p : Otlp.numbers(m)) {
                gauge(out, entityId, "host_agent_uptime_seconds", "s", p, now);
              }
            }
            default -> {
              String signal = signalOf(name, "otelcol_exporter_send_failed_");
              Map<String, Double> sums = failed;
              Map<String, Instant> times = failedAt;
              if (signal == null) {
                signal = signalOf(name, "otelcol_receiver_refused_");
                sums = refused;
                times = refusedAt;
              }
              if (signal == null) {
                continue;
              }
              for (NumberDataPoint p : Otlp.numbers(m)) {
                double v = Otlp.value(p);
                Map<String, String> identity = identity(p.getAttributesList());
                if (!Double.isFinite(v) || v < 0 || identity == null) {
                  continue;
                }
                double inc;
                if (Otlp.isDelta(m)) {
                  inc = v;
                } else {
                  Double d =
                      baselines.increase(
                          entityId,
                          name,
                          identity,
                          p.getStartTimeUnixNano(),
                          p.getTimeUnixNano(),
                          v);
                  if (d == null) {
                    continue;
                  }
                  inc = d;
                }
                sums.merge(signal, inc, Double::sum);
                Instant t = HostMetricsConverter.time(p, now);
                times.merge(signal, t, (a, b) -> b.isAfter(a) ? b : a);
              }
            }
          }
        }
      }
    }
    for (Map.Entry<Queue, Gauges> e : queues.entrySet()) {
      Map<String, String> labels =
          Map.of("exporter", e.getKey().exporter(), "signal", e.getKey().signal());
      Gauges g = e.getValue();
      Instant at = g.at == null ? now : g.at;
      if (!Double.isNaN(g.size)) {
        out.add(
            point(entityId, "host_agent_queue_size", labels, MetricKind.GAUGE, "1", at, g.size));
      }
      if (!Double.isNaN(g.capacity)) {
        out.add(
            point(
                entityId,
                "host_agent_queue_capacity",
                labels,
                MetricKind.GAUGE,
                "1",
                at,
                g.capacity));
      }
      if (!Double.isNaN(g.size) && !Double.isNaN(g.capacity) && g.capacity > 0) {
        out.add(
            point(
                entityId,
                "host_agent_queue_percent",
                labels,
                MetricKind.GAUGE,
                "percent",
                at,
                Math.min(100, 100 * g.size / g.capacity)));
      }
    }
    counters(out, entityId, "host_agent_send_failed", failed, failedAt, now);
    counters(out, entityId, "host_agent_refused", refused, refusedAt, now);
    return out;
  }

  private static void counters(
      List<MetricPoint> out,
      long entityId,
      String name,
      Map<String, Double> sums,
      Map<String, Instant> times,
      Instant now) {
    for (Map.Entry<String, Double> e : sums.entrySet()) {
      out.add(
          point(
              entityId,
              name,
              Map.of("signal", e.getKey()),
              MetricKind.COUNTER,
              "1",
              times.getOrDefault(e.getKey(), now),
              e.getValue()));
    }
  }

  /**
   * The collector's name without a {@code _total} suffix and with the unit suffixes of other
   * exposition settings folded ({@code otelcol_process_uptime_seconds}, {@code
   * otelcol_process_memory_rss_bytes}).
   */
  static String normalise(String name) {
    String n = name.endsWith("_total") ? name.substring(0, name.length() - 6) : name;
    return switch (n) {
      case "otelcol_process_uptime_seconds" -> "otelcol_process_uptime";
      case "otelcol_process_memory_rss_bytes" -> "otelcol_process_memory_rss";
      default -> n;
    };
  }

  /** {@code metrics}, {@code logs} or {@code traces} of a per-signal counter name, else null. */
  static @Nullable String signalOf(String name, String prefix) {
    if (!name.startsWith(prefix)) {
      return null;
    }
    return switch (name.substring(prefix.length())) {
      case "metric_points" -> "metrics";
      case "log_records" -> "logs";
      case "spans" -> "traces";
      default -> null;
    };
  }

  private static @Nullable Queue queue(List<KeyValue> attributes) {
    String exporter = Otlp.attribute(attributes, "exporter");
    if (exporter == null || !EXPORTER.matcher(exporter).matches()) {
      return null;
    }
    String signal = Otlp.attribute(attributes, "data_type");
    if (signal == null) {
      signal = signalOfExporter(exporter);
    }
    if (!signal.equals("metrics") && !signal.equals("logs") && !signal.equals("traces")) {
      return null;
    }
    return new Queue(exporter, signal);
  }

  /** Without {@code data_type}: logs for an exporter named {@code ..._logs}, else metrics. */
  private static String signalOfExporter(String exporter) {
    return exporter.endsWith("_logs") || exporter.endsWith("/logs") ? "logs" : "metrics";
  }

  /** The attributes that tell a counter's series apart (never stored), or null when too many. */
  private static @Nullable Map<String, String> identity(List<KeyValue> attributes) {
    if (attributes.size() > MAX_SERIES_ATTRIBUTES) {
      return null;
    }
    Map<String, String> out = new TreeMap<>();
    for (KeyValue kv : attributes) {
      String v = Otlp.attribute(List.of(kv), kv.getKey());
      if (v != null) {
        out.put(kv.getKey(), v.length() > 128 ? v.substring(0, 128) : v);
      }
    }
    return Map.copyOf(out);
  }

  private static void gauge(
      List<MetricPoint> out,
      long entityId,
      String name,
      String unit,
      NumberDataPoint p,
      Instant now) {
    double v = Otlp.value(p);
    if (Double.isFinite(v) && v >= 0) {
      out.add(
          point(
              entityId,
              name,
              Map.of(),
              MetricKind.GAUGE,
              unit,
              HostMetricsConverter.time(p, now),
              v));
    }
  }

  private static MetricPoint point(
      long entityId,
      String name,
      Map<String, String> labels,
      MetricKind kind,
      String unit,
      Instant at,
      double v) {
    return new MetricPoint(entityId, name, labels, kind, unit, at, v);
  }
}
