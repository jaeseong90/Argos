/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.api.query.SourceSelector;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricTags;
import io.argos.server.storage.query.TableLevel;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Checks a {@link MetricQuery} against the limits of its contract and plans its storage levels (14
 * §4.24, 13 §6.5). The levels follow the APM queries ({@link SourceSelector}: up to 6 h raw, up to
 * 7 d minute rollups, beyond hour rollups, the last 2 minutes and unaligned edges from finer
 * levels, coarser when older than a retention); the automatic step is the smallest step of the
 * level with at most {@value MetricStoreLimits#AUTO_MAX_STEPS} steps.
 */
final class MetricQueryPlanner {

  private MetricQueryPlanner() {}

  /**
   * Checks the parts that do not need storage.
   *
   * @throws MetricQueryException for a query beyond the limits
   */
  static void validate(MetricQuery q) {
    if (!MetricTags.NAME.matcher(q.name()).matches()) {
      throw MetricQueryException.invalid("The metric name is not valid", "name", "invalid");
    }
    if (q.timeAggregation() == Aggregation.COUNT) {
      throw MetricQueryException.invalid(
          "count is a space aggregation only", "time_aggregation", "unsupported");
    }
    if (q.spaceAggregation() == Aggregation.LAST) {
      throw MetricQueryException.invalid(
          "last is a time aggregation only", "space_aggregation", "unsupported");
    }
    Map<String, List<String>> filters = q.filters();
    if (filters.size() > MetricStoreLimits.MAX_FILTER_KEYS) {
      throw MetricQueryException.limit(
          "A query has at most 20 filter keys", "filters", "too_many_keys");
    }
    for (Map.Entry<String, List<String>> f : filters.entrySet()) {
      String key = f.getKey();
      if (key == null || !MetricTags.KEY.matcher(key).matches()) {
        throw MetricQueryException.invalid("A filter key is not valid", "filters", "invalid_key");
      }
      List<String> values = f.getValue();
      if (values == null || values.isEmpty()) {
        throw MetricQueryException.invalid(
            "A filter needs at least one value", "filters." + key, "empty");
      }
      if (values.size() > MetricStoreLimits.MAX_FILTER_VALUES) {
        throw MetricQueryException.limit(
            "A filter has at most 32 values", "filters." + key, "too_many_values");
      }
      for (String v : values) {
        if (v == null
            || v.isEmpty()
            || v.length() > MetricTags.MAX_VALUE_LENGTH
            || PointValidation.hasControl(v)) {
          throw MetricQueryException.invalid(
              "A filter value is not valid", "filters." + key, "invalid_value");
        }
      }
    }
    List<String> groupBy = q.groupBy();
    if (groupBy.size() > MetricStoreLimits.MAX_GROUP_BY) {
      throw MetricQueryException.limit(
          "A query has at most 4 group-by keys", "group_by", "too_many");
    }
    Set<String> seen = new HashSet<>();
    for (String key : groupBy) {
      if (key == null || !MetricTags.KEY.matcher(key).matches()) {
        throw MetricQueryException.invalid(
            "A group-by key is not valid", "group_by", "invalid_key");
      }
      if (!seen.add(key)) {
        throw MetricQueryException.invalid("A group-by key is repeated", "group_by", "duplicate");
      }
    }
  }

  /**
   * Checks the time aggregation against the metric's kind: counters (increases) add up, so they
   * take {@code sum} (the increase in the step) or {@code avg} (the mean increase per point); min,
   * max and last are for gauges.
   */
  static void checkKind(MetricQuery q, MetricKind kind) {
    if (kind == MetricKind.COUNTER
        && q.timeAggregation() != Aggregation.SUM
        && q.timeAggregation() != Aggregation.AVG) {
      throw MetricQueryException.invalid(
          "A counter takes the time aggregation sum or avg", "time_aggregation", "gauge_only");
    }
  }

  /**
   * Plans the levels and the step.
   *
   * @param request the current request (the ADMIN debug header of 14 §3), or null
   * @throws MetricQueryException for an invalid range or step
   */
  static SourcePlan plan(
      MetricQuery q,
      QuerySources sources,
      SourceSelector.Family family,
      @Nullable HttpServletRequest request) {
    Instant from = q.from();
    Instant to = q.to();
    if (!to.isAfter(from)) {
      throw MetricQueryException.range("to must be after from", "to", "before_from");
    }
    if (Duration.between(from, to).compareTo(SourceSelector.SERIES_MAX) > 0) {
      throw MetricQueryException.range("The time range is longer than allowed", "to", "too_long");
    }
    Instant oldest = sources.now().minus(family.retention().hour());
    if (!to.isAfter(oldest)) {
      throw MetricQueryException.range(
          "The time range is outside the retention", "from", "outside_retention");
    }
    String stepText = null;
    if (q.step() != null) {
      if (!SourceSelector.STEPS.contains(q.step())) {
        throw MetricQueryException.invalid(
            "The step is not supported", "step", "unsupported_value");
      }
      stepText = TimeQueries.stepText(q.step());
    }
    try {
      SourcePlan plan =
          sources.plan(from, to, stepText, SourceSelector.SERIES_MAX, family, request);
      if (q.step() == null) {
        Duration auto = autoStep(plan.level(), from, to);
        if (!auto.equals(plan.step())) {
          plan =
              sources.plan(
                  from, to, TimeQueries.stepText(auto), SourceSelector.SERIES_MAX, family, request);
        }
      }
      return plan;
    } catch (ApiException e) {
      throw MetricQueryException.of(e);
    }
  }

  /**
   * The smallest step of {@link SourceSelector#STEPS} at or above the level's granularity with at
   * most {@value MetricStoreLimits#AUTO_MAX_STEPS} steps (the coarsest step when none has).
   */
  static Duration autoStep(TableLevel level, Instant from, Instant to) {
    return autoStep(level, from, to, null);
  }

  /**
   * The smallest step of {@link SourceSelector#STEPS} at or above the level's granularity and the
   * series' collection interval with at most {@value MetricStoreLimits#AUTO_MAX_STEPS} steps (the
   * coarsest step when none has; ADR-0011 C-345 (2): a bucket finer than the interval is partly
   * empty, and an empty bucket breaks the line).
   *
   * @param interval the collection interval of the series ({@link SeriesIntervals}), or null
   */
  static Duration autoStep(
      TableLevel level, Instant from, Instant to, @Nullable Duration interval) {
    Duration floor = level.granularity();
    if (interval != null && interval.compareTo(floor) > 0) {
      floor = interval;
    }
    Duration chosen = null;
    for (Duration step : SourceSelector.STEPS) {
      if (step.compareTo(floor) < 0) {
        continue;
      }
      chosen = step;
      if (buckets(from, to, step) <= MetricStoreLimits.AUTO_MAX_STEPS) {
        return step;
      }
    }
    return chosen != null ? chosen : SourceSelector.STEPS.get(SourceSelector.STEPS.size() - 1);
  }

  /**
   * The plan of an automatic-step query with the series' collection interval as the finest step
   * (ADR-0011 C-345 (2)); {@code plan} itself for an explicit step, an unknown interval, or when
   * the same step results. A step the selector refuses keeps {@code plan}.
   */
  static SourcePlan withInterval(
      SourcePlan plan,
      MetricQuery q,
      @Nullable Duration interval,
      QuerySources sources,
      SourceSelector.Family family,
      @Nullable HttpServletRequest request) {
    if (q.step() != null || interval == null) {
      return plan;
    }
    Duration auto = autoStep(plan.level(), q.from(), q.to(), interval);
    if (auto.compareTo(plan.step()) <= 0) {
      return plan;
    }
    try {
      return sources.plan(
          q.from(), q.to(), TimeQueries.stepText(auto), SourceSelector.SERIES_MAX, family, request);
    } catch (ApiException e) {
      return plan;
    }
  }

  /** Steps of {@code step} from {@code from} floored to the step up to {@code to} (exclusive). */
  static long buckets(Instant from, Instant to, Duration step) {
    long stepMs = step.toMillis();
    long first = Math.floorDiv(from.toEpochMilli(), stepMs) * stepMs;
    return Math.floorDiv(to.toEpochMilli() - 1 - first, stepMs) + 1;
  }

  /** The result series a plan may return: 500, fewer for steps with more than 380 buckets. */
  static int maxSeries(SourcePlan plan) {
    int byValues = MetricStoreLimits.MAX_RESULT_VALUES / Math.max(1, plan.buckets());
    return Math.max(1, Math.min(MetricStoreLimits.MAX_RESULT_SERIES, byValues));
  }
}
