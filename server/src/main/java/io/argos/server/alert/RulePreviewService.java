/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert;

import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.metric.ClickHouseProvider;
import io.argos.server.alert.metric.MetricQueries;
import io.argos.server.alert.metric.MetricRequest;
import io.argos.server.alert.metric.MetricValue;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.SourceSelector;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.storage.query.QueryExecutor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/**
 * The preview of a rule (14 §4.13 {@code POST /alerts/rules/preview}, F-S06): the rule's metric
 * over the last days replayed through {@link ClickHouseProvider} (the minute rollups the engine
 * reads for long windows) and the firings the condition would have caused.
 *
 * <p>The range is cut into consecutive buckets of {@code step}: the rule window rounded up to whole
 * minutes, at least {@code days × 1440 / MAX_POINTS} minutes, so a preview costs at most {@value
 * #MAX_POINTS} rollup queries. Each bucket's value is the metric over that bucket (a window shorter
 * than the step is therefore smoothed). A bucket breaches when it has a value, a request metric has
 * at least {@code min_samples} requests and the value meets the warn threshold (or the critical one
 * without warn); a run of breaching buckets fires when it lasts at least {@code for}. The firing
 * starts {@code for} after the run starts and ends with the run.
 *
 * <p>Metrics that the rollups do not hold (registry, server self metrics, events, batch elapsed
 * time) have no preview: {@code 400 invalid_request} with {@code metric/preview_unsupported}.
 *
 * <p>A {@code metric_query} rule (ADR-0011 C-295 (3)) is previewed with one query of the generic
 * metric store ({@link MetricQueryService}, with the requesting user's principal: only the series
 * of entities the user may see) over the range in buckets of {@code step} (the rule window rounded
 * up to whole minutes, at least {@code days × 1440 / }{@value #MAX_METRIC_POINTS} minutes, then up
 * to the next step the store accepts, see {@link #metricStep}), each bucket aggregated as the rule
 * aggregates its window. Each group's buckets breach and fire as above; the values of the {@value
 * #MAX_PREVIEW_GROUPS} groups with the highest last values are returned (the store orders them),
 * the firings of every group (at most {@value #MAX_PREVIEW_FIRINGS}). A query the store refuses
 * answers {@code 400 invalid_request} with {@code query/invalid_query}; a store failure {@code 503
 * storage_unavailable}.
 */
public class RulePreviewService {

  /** Buckets (and rollup queries) of a preview at most. */
  public static final int MAX_POINTS = 336;

  /** Days a preview covers at most (14 §4.13 {@code days: 7}). */
  public static final int MAX_DAYS = 7;

  /** Time a preview may take before it answers {@code 504 query_timeout}. */
  public static final Duration DEADLINE = Duration.ofSeconds(25);

  /** Buckets of a metric query preview at most (the metric store's automatic step limit). */
  public static final int MAX_METRIC_POINTS = 300;

  /** Groups whose values a metric query preview returns at most. */
  public static final int MAX_PREVIEW_GROUPS = 20;

  /** Firings a metric query preview returns at most (over every group). */
  public static final int MAX_PREVIEW_FIRINGS = 1_000;

  private final Supplier<QueryExecutor> executor;
  private final Clock clock;
  private final Supplier<MetricQueryService> metrics;

  public RulePreviewService(Supplier<QueryExecutor> executor, Clock clock) {
    this(executor, clock, () -> null);
  }

  /** The preview with the generic metric store of {@code metric_query} rules (ADR-0011 C-295). */
  public RulePreviewService(
      Supplier<QueryExecutor> executor, Clock clock, Supplier<MetricQueryService> metrics) {
    this.executor = executor;
    this.clock = clock;
    this.metrics = metrics == null ? () -> null : metrics;
  }

  /**
   * One would-be firing.
   *
   * @param start when it would have fired
   * @param end when its condition stopped holding
   * @param peakValue the worst value of the run
   * @param group the group of a {@code metric_query} rule (ADR-0011 C-295 (3)), empty otherwise
   */
  public record Firing(Instant start, Instant end, double peakValue, Map<String, String> group) {

    /** Copies the group. */
    public Firing {
      group = group == null || group.isEmpty() ? Map.of() : Map.copyOf(group);
    }

    /** A firing of a rule without groups. */
    public Firing(Instant start, Instant end, double peakValue) {
      this(start, end, peakValue, Map.of());
    }
  }

  /**
   * The buckets of one group of a {@code metric_query} preview (ADR-0011 C-295 (3)).
   *
   * @param group the group-by values (empty without group-by), in the rule's group-by order
   * @param values the value per bucket, null without a value
   * @param firings the would-be firings of this group
   */
  public record GroupSeries(Map<String, String> group, List<Double> values, int firings) {}

  /**
   * A preview.
   *
   * @param from range start
   * @param to range end
   * @param step bucket length
   * @param firings the would-be firings, oldest first
   * @param maxDurationS seconds of the longest firing (0 without firings)
   * @param ts bucket starts
   * @param values the metric per bucket, null without a value (a {@code metric_query} rule: the
   *     first group's)
   * @param groups the groups of a {@code metric_query} rule (at most {@value #MAX_PREVIEW_GROUPS}),
   *     empty for every other rule
   * @param groupCount the groups the query returned (a {@code metric_query} rule), else 0
   * @param groupsTruncated whether the store cut groups beyond its limit or only the first {@value
   *     #MAX_PREVIEW_GROUPS} are returned
   * @param unit the queried metric's unit (a {@code metric_query} rule), or null
   */
  public record Preview(
      Instant from,
      Instant to,
      Duration step,
      List<Firing> firings,
      long maxDurationS,
      List<Instant> ts,
      List<Double> values,
      List<GroupSeries> groups,
      int groupCount,
      boolean groupsTruncated,
      String unit) {

    /** Copies the groups. */
    public Preview {
      groups = groups == null ? List.of() : List.copyOf(groups);
    }

    /** A preview of a rule without groups. */
    public Preview(
        Instant from,
        Instant to,
        Duration step,
        List<Firing> firings,
        long maxDurationS,
        List<Instant> ts,
        List<Double> values) {
      this(from, to, step, firings, maxDurationS, ts, values, List.of(), 0, false, null);
    }
  }

  /**
   * Replays a rule (it need not be saved).
   *
   * @param rule the rule JSON (validated like a save, without the channel and application checks)
   * @param days days back from now, 1 to 7
   */
  public Preview preview(JsonNode rule, int days) {
    return preview(rule, days, null);
  }

  /**
   * Replays a rule (it need not be saved) as {@code principal} sees the data: a {@code
   * metric_query} rule reads only the series of entities the principal may see (null: every
   * series).
   *
   * @param rule the rule JSON (validated like a save, without the channel and application checks)
   * @param days days back from now, 1 to 7
   */
  public Preview preview(JsonNode rule, int days, ArgosPrincipal principal) {
    if (days < 1 || days > MAX_DAYS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "days is 1 to 7")
          .detail("days", "out_of_range");
    }
    RuleSpec spec = RuleCodec.parse(rule);
    AlertMetric metric = AlertMetric.of(spec.metric());
    if (metric == AlertMetric.METRIC_QUERY) {
      return metricPreview(spec, days, principal);
    }
    if (metric == null
        || !metric.rollupCapable()
        || metric == AlertMetric.BATCH_ELAPSED_SECONDS
        || spec.target().appId() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "This rule has no preview")
          .detail("metric", "preview_unsupported");
    }
    TargetType type = spec.target().type();
    String targetId = null;
    if (type != TargetType.APP) {
      if (spec.target().ids().isEmpty()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "The preview needs one target id")
            .detail("target.ids", "required");
      }
      targetId = spec.target().ids().get(0);
    }
    QueryExecutor ex = executor.get();
    if (ex == null) {
      throw new ApiException(ErrorCode.STORAGE_UNAVAILABLE);
    }
    long windowMinutes = Math.max(1, (spec.window().toSeconds() + 59) / 60);
    long minPerPoint = ((long) days * 1440 + MAX_POINTS - 1) / MAX_POINTS;
    long stepMinutes = Math.max(windowMinutes, minPerPoint);
    long stepMs = stepMinutes * 60_000;
    long nowMs = clock.millis();
    // Up to the end of the current minute: the rollups hold its rows so far.
    long endMs = (Math.floorDiv(nowMs, 60_000) + 1) * 60_000;
    long points = ((long) days * 86_400_000L) / stepMs;
    long startMs = endMs - points * stepMs;
    ClickHouseProvider provider = new ClickHouseProvider(ex);
    long deadline = System.nanoTime() + DEADLINE.toNanos();
    List<Instant> ts = new ArrayList<>((int) points);
    List<Double> values = new ArrayList<>((int) points);
    List<Boolean> breach = new ArrayList<>((int) points);
    Double threshold =
        spec.condition().warn() != null ? spec.condition().warn() : spec.condition().critical();
    for (long b = startMs; b < endMs; b += stepMs) {
      if (System.nanoTime() > deadline) {
        throw new ApiException(ErrorCode.QUERY_TIMEOUT);
      }
      // The provider reads [toMinute − window, toMinute) with toMinute the minute after nowMs.
      MetricValue v =
          provider.read(
              new MetricRequest(
                  metric,
                  spec.target().appId(),
                  spec.kind(),
                  type,
                  targetId,
                  Duration.ofMillis(stepMs),
                  b + stepMs - 60_000,
                  Set.of()));
      ts.add(Instant.ofEpochMilli(b));
      Double value = v.present() ? v.value() : null;
      values.add(value);
      boolean enough = !metric.request() || v.samples() >= spec.minSamples();
      breach.add(
          value != null
              && enough
              && threshold != null
              && spec.condition().operator().test(value, threshold));
    }
    if (provider.failures() > 0) {
      throw new ApiException(ErrorCode.STORAGE_UNAVAILABLE);
    }
    List<Firing> firings =
        firings(ts, values, breach, stepMs, spec.forDuration(), spec.condition().operator());
    long maxDuration = 0;
    for (Firing f : firings) {
      maxDuration = Math.max(maxDuration, Duration.between(f.start(), f.end()).toSeconds());
    }
    return new Preview(
        Instant.ofEpochMilli(startMs),
        Instant.ofEpochMilli(endMs),
        Duration.ofMillis(stepMs),
        List.copyOf(firings),
        maxDuration,
        List.copyOf(ts),
        java.util.Collections.unmodifiableList(values));
  }

  /**
   * The bucket of a metric query preview: the smallest step the metric store accepts ({@link
   * SourceSelector#STEPS}) that is at least the rule window in whole minutes and at least {@code
   * days × 1440 / }{@value #MAX_METRIC_POINTS} minutes (the largest step when none is). The store
   * refuses any other step, so a 7-day preview asks for 1h buckets, not 34-minute ones.
   */
  static Duration metricStep(long windowMinutes, int days) {
    long minPerPoint = ((long) days * 1440 + MAX_METRIC_POINTS - 1) / MAX_METRIC_POINTS;
    Duration need = Duration.ofMinutes(Math.max(windowMinutes, minPerPoint));
    for (Duration step : SourceSelector.STEPS) {
      if (step.compareTo(need) >= 0) {
        return step;
      }
    }
    return SourceSelector.STEPS.get(SourceSelector.STEPS.size() - 1);
  }

  /** The preview of a {@code metric_query} rule (ADR-0011 C-295 (3)): one query of the store. */
  private Preview metricPreview(RuleSpec spec, int days, ArgosPrincipal principal) {
    MetricQueryService svc = metrics.get();
    if (svc == null || spec.query() == null) {
      throw new ApiException(ErrorCode.STORAGE_UNAVAILABLE);
    }
    long windowMinutes = Math.max(1, (spec.window().toSeconds() + 59) / 60);
    long stepMs = metricStep(windowMinutes, days).toMillis();
    long endMs = (Math.floorDiv(clock.millis(), 60_000) + 1) * 60_000;
    long points = ((long) days * 86_400_000L) / stepMs;
    long startMs = endMs - points * stepMs;
    RuleSpec.MetricQuerySpec q = spec.query();
    MetricQueryResult r;
    try {
      r =
          svc.query(
              new MetricQuery(
                  q.name(),
                  q.filters(),
                  q.timeAggregation(),
                  q.spaceAggregation(),
                  q.groupBy(),
                  Instant.ofEpochMilli(startMs),
                  Instant.ofEpochMilli(endMs),
                  Duration.ofMillis(stepMs)),
              principal);
    } catch (IllegalArgumentException e) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST,
              "The metric store refused the query: " + String.valueOf(e.getMessage()))
          .detail("query", "invalid_query");
    } catch (ApiException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new ApiException(ErrorCode.STORAGE_UNAVAILABLE);
    }
    List<Instant> ts = r.timestamps() == null ? List.of() : r.timestamps();
    long bucketMs = r.step() == null || r.step().isZero() ? stepMs : r.step().toMillis();
    Double threshold =
        spec.condition().warn() != null ? spec.condition().warn() : spec.condition().critical();
    List<Firing> firings = new ArrayList<>();
    List<GroupSeries> groups = new ArrayList<>();
    for (MetricQueryResult.Series series : r.series()) {
      Map<String, String> group = MetricQueries.ordered(series.group(), q.groupBy());
      List<Double> values = new ArrayList<>(series.values());
      List<Boolean> breach = new ArrayList<>(values.size());
      for (Double v : values) {
        breach.add(
            v != null && threshold != null && spec.condition().operator().test(v, threshold));
      }
      List<Firing> mine =
          firings(
                  ts.subList(0, Math.min(ts.size(), values.size())),
                  values.subList(0, Math.min(ts.size(), values.size())),
                  breach.subList(0, Math.min(ts.size(), values.size())),
                  bucketMs,
                  spec.forDuration(),
                  spec.condition().operator())
              .stream()
              .map(f -> new Firing(f.start(), f.end(), f.peakValue(), group))
              .toList();
      firings.addAll(mine);
      if (groups.size() < MAX_PREVIEW_GROUPS) {
        groups.add(
            new GroupSeries(group, java.util.Collections.unmodifiableList(values), mine.size()));
      }
    }
    firings.sort(java.util.Comparator.comparing(Firing::start));
    if (firings.size() > MAX_PREVIEW_FIRINGS) {
      firings = firings.subList(0, MAX_PREVIEW_FIRINGS);
    }
    long maxDuration = 0;
    for (Firing f : firings) {
      maxDuration = Math.max(maxDuration, Duration.between(f.start(), f.end()).toSeconds());
    }
    List<Double> first = groups.isEmpty() ? List.of() : groups.get(0).values();
    return new Preview(
        Instant.ofEpochMilli(startMs),
        Instant.ofEpochMilli(endMs),
        Duration.ofMillis(bucketMs),
        List.copyOf(firings),
        maxDuration,
        List.copyOf(ts),
        first,
        groups,
        r.series().size(),
        r.truncated() || r.series().size() > MAX_PREVIEW_GROUPS,
        r.unit());
  }

  /** The runs of breaching buckets that last at least {@code forDuration}. */
  static List<Firing> firings(
      List<Instant> ts,
      List<Double> values,
      List<Boolean> breach,
      long stepMs,
      Duration forDuration,
      RuleSpec.Operator operator) {
    boolean higherIsWorse = operator.test(2, 1) || !operator.test(1, 2);
    List<Firing> out = new ArrayList<>();
    int i = 0;
    int n = ts.size();
    while (i < n) {
      if (!breach.get(i)) {
        i++;
        continue;
      }
      int j = i;
      double peak = values.get(i);
      while (j + 1 < n && breach.get(j + 1)) {
        j++;
        double v = values.get(j);
        peak = higherIsWorse ? Math.max(peak, v) : Math.min(peak, v);
      }
      Instant runStart = ts.get(i);
      Instant runEnd = ts.get(j).plusMillis(stepMs);
      if (Duration.between(runStart, runEnd).compareTo(forDuration) >= 0) {
        out.add(new Firing(runStart.plus(forDuration), runEnd, peak));
      }
      i = j + 1;
    }
    return out;
  }
}
