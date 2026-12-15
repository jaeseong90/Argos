/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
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
 * The local HTTP checks of a host (docs/27 section 3.3.12, ADR-0011 C-343 (2)): the resources of
 * the host agent's {@code check} pipeline (the collector's {@code httpcheck} receiver, every 30 s,
 * 10 s timeout) become three series per check on the host entity, label {@code check} = the check
 * name the agent put in the data point attribute {@value #CHECK_ATTRIBUTE}:
 *
 * <ul>
 *   <li>{@code host_http_check_up}: 1 when the last response's status is 100 to 399, else 0 (a 4xx
 *       or 5xx response, or no response: connection refused, timeout, TLS failure);
 *   <li>{@code host_http_check_status}: the last response's status code, 0 when there was no
 *       response;
 *   <li>{@code host_http_check_duration_ms}: how long the request took.
 * </ul>
 *
 * <p>The receiver's {@code httpcheck.status} is one point per status class with 1 on the class of
 * the response and its {@code http.status_code}; all 0 and no code when the request failed. Its
 * {@code httpcheck.error} names the URL in its message and is never read; nor is {@code http.url}
 * (the agent deletes it, a server never stores a check's URL). Points without a valid check name
 * are dropped; at most {@value #MAX_CHECKS} checks per host and report.
 */
public final class HttpChecks {

  /** Data point attribute: the check name. */
  public static final String CHECK_ATTRIBUTE = "argos.check";

  /** A check name (the agent's {@code --http-check <name>=<url>}). */
  public static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,31}");

  /** Checks per host and report at most (the agent's 20). */
  public static final int MAX_CHECKS = 20;

  private static final String STATUS = "status";
  private static final String DURATION = "duration";

  private HttpChecks() {}

  /**
   * The points of one report.
   *
   * @param points the series values
   * @param dropped data points without a valid check name or beyond {@value #MAX_CHECKS} checks
   */
  public record Result(List<MetricPoint> points, int dropped) {}

  private static final class Check {
    boolean statusSeen;
    int status;
    double duration = Double.NaN;
    @Nullable Instant at;

    void time(Instant t) {
      at = at == null || t.isAfter(at) ? t : at;
    }
  }

  /** Converts the {@code check} resources of one host report. */
  public static Result convert(long entityId, List<ResourceMetrics> resources, Instant now) {
    Map<String, Check> checks = new TreeMap<>();
    int dropped = 0;
    for (ResourceMetrics rm : resources) {
      for (ScopeMetrics sm : rm.getScopeMetricsList()) {
        for (Metric m : sm.getMetricsList()) {
          String kind = kind(m.getName());
          if (kind == null) {
            continue;
          }
          for (NumberDataPoint p : Otlp.numbers(m)) {
            String name = Otlp.attribute(p.getAttributesList(), CHECK_ATTRIBUTE);
            if (name == null || !NAME.matcher(name).matches()) {
              dropped++;
              continue;
            }
            Check c = checks.get(name);
            if (c == null) {
              if (checks.size() >= MAX_CHECKS) {
                dropped++;
                continue;
              }
              c = new Check();
              checks.put(name, c);
            }
            double v = Otlp.value(p);
            if (!Double.isFinite(v)) {
              continue;
            }
            c.time(HostMetricsConverter.time(p, now));
            if (kind.equals(DURATION)) {
              c.duration = Math.max(0, v);
            } else {
              c.statusSeen = true;
              if (v >= 1) {
                int code = statusCode(Otlp.attribute(p.getAttributesList(), "http.status_code"));
                if (code > 0) {
                  c.status = code;
                }
              }
            }
          }
        }
      }
    }
    List<MetricPoint> out = new ArrayList<>();
    for (Map.Entry<String, Check> e : checks.entrySet()) {
      Check c = e.getValue();
      Instant at = c.at == null ? now : c.at;
      Map<String, String> labels = Map.of("check", e.getKey());
      if (c.statusSeen) {
        out.add(gauge(entityId, "host_http_check_up", labels, "1", at, up(c.status) ? 1 : 0));
        out.add(gauge(entityId, "host_http_check_status", labels, "1", at, c.status));
      }
      if (!Double.isNaN(c.duration)) {
        out.add(gauge(entityId, "host_http_check_duration_ms", labels, "ms", at, c.duration));
      }
    }
    return new Result(out, dropped);
  }

  /** Whether a status code counts as up: 100 to 399. */
  public static boolean up(int status) {
    return status >= 100 && status < 400;
  }

  /** {@code status}, {@code duration} or null for the other metrics of the receiver. */
  private static @Nullable String kind(String metric) {
    return switch (metric) {
      case "httpcheck.status", "http_check.status" -> STATUS;
      case "httpcheck.duration", "http_check.duration" -> DURATION;
      default -> null;
    };
  }

  private static int statusCode(@Nullable String value) {
    if (value == null) {
      return 0;
    }
    try {
      int code = Integer.parseInt(value.strip());
      return code >= 100 && code <= 599 ? code : 0;
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static MetricPoint gauge(
      long entityId, String name, Map<String, String> labels, String unit, Instant at, double v) {
    return new MetricPoint(entityId, name, labels, MetricKind.GAUGE, unit, at, v);
  }
}
