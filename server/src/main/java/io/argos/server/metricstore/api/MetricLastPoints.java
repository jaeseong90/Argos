/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;

/**
 * The newest stored point of series (ADR-0011 C-347, docs/27 section 3.1 item 8): a CloudWatch
 * collector that restarts starts its window after what it wrote before, so that a backfill neither
 * writes a point twice (the store keeps every point it is given) nor leaves a gap.
 */
public interface MetricLastPoints {

  /**
   * One series.
   *
   * @param entityId the entity
   * @param name the metric name
   * @param labels the labels
   */
  record Series(long entityId, String name, Map<String, String> labels) {
    public Series {
      labels = Map.copyOf(labels);
    }
  }

  /**
   * The newest point of each series at or after {@code since}; series without one are absent. A
   * failing read is an empty map (the caller then writes from its usual window).
   */
  Map<Series, Instant> newest(Collection<Series> series, Instant since);
}
