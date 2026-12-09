/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Collects the metric points of one item run and writes them in one batch; NaN and infinite values
 * are left out. Every point of a run carries the run's grid slot (docs/24 section 5.2).
 */
public final class Points {

  private final Instant ts;
  private final List<MetricPoint> points = new ArrayList<>();

  /** Points at {@code ts}. */
  public Points(Instant ts) {
    this.ts = ts;
  }

  /** A gauge. */
  public Points gauge(long entityId, String name, @Nullable String unit, double value) {
    return add(entityId, name, Map.of(), MetricKind.GAUGE, unit, value);
  }

  /** A gauge with labels. */
  public Points gauge(
      long entityId, String name, Map<String, String> labels, @Nullable String unit, double value) {
    return add(entityId, name, labels, MetricKind.GAUGE, unit, value);
  }

  /** A counter increase. */
  public Points counter(
      long entityId, String name, Map<String, String> labels, @Nullable String unit, double value) {
    return add(entityId, name, labels, MetricKind.COUNTER, unit, value);
  }

  /** Any point. */
  public Points add(
      long entityId,
      String name,
      Map<String, String> labels,
      MetricKind kind,
      @Nullable String unit,
      double value) {
    if (!Double.isNaN(value) && !Double.isInfinite(value)) {
      points.add(new MetricPoint(entityId, name, labels, kind, unit, ts, value));
    }
    return this;
  }

  /** Number of points. */
  public int size() {
    return points.size();
  }

  /**
   * Writes the points; returns the number dropped by the store's series caps (docs/24 section 9.2).
   */
  public int write(MetricSink sink) {
    if (points.isEmpty()) {
      return 0;
    }
    MetricSink.WriteResult r = sink.write(List.copyOf(points));
    points.clear();
    return r.droppedByCap();
  }
}
