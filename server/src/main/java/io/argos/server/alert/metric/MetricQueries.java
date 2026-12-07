/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.metric;

import io.argos.server.alert.rule.RuleSpec.MetricQuerySpec;
import io.argos.server.ingest.hash.Xxh3;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The pure parts of a {@code metric_query} rule's evaluation (ADR-0011 C-292, C-295 (3)): the
 * {@link MetricQuery} of one evaluation, the value of each group over the rule window, and the unit
 * key and display text of a group.
 *
 * <p>Evaluation: the store aggregates each series per step ({@code time_aggregation}) and the
 * series of each group per step ({@code space_aggregation}); the value of a group is its steps over
 * the window reduced by the time aggregation again (avg: the mean of the steps with a value, min,
 * max, sum, last: the last step with a value). A group without any step value in the window has no
 * value (the rule's {@code no_data} policy applies to it).
 */
public final class MetricQueries {

  /** The unit key of a rule without group-by (one unit). */
  public static final String SINGLE_UNIT = "query";

  /** The prefix of a group's unit key ({@code group:<16 hex digits>}). */
  public static final String GROUP_PREFIX = "group:";

  /** Characters of a group's display text at most ({@code alert_events.target_name}). */
  public static final int MAX_TEXT_CHARS = 256;

  private MetricQueries() {}

  /**
   * One group of an evaluation.
   *
   * @param group the group-by key values (empty without group-by), in the rule's group-by order
   * @param value the group's value over the window, or null: no value in the window
   */
  public record Group(Map<String, String> group, Double value) {

    /** Copies the group in the order given. */
    public Group {
      group = Collections.unmodifiableMap(new LinkedHashMap<>(group));
    }
  }

  /** The query of one evaluation at {@code nowMs}: the window before it, automatic step. */
  public static MetricQuery request(MetricQuerySpec q, Duration window, long nowMs) {
    Instant to = Instant.ofEpochMilli(nowMs);
    return new MetricQuery(
        q.name(),
        q.filters(),
        q.timeAggregation(),
        q.spaceAggregation(),
        q.groupBy(),
        to.minus(window),
        to,
        null);
  }

  /** The groups of a result with their value over the window, in the result's order. */
  public static List<Group> groups(MetricQueryResult r, MetricQuerySpec q) {
    List<Group> out = new ArrayList<>(r.series().size());
    for (MetricQueryResult.Series s : r.series()) {
      out.add(new Group(ordered(s.group(), q.groupBy()), reduce(s.values(), q.timeAggregation())));
    }
    return out;
  }

  /**
   * The steps of one series reduced by {@code a} (null values skipped); null when no step has a
   * value. COUNT (a space aggregation only) counts the steps with a value.
   */
  public static Double reduce(List<Double> values, Aggregation a) {
    double acc = 0;
    int n = 0;
    Double last = null;
    double min = Double.POSITIVE_INFINITY;
    double max = Double.NEGATIVE_INFINITY;
    for (Double v : values) {
      if (v == null || !Double.isFinite(v)) {
        continue;
      }
      n++;
      acc += v;
      last = v;
      min = Math.min(min, v);
      max = Math.max(max, v);
    }
    if (n == 0) {
      return null;
    }
    return switch (a) {
      case AVG -> acc / n;
      case SUM -> acc;
      case MIN -> min;
      case MAX -> max;
      case LAST -> last;
      case COUNT -> (double) n;
    };
  }

  /** The group's values in the group-by order (keys outside it after, sorted). */
  public static Map<String, String> ordered(Map<String, String> group, List<String> groupBy) {
    Map<String, String> out = new LinkedHashMap<>();
    if (group == null) {
      return out;
    }
    for (String k : groupBy) {
      String v = group.get(k);
      out.put(k, v == null ? "" : v);
    }
    new TreeMap<>(group).forEach(out::putIfAbsent);
    return out;
  }

  /**
   * The unit key of a group: {@value #SINGLE_UNIT} without group-by, else {@code group:} and the
   * xxh3 of the sorted {@code key=value} pairs as 16 hexadecimal digits (it fits {@code
   * alert_states.unit_key VARCHAR(64)} whatever the values).
   */
  public static String unitKey(Map<String, String> group) {
    if (group.isEmpty()) {
      return SINGLE_UNIT;
    }
    StringBuilder b = new StringBuilder();
    for (Map.Entry<String, String> e : new TreeMap<>(group).entrySet()) {
      b.append(e.getKey()).append('\u0000').append(e.getValue()).append('\u0001');
    }
    return GROUP_PREFIX + String.format(Locale.ROOT, "%016x", Xxh3.hash64(b.toString()));
  }

  /** Whether {@code unitKey} is a metric query unit. */
  public static boolean isUnitKey(String unitKey) {
    return SINGLE_UNIT.equals(unitKey) || unitKey.startsWith(GROUP_PREFIX);
  }

  /**
   * The display text of a group: {@code key=value} pairs joined by {@code ", "} in the group-by
   * order, at most {@value #MAX_TEXT_CHARS} characters; the metric name without group-by.
   */
  public static String text(Map<String, String> group, String metricName) {
    if (group.isEmpty()) {
      return metricName;
    }
    StringBuilder b = new StringBuilder();
    for (Map.Entry<String, String> e : group.entrySet()) {
      if (b.length() > 0) {
        b.append(", ");
      }
      b.append(e.getKey()).append('=').append(e.getValue());
    }
    return b.length() <= MAX_TEXT_CHARS ? b.toString() : b.substring(0, MAX_TEXT_CHARS);
  }

  /**
   * A value with the queried metric's unit, for messages: {@code ms}, {@code s}, {@code bytes} and
   * any other unit after the number; {@code percent} as {@code %}; {@code 1} or none as the bare
   * number.
   */
  public static String format(Double value, String unit) {
    if (value == null) {
      return null;
    }
    double v = value;
    String number =
        v == Math.rint(v) && Math.abs(v) < 1e15
            ? String.format(Locale.ROOT, "%.0f", v)
            : Math.abs(v) >= 100
                ? String.format(Locale.ROOT, "%.1f", v)
                : String.format(Locale.ROOT, "%.3g", v);
    if (unit == null || unit.isBlank() || unit.equals("1")) {
      return number;
    }
    if (unit.equals("percent") || unit.equals("%")) {
      return number + "%";
    }
    return number + " " + unit;
  }
}
