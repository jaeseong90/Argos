/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.metricstore;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The request and response types of the metrics API (14 §4.24, ADR-0011 C-290, C-295 (2)): {@code
 * POST /api/v1/metrics/query}, {@code GET /api/v1/metrics/names}, {@code /tag-keys}, {@code
 * /tag-values}.
 */
public final class MetricQueryViews {

  private MetricQueryViews() {}

  /**
   * A query request: 1 to 10 queries over one time range.
   *
   * @param from range start (ISO-8601 UTC)
   * @param to range end, exclusive, at most 366 days after {@code from}
   * @param step 10s, 30s, 1m, 5m, 15m, 30m, 1h, 3h, 6h, 12h or 1d; absent: automatic (at most 300
   *     steps, at least the source's grid and the series' collection interval, ADR-0011 C-345 (2))
   * @param queries the queries
   */
  @Schema(name = "MetricQueryRequest")
  public record Request(
      @JsonProperty("from")
          @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Range start, ISO-8601 UTC",
              example = "2026-12-07T09:00:00Z")
          String from,
      @JsonProperty("to")
          @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Range end, exclusive, at most 366 days after from")
          String to,
      @JsonProperty("step")
          @Schema(
              description =
                  "10s, 30s, 1m, 5m, 15m, 30m, 1h, 3h, 6h, 12h or 1d; absent: automatic (at most"
                      + " 300 steps, never finer than the interval the series are collected at)")
          @Nullable String step,
      @JsonProperty("queries")
          @Schema(requiredMode = RequiredMode.REQUIRED, description = "1 to 10 queries")
          List<QueryItem> queries) {}

  /**
   * One query.
   *
   * @param id the caller's id of the query, echoed in its result (1 to 32 characters {@code
   *     [A-Za-z0-9_-]}); absent: its position
   * @param name the metric name
   * @param filters tag or label key to accepted values (any of); reserved keys (env, team, service,
   *     instance, host, db_instance, db_vendor, version, device, device_namespace, device_vendor,
   *     device_type, interface) are entity tags, other keys series labels. At most 20 keys with 32
   *     values each
   * @param timeAggregation per series within a step: avg (default), sum, min, max, last (min, max
   *     and last for gauges only)
   * @param spaceAggregation across the series of a group: avg (default), sum, min, max, count
   * @param groupBy at most 4 keys whose values form the groups
   */
  @Schema(name = "MetricQueryItem")
  public record QueryItem(
      @JsonProperty("id") @Nullable String id,
      @JsonProperty("name")
          @Schema(requiredMode = RequiredMode.REQUIRED, description = "The metric name")
          String name,
      @JsonProperty("filters") @Nullable Map<String, List<String>> filters,
      @JsonProperty("time_aggregation")
          @Schema(allowableValues = {"avg", "sum", "min", "max", "last"})
          @Nullable String timeAggregation,
      @JsonProperty("space_aggregation")
          @Schema(allowableValues = {"avg", "sum", "min", "max", "count"})
          @Nullable String spaceAggregation,
      @JsonProperty("group_by") @Nullable List<String> groupBy) {}

  /**
   * The answer to a query request: one result per query, in request order.
   *
   * @param results the results
   */
  @Schema(name = "MetricQueryResponse")
  public record Response(List<Result> results) {}

  /**
   * The result of one query: either the series or an error.
   *
   * @param id the query's id
   * @param name the metric name
   * @param kind {@code gauge} or {@code counter}; null when nothing matched
   * @param unit the unit, or null
   * @param source {@code raw}, {@code 1m} or {@code 1h} (the level the range is read from; the
   *     envelope's meta.source says {@code mixed} when the live tail or unaligned edges come from
   *     finer levels)
   * @param stepSeconds the step
   * @param timestamps the step starts, shared by every series
   * @param series one per group, in descending order of their last value (at most 500)
   * @param truncated whether groups beyond the limit were cut
   * @param seriesRead the series matched before grouping
   * @param warnings points of this metric the store dropped in the last 24 hours
   * @param error why this query was not run, or null
   */
  @Schema(name = "MetricQueryResult")
  public record Result(
      String id,
      @ArgosUntrusted String name,
      @Nullable String kind,
      @Nullable String unit,
      @Nullable String source,
      @JsonProperty("step_seconds") long stepSeconds,
      List<Instant> timestamps,
      List<Series> series,
      boolean truncated,
      @JsonProperty("series_read") int seriesRead,
      List<Warning> warnings,
      @Nullable QueryError error) {}

  /**
   * One result series.
   *
   * @param group the group-by key values (empty without group-by; an empty value: the series has no
   *     such tag or label)
   * @param values one per timestamp; null where no point fell into the step (never 0)
   */
  @Schema(name = "MetricQuerySeries")
  public record Series(@ArgosUntrusted Map<String, String> group, List<@Nullable Double> values) {}

  /**
   * A warning: points of the metric were dropped in the last 24 hours.
   *
   * @param code {@code series_dropped}
   * @param reason {@code cap_entity} (2,000 series per entity), {@code cap_name} (50,000 per name),
   *     {@code cap_total} (200,000 in all), {@code name_limit}, {@code kind_conflict}, {@code
   *     invalid_*}, {@code queue_full}, {@code write_failed}, {@code store_unavailable}
   * @param points the dropped points in the last 24 hours
   * @param lastAt the last drop
   */
  @Schema(name = "MetricQueryWarning")
  public record Warning(
      String code, String reason, long points, @JsonProperty("last_at") Instant lastAt) {}

  /**
   * Why one query of a request was not run (the others still are).
   *
   * @param code the error code ({@code invalid_request}, {@code limit_exceeded})
   * @param message a fixed server text
   * @param field the field ({@code queries[i].name}, {@code queries[i].filters} ...)
   * @param reason a snake_case reason ({@code too_many_series}, {@code gauge_only} ...)
   */
  @Schema(name = "MetricQueryError")
  public record QueryError(String code, String message, String field, String reason) {}

  /**
   * A metric name of the catalog.
   *
   * @param name the name
   * @param kind {@code gauge} or {@code counter}
   * @param unit the unit, or null
   * @param entityKind the kind of entities reporting it ({@code instance} for the agents' metrics)
   * @param seriesCount the series the caller may see
   * @param droppedPoints24h points of the name the store dropped in the last 24 hours
   */
  @Schema(name = "MetricCatalogName")
  public record Name(
      @ArgosUntrusted String name,
      String kind,
      @Nullable String unit,
      @JsonProperty("entity_kind") String entityKind,
      @JsonProperty("series_count") long seriesCount,
      @JsonProperty("dropped_points_24h") long droppedPoints24h) {}

  /**
   * A tag or label key of a metric.
   *
   * @param key the key
   * @param reserved whether it is a reserved entity tag key (env, team, ...) rather than a label
   */
  @Schema(name = "MetricTagKey")
  public record TagKey(@ArgosUntrusted String key, boolean reserved) {}
}
