/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * One value of one series (ADR-0011 C-290). The series is {@code (entityId, name, labels)}.
 *
 * @param entityId the entity the series belongs to (registered in the entity catalog first)
 * @param name the metric name ({@link MetricTags#NAME})
 * @param labels the series labels (keys {@link MetricTags#KEY}, not {@link MetricTags#RESERVED}, at
 *     most {@link MetricTags#MAX_LABELS})
 * @param kind gauge or counter (fixed per name: the first point of a name decides)
 * @param unit the unit ({@code ms}, {@code bytes}, {@code percent}, {@code 1} ...), or null
 * @param ts the time of the value (UTC; the store aligns it to its grid)
 * @param value the gauge value, or the counter increase over the interval
 */
public record MetricPoint(
    long entityId,
    String name,
    Map<String, String> labels,
    MetricKind kind,
    String unit,
    Instant ts,
    double value) {

  /** Copies the labels in key order. */
  public MetricPoint {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(ts, "ts");
    labels =
        labels == null || labels.isEmpty()
            ? Map.of()
            : Collections.unmodifiableSortedMap(new TreeMap<>(labels));
  }
}
