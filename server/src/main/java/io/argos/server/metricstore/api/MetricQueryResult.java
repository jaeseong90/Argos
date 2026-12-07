/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The answer to a {@link MetricQuery} (ADR-0011 C-290).
 *
 * @param name the metric name
 * @param kind the metric's kind, or null when no series matched
 * @param unit the unit, or null
 * @param step the step used
 * @param source {@code raw}, {@code 1m} or {@code 1h} (the store picks it by range, as the APM
 *     queries do)
 * @param timestamps the step starts, shared by every series
 * @param series one per group, in descending order of their last value
 * @param truncated whether groups beyond the limit were cut
 */
public record MetricQueryResult(
    String name,
    MetricKind kind,
    String unit,
    Duration step,
    String source,
    List<Instant> timestamps,
    List<Series> series,
    boolean truncated) {

  /**
   * One result series.
   *
   * @param group the group-by key values (empty without group-by)
   * @param values one per timestamp; null where no point fell into the step
   */
  public record Series(Map<String, String> group, List<Double> values) {}
}
