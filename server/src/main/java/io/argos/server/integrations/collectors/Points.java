/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricTags;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * The metric points of one collection run of one target (ADR-0011 C-290): gauges as read, counters
 * as increases through {@link CounterDeltas}. Label values longer than {@link
 * MetricTags#MAX_VALUE_LENGTH} are cut; a null label value drops the label; non-finite values are
 * skipped.
 */
public final class Points {

  private final long entityId;
  private final Instant ts;
  private final CounterDeltas counters;
  private final List<MetricPoint> points = new ArrayList<>();

  /**
   * Points of an entity at {@code ts}.
   *
   * @param counters the target's counter baselines
   */
  public Points(long entityId, Instant ts, CounterDeltas counters) {
    this.entityId = entityId;
    this.ts = ts;
    this.counters = counters;
  }

  /**
   * A gauge.
   *
   * @param labels key, value, key, value ...
   */
  public void gauge(String name, String unit, @Nullable Number value, @Nullable String... labels) {
    if (value == null) {
      return;
    }
    double v = value.doubleValue();
    if (!Double.isFinite(v)) {
      return;
    }
    points.add(new MetricPoint(entityId, name, labels(labels), MetricKind.GAUGE, unit, ts, v));
  }

  /**
   * A counter: the increase of the cumulative {@code value} since the previous run (nothing on the
   * first run or after a reset).
   */
  public void counter(
      String name, String unit, @Nullable Number value, @Nullable String... labels) {
    if (value == null) {
      return;
    }
    Map<String, String> l = labels(labels);
    Double increase = counters.increase(key(name, l), value.doubleValue());
    if (increase == null) {
      return;
    }
    points.add(new MetricPoint(entityId, name, l, MetricKind.COUNTER, unit, ts, increase));
  }

  /** The points so far. */
  public List<MetricPoint> list() {
    return List.copyOf(points);
  }

  /** How many points so far. */
  public int size() {
    return points.size();
  }

  /** The counter key of a series. */
  public static String key(String name, Map<String, String> labels) {
    StringBuilder sb = new StringBuilder(name);
    for (Map.Entry<String, String> e : new TreeMap<>(labels).entrySet()) {
      sb.append('\u0000').append(e.getKey()).append('=').append(e.getValue());
    }
    return sb.toString();
  }

  private static Map<String, String> labels(@Nullable String... kv) {
    if (kv == null || kv.length == 0) {
      return Map.of();
    }
    if (kv.length % 2 != 0) {
      throw new IllegalArgumentException("labels come in key, value pairs");
    }
    Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      String k = kv[i];
      String v = kv[i + 1];
      if (k == null || v == null) {
        continue;
      }
      out.put(
          k,
          v.length() > MetricTags.MAX_VALUE_LENGTH
              ? v.substring(0, MetricTags.MAX_VALUE_LENGTH)
              : v);
    }
    return out;
  }
}
