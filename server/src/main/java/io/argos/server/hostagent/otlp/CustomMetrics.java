/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricTags;
import io.argos.server.otlp.proto.common.v1.AnyValue;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.AggregationTemporality;
import io.argos.server.otlp.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.argos.server.otlp.proto.metrics.v1.HistogramDataPoint;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.NumberDataPoint;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.otlp.proto.metrics.v1.ScopeMetrics;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The local custom metrics of a host (docs/27 section 3.3.12, ADR-0011 C-343 (3)): what an
 * application on the host sends to the host agent's {@code custom} pipeline (OTLP on 127.0.0.1 or
 * StatsD with DogStatsD tags on 127.0.0.1) becomes series {@code custom_<name>} on the host entity,
 * usable in dashboards and {@code metric_query} alert rules.
 *
 * <ul>
 *   <li>Name: {@code custom_} + the metric name lower-cased, every character other than {@code
 *       a-z}, {@code 0-9} and {@code _} replaced by {@code _}, at most {@value #MAX_NAME_PART}
 *       characters ({@code jobs.queue.depth} gives {@code custom_jobs_queue_depth}).
 *   <li>Labels: the data point attributes, keys sanitised the same way (a leading digit gets {@code
 *       _}, at most 32 characters, a reserved entity tag key such as {@code host} or {@code env}
 *       becomes {@code tag_<key>}), plus the resource's {@code service.name} as {@code
 *       service_name}; values as text without control characters. A point with more than {@value
 *       #MAX_LABELS} labels or a value longer than {@value #MAX_VALUE_CHARS} characters is dropped
 *       and counted.
 *   <li>Kinds: a gauge is a gauge; a delta sum is a counter as is; a cumulative monotonic sum is a
 *       counter of its increases (the first value of a series only sets the baseline); a cumulative
 *       non-monotonic sum (an up-down counter) is a gauge; a histogram or exponential histogram
 *       gives {@code <name>_count} and {@code <name>_sum} counters (increases when cumulative) and
 *       {@code <name>_max} gauge when the point carries a max. Summaries and other types are
 *       dropped and counted.
 * </ul>
 *
 * The metric store bounds the custom series of a host ({@code
 * argos.host-agent.max-custom-series-per-host}, default 1,000) and of all hosts (the host agent's
 * share of the total, the custom names); points beyond are dropped and counted there.
 */
public final class CustomMetrics {

  /** The prefix of every custom metric name. */
  public static final String PREFIX = "custom_";

  /**
   * The longest sanitised name part: {@code custom_} + 115 + {@code _count} stays within the 128
   * characters of a metric name.
   */
  public static final int MAX_NAME_PART = 115;

  /** Labels of one point at most. */
  public static final int MAX_LABELS = 10;

  /** The longest label value. */
  public static final int MAX_VALUE_CHARS = 128;

  /** The label of the resource's {@code service.name}. */
  public static final String SERVICE_LABEL = "service_name";

  /** Drop reason: more than {@value #MAX_LABELS} labels. */
  public static final String TOO_MANY_LABELS = "host_custom_labels";

  /** Drop reason: a label value longer than {@value #MAX_VALUE_CHARS} characters. */
  public static final String VALUE_TOO_LONG = "host_custom_label_too_long";

  /** Drop reason: a summary or another unsupported type, or a name with nothing left. */
  public static final String UNSUPPORTED = "host_custom_unsupported";

  private static final Pattern UNIT = Pattern.compile("[A-Za-z0-9_%/.]{1,32}");
  private static final int MAX_SERIES = 200_000;

  private final CumulativeBaselines baselines = new CumulativeBaselines(MAX_SERIES);

  /**
   * The points of one report.
   *
   * @param points the series values
   * @param dropped data points dropped, by reason ({@value #TOO_MANY_LABELS}, {@value
   *     #VALUE_TOO_LONG}, {@value #UNSUPPORTED})
   */
  public record Result(List<MetricPoint> points, Map<String, Integer> dropped) {}

  /** Converts the {@code custom} resources of one host report. */
  public Result convert(long entityId, List<ResourceMetrics> resources, Instant now) {
    List<MetricPoint> out = new ArrayList<>();
    Map<String, Integer> dropped = new TreeMap<>();
    for (ResourceMetrics rm : resources) {
      String service = value(Otlp.attribute(rm.getResource().getAttributesList(), "service.name"));
      for (ScopeMetrics sm : rm.getScopeMetricsList()) {
        for (Metric m : sm.getMetricsList()) {
          convert(entityId, m, service, now, out, dropped);
        }
      }
    }
    return new Result(out, dropped);
  }

  private void convert(
      long entityId,
      Metric m,
      @Nullable String service,
      Instant now,
      List<MetricPoint> out,
      Map<String, Integer> dropped) {
    String name = name(m.getName());
    int points = Otlp.dataPoints(m);
    if (name == null) {
      count(dropped, UNSUPPORTED, points);
      return;
    }
    String unit = unit(m.getUnit());
    switch (m.getDataCase()) {
      case GAUGE -> {
        for (NumberDataPoint p : m.getGauge().getDataPointsList()) {
          Map<String, String> labels = labels(p.getAttributesList(), service, dropped);
          if (labels != null) {
            add(out, entityId, name, labels, MetricKind.GAUGE, unit, time(p, now), Otlp.value(p));
          }
        }
      }
      case SUM -> {
        boolean delta =
            m.getSum().getAggregationTemporality()
                == AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA;
        boolean monotonic = m.getSum().getIsMonotonic();
        for (NumberDataPoint p : m.getSum().getDataPointsList()) {
          Map<String, String> labels = labels(p.getAttributesList(), service, dropped);
          if (labels == null) {
            continue;
          }
          double v = Otlp.value(p);
          Instant at = time(p, now);
          if (delta) {
            add(out, entityId, name, labels, MetricKind.COUNTER, unit, at, v);
          } else if (monotonic) {
            Double inc =
                baselines.increase(
                    entityId, name, labels, p.getStartTimeUnixNano(), p.getTimeUnixNano(), v);
            if (inc != null) {
              add(out, entityId, name, labels, MetricKind.COUNTER, unit, at, inc);
            }
          } else {
            add(out, entityId, name, labels, MetricKind.GAUGE, unit, at, v);
          }
        }
      }
      case HISTOGRAM -> {
        boolean delta =
            m.getHistogram().getAggregationTemporality()
                == AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA;
        for (HistogramDataPoint p : m.getHistogram().getDataPointsList()) {
          Map<String, String> labels = labels(p.getAttributesList(), service, dropped);
          if (labels != null) {
            histogram(
                out,
                entityId,
                name,
                labels,
                unit,
                delta,
                p.getStartTimeUnixNano(),
                p.getTimeUnixNano(),
                p.getCount(),
                p.hasSum() ? p.getSum() : Double.NaN,
                p.hasMax() ? p.getMax() : Double.NaN,
                now);
          }
        }
      }
      case EXPONENTIAL_HISTOGRAM -> {
        boolean delta =
            m.getExponentialHistogram().getAggregationTemporality()
                == AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA;
        for (ExponentialHistogramDataPoint p : m.getExponentialHistogram().getDataPointsList()) {
          Map<String, String> labels = labels(p.getAttributesList(), service, dropped);
          if (labels != null) {
            histogram(
                out,
                entityId,
                name,
                labels,
                unit,
                delta,
                p.getStartTimeUnixNano(),
                p.getTimeUnixNano(),
                p.getCount(),
                p.hasSum() ? p.getSum() : Double.NaN,
                p.hasMax() ? p.getMax() : Double.NaN,
                now);
          }
        }
      }
      default -> count(dropped, UNSUPPORTED, points);
    }
  }

  private void histogram(
      List<MetricPoint> out,
      long entityId,
      String name,
      Map<String, String> labels,
      @Nullable String unit,
      boolean delta,
      long start,
      long time,
      long count,
      double sum,
      double max,
      Instant now) {
    Instant at = time(time, now);
    String countName = name + "_count";
    String sumName = name + "_sum";
    double c = count < 0 ? Double.NaN : count;
    if (delta) {
      add(out, entityId, countName, labels, MetricKind.COUNTER, "1", at, c);
      if (!Double.isNaN(sum)) {
        add(out, entityId, sumName, labels, MetricKind.COUNTER, unit, at, sum);
      }
    } else {
      Double incCount = baselines.increase(entityId, countName, labels, start, time, c);
      if (incCount != null) {
        add(out, entityId, countName, labels, MetricKind.COUNTER, "1", at, incCount);
      }
      if (!Double.isNaN(sum)) {
        Double incSum = baselines.increase(entityId, sumName, labels, start, time, sum);
        if (incSum != null) {
          add(out, entityId, sumName, labels, MetricKind.COUNTER, unit, at, incSum);
        }
      }
    }
    if (!Double.isNaN(max)) {
      add(out, entityId, name + "_max", labels, MetricKind.GAUGE, unit, at, max);
    }
  }

  private static void add(
      List<MetricPoint> out,
      long entityId,
      String name,
      Map<String, String> labels,
      MetricKind kind,
      @Nullable String unit,
      Instant at,
      double v) {
    if (Double.isFinite(v)) {
      out.add(new MetricPoint(entityId, name, labels, kind, unit, at, v));
    }
  }

  /** {@code custom_<sanitised name>}, or null when nothing is left. */
  static @Nullable String name(String metric) {
    String part = sanitise(metric, MAX_NAME_PART);
    if (part.isEmpty() || part.chars().allMatch(c -> c == '_')) {
      return null;
    }
    return PREFIX + part;
  }

  /**
   * The labels of a point, or null (counted) when it has too many or a value too long. Attributes
   * whose key or value has nothing left are left out.
   */
  static @Nullable Map<String, String> labels(
      List<KeyValue> attributes, @Nullable String service, Map<String, Integer> dropped) {
    Map<String, String> labels = new LinkedHashMap<>();
    if (service != null) {
      if (service.length() > MAX_VALUE_CHARS) {
        count(dropped, VALUE_TOO_LONG, 1);
        return null;
      }
      labels.put(SERVICE_LABEL, service);
    }
    for (KeyValue kv : attributes) {
      String key = key(kv.getKey());
      if (key == null || labels.containsKey(key)) {
        continue;
      }
      String v = value(text(kv.getValue()));
      if (v == null) {
        continue;
      }
      if (v.length() > MAX_VALUE_CHARS) {
        count(dropped, VALUE_TOO_LONG, 1);
        return null;
      }
      labels.put(key, v);
      if (labels.size() > MAX_LABELS) {
        count(dropped, TOO_MANY_LABELS, 1);
        return null;
      }
    }
    return labels;
  }

  /** A label key: sanitised, a leading digit prefixed with {@code _}, reserved keys as tag_. */
  static @Nullable String key(String attribute) {
    String k = sanitise(attribute, 32);
    if (k.isEmpty() || k.chars().allMatch(c -> c == '_')) {
      return null;
    }
    if (Character.isDigit(k.charAt(0))) {
      k = ("_" + k).substring(0, Math.min(32, k.length() + 1));
    }
    if (MetricTags.RESERVED.contains(k) || k.equals(SERVICE_LABEL)) {
      k = ("tag_" + k).substring(0, Math.min(32, k.length() + 4));
    }
    return MetricTags.KEY.matcher(k).matches() ? k : null;
  }

  private static String sanitise(String s, int max) {
    String lower = s.toLowerCase(Locale.ROOT);
    StringBuilder b = new StringBuilder(Math.min(lower.length(), max));
    for (int i = 0; i < lower.length() && b.length() < max; i++) {
      char c = lower.charAt(i);
      b.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' ? c : '_');
    }
    return b.toString();
  }

  /** A value as one-line text (control characters dropped), or null when empty. */
  static @Nullable String value(@Nullable String s) {
    if (s == null) {
      return null;
    }
    StringBuilder b = new StringBuilder(Math.min(s.length(), MAX_VALUE_CHARS + 1));
    for (int i = 0; i < s.length() && b.length() <= MAX_VALUE_CHARS; i++) {
      char c = s.charAt(i);
      if (c < 0x20 || c == 0x7f || (c >= 0x80 && c < 0xa0) || c == 0x2028 || c == 0x2029) {
        continue;
      }
      b.append(c);
    }
    String out = b.toString().strip();
    return out.isEmpty() ? null : out;
  }

  private static @Nullable String text(AnyValue v) {
    return switch (v.getValueCase()) {
      case STRING_VALUE -> v.getStringValue();
      case INT_VALUE -> Long.toString(v.getIntValue());
      case DOUBLE_VALUE -> Double.toString(v.getDoubleValue());
      case BOOL_VALUE -> Boolean.toString(v.getBoolValue());
      default -> null;
    };
  }

  private static @Nullable String unit(String unit) {
    if (unit == null || unit.isEmpty() || !UNIT.matcher(unit).matches()) {
      return null;
    }
    return unit;
  }

  private static Instant time(NumberDataPoint p, Instant now) {
    return HostMetricsConverter.time(p, now);
  }

  private static Instant time(long nanos, Instant now) {
    if (nanos <= 0) {
      return now;
    }
    Instant t = Instant.ofEpochSecond(nanos / 1_000_000_000L, nanos % 1_000_000_000L);
    if (t.isBefore(now.minus(Duration.ofMinutes(10))) || t.isAfter(now.plusSeconds(60))) {
      return now;
    }
    return t;
  }

  private static void count(Map<String, Integer> dropped, String reason, int n) {
    if (n > 0) {
      dropped.merge(reason, n, Integer::sum);
    }
  }
}
