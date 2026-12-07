/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import java.util.List;

/**
 * Writes points to the generic metric store (ADR-0011 C-290). Implemented by the METRICS lane;
 * thread-safe; never blocks the caller on ClickHouse (buffered, flushed by the store's writer) and
 * never throws for invalid points: they are dropped and counted.
 */
public interface MetricSink {

  /** Accepts a batch and says how many points were kept. */
  WriteResult write(List<MetricPoint> points);

  /**
   * The outcome of one write.
   *
   * @param accepted points kept
   * @param droppedInvalid points with an invalid name, label, unknown entity or non-finite value
   * @param droppedByCap points of new series over the cardinality caps (per entity, per metric name
   *     prefix); counted in the store's self-metrics and shown in the UI, never silent
   */
  record WriteResult(int accepted, int droppedInvalid, int droppedByCap) {}
}
