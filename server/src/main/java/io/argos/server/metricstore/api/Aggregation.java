/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import java.util.Locale;

/**
 * Aggregations of a metric query (ADR-0011 C-290): over time per series, then across series. Over
 * time a counter accepts only {@link #SUM} and {@link #AVG} (its points are increases).
 */
public enum Aggregation {
  AVG,
  MIN,
  MAX,
  SUM,
  /** The last value in the step (time aggregation of gauges only). */
  LAST,
  /** Number of series reporting (space aggregation only). */
  COUNT;

  /** The API name. */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The aggregation of an API name; IllegalArgumentException for an unknown one. */
  public static Aggregation of(String key) {
    return valueOf(key == null ? "" : key.strip().toUpperCase(Locale.ROOT));
  }
}
