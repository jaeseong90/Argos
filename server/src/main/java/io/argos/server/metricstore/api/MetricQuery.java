/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One metric query (ADR-0011 C-290): the series of {@code name} that match every filter, each
 * aggregated over time into steps ({@code timeAggregation}), then aggregated across the series of
 * each group ({@code spaceAggregation}, groups by {@code groupBy}; no group-by = one result
 * series).
 *
 * <p>Filters and group-by keys in {@link MetricTags#RESERVED} refer to the series' entity tags;
 * other keys to series labels. Limits (the METRICS lane enforces them and answers 400 beyond): at
 * most 20 filter keys with 32 values each, at most 4 group-by keys, a range inside the retention,
 * at most 500 result series (the rest is cut and {@link MetricQueryResult#truncated()} set).
 *
 * @param name the metric name
 * @param filters tag or label key to accepted values (any of)
 * @param timeAggregation per series within a step
 * @param spaceAggregation across the series of a group
 * @param groupBy keys whose values form the groups
 * @param from start (inclusive)
 * @param to end (exclusive)
 * @param step the step, or null: automatic (at most 300 steps, at least the source's grid)
 */
public record MetricQuery(
    String name,
    Map<String, List<String>> filters,
    Aggregation timeAggregation,
    Aggregation spaceAggregation,
    List<String> groupBy,
    Instant from,
    Instant to,
    Duration step) {

  /** Checks the required parts and copies the collections. */
  public MetricQuery {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(timeAggregation, "timeAggregation");
    Objects.requireNonNull(spaceAggregation, "spaceAggregation");
    Objects.requireNonNull(from, "from");
    Objects.requireNonNull(to, "to");
    filters = filters == null ? Map.of() : Map.copyOf(filters);
    groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
  }
}
