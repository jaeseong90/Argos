/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.dashboard.Values;
import io.argos.server.api.metrics.MetricNames;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.metricstore.api.MetricTags;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.SeriesRow;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The read side of the generic metric store (ADR-0011 C-290, C-291, C-295 (2); 13 §6.5, 14 §4.24).
 *
 * <p>A query names one metric. A name written through the metric store (PostgreSQL {@code
 * metric_names}) is read from {@code metric_point} and its rollups; any other name is looked up
 * among the agents' metrics ({@code metric}) through the read adapter, whose series are those of
 * instance entities with the labels of the stored name (C-291). A name is never served by both.
 *
 * <p>Entity first (bounded cost): the entities come first (reserved-tag filters through {@link
 * EntityRegistry#matching}, else the entities that have series of the name), then visibility
 * ({@link EntityAccess#visible}, every entity for a null principal), then the series of those
 * entities matching the label filters (PostgreSQL for the store, the hour rollup's primary key for
 * the adapter). At most {@value MetricStoreLimits#MAX_QUERY_ENTITIES} entities and {@value
 * MetricStoreLimits#MAX_QUERY_SERIES} series are read (more is 400 {@code limit_exceeded}: add
 * filters); ClickHouse then reads only those series of the range, time aggregation per series and
 * step, space aggregation per group and step, ranked by last value, at most 500 groups.
 *
 * <p>The automatic step of a stored name is never finer than its series' collection interval
 * ({@link SeriesIntervals}, ADR-0011 C-345 (2)): 15 s host agent points get 30 s buckets, not 10 s
 * buckets of which every third is empty.
 */
@Component
public class MetricQueryEngine implements MetricQueryService {

  /**
   * Slack before {@code from} for the persisted {@code last_seen}, which lags a live series'
   * arrival by at most {@link MetricStoreLimits#LAST_SEEN_PERSIST} plus {@link
   * MetricStoreLimits#LAST_SEEN_PERSIST_CHECK} (1 h 1 min). The {@code first_seen} side gets {@link
   * MetricStoreLimits#MAX_POINT_AGE}: a known series may still receive points up to 24 hours older
   * than its first one.
   */
  static final Duration LAST_SEEN_SLACK =
      MetricStoreLimits.LAST_SEEN_PERSIST.plus(Duration.ofMinutes(5));

  /**
   * Automatic steps below this are checked against the series' collection interval (ADR-0011 C-345
   * (2)); coarser ones already hold several points of any usual interval.
   */
  static final Duration INTERVAL_PROBE_BELOW = Duration.ofHours(1);

  /** Stored APM series names one discovery reads at most before the label filters. */
  static final int MAX_APM_DISCOVERY = 20_000;

  private final ObjectProvider<EntityRegistry> entities;
  private final ObjectProvider<EntityAccess> access;
  private final MetricSeriesRepository repository;
  private final MetricStore store;
  private final TimeQueries queries;
  private final SeriesIntervals intervals;

  public MetricQueryEngine(
      ObjectProvider<EntityRegistry> entities,
      ObjectProvider<EntityAccess> access,
      MetricSeriesRepository repository,
      MetricStore store,
      TimeQueries queries) {
    this.entities = entities;
    this.access = access;
    this.repository = repository;
    this.store = store;
    this.queries = queries;
    this.intervals = new SeriesIntervals(queries);
  }

  /**
   * A warning shown next to a result (C-295 (2): drops are never silent).
   *
   * @param code {@code series_dropped}: points of this metric were dropped in the last 24 hours
   * @param reason the drop reason ({@code cap_entity}, {@code cap_name}, {@code cap_total}, {@code
   *     kind_conflict}, {@code write_failed} ...)
   * @param points the dropped points in the last 24 hours
   * @param last the last drop
   */
  public record Warning(String code, String reason, long points, Instant last) {}

  /**
   * A result with what the API adds to it.
   *
   * @param result the contract's result
   * @param plan the storage plan (meta.source, retention_exceeded)
   * @param seriesRead the number of series read before grouping
   * @param warnings drops of the metric in the last 24 hours
   */
  public record Answer(
      MetricQueryResult result, SourcePlan plan, int seriesRead, List<Warning> warnings) {}

  @Override
  public MetricQueryResult query(MetricQuery query, @Nullable ArgosPrincipal principal) {
    return run(query, principal).result();
  }

  /**
   * Runs a query and returns the result with its plan and warnings.
   *
   * @throws MetricQueryException for a query beyond the limits
   */
  public Answer run(MetricQuery q, @Nullable ArgosPrincipal principal) {
    MetricQueryPlanner.validate(q);
    QuerySources sources = queries.sources();
    SourcePlan plan = MetricQueryPlanner.plan(q, sources, sources.metrics(), currentRequest());
    Optional<MetricSeriesRepository.NameRow> stored = repository.name(q.name());
    Answer answer =
        stored.isPresent()
            ? runStore(q, stored.get(), plan, principal, sources)
            : runAdapter(q, plan, principal);
    return answer;
  }

  // --- metric store ----------------------------------------------------------------------------

  private Answer runStore(
      MetricQuery q,
      MetricSeriesRepository.NameRow name,
      SourcePlan planned,
      @Nullable ArgosPrincipal principal,
      QuerySources sources) {
    SourcePlan plan = planned;
    MetricKind kind = SeriesRegistry.kindOf(name.kind());
    MetricQueryPlanner.checkKind(q, kind);
    Map<String, List<String>> reserved = reservedFilters(q.filters());
    Map<String, List<String>> labels = labelFilters(q.filters());
    Set<Long> candidates;
    if (!reserved.isEmpty()) {
      candidates = matching(null, reserved);
    } else {
      candidates =
          new LinkedHashSet<>(
              repository.entitiesOf(q.name(), MetricStoreLimits.MAX_QUERY_ENTITIES + 1));
    }
    candidates = visible(principal, candidates);
    List<Warning> warnings = warnings(q.name());
    if (candidates.isEmpty()) {
      return empty(q, kind, name.unit(), plan, warnings);
    }
    checkEntities(candidates.size());
    List<SeriesRow> rows =
        repository.resolve(
            q.name(),
            candidates,
            labels,
            q.from().minus(LAST_SEEN_SLACK),
            q.to().plus(MetricStoreLimits.MAX_POINT_AGE),
            MetricStoreLimits.MAX_QUERY_SERIES + 1);
    checkSeries(rows.size());
    if (rows.isEmpty()) {
      return empty(q, kind, name.unit(), plan, warnings);
    }
    Map<Long, EntityView> views = entityViews(q.groupBy(), rows.stream().map(SeriesRow::entityId));
    Grouping grouping = new Grouping(q.groupBy());
    long[] keys = new long[rows.size()];
    long[] groups = new long[rows.size()];
    Set<Long> entityIds = new LinkedHashSet<>();
    for (int i = 0; i < rows.size(); i++) {
      SeriesRow r = rows.get(i);
      keys[i] = r.seriesId();
      groups[i] = grouping.index(r.labels(), views.get(r.entityId()));
      entityIds.add(r.entityId());
    }
    if (q.step() == null && plan.step().compareTo(INTERVAL_PROBE_BELOW) < 0) {
      // ADR-0011 C-345 (2): never a step finer than the series are collected at
      plan =
          MetricQueryPlanner.withInterval(
              plan,
              q,
              intervals.of(q.name(), entityIds, keys, q.from(), q.to()),
              sources,
              sources.metrics(),
              currentRequest());
    }
    int maxSeries = MetricQueryPlanner.maxSeries(plan);
    QueryParams params =
        QueryParams.create()
            .uint64Array("entities", entityIds)
            .string("name", q.name())
            .uint64Array("keys", keys)
            .int64Array("groups", groups);
    bindAggregations(params, q, maxSeries, plan);
    List<QueryRow> result =
        rows(queries.run("metricstore/points.outer", "metricstore/points", plan, params));
    return answer(q, kind, name.unit(), plan, grouping, result, maxSeries, rows.size(), warnings);
  }

  // --- APM read adapter (C-291) ----------------------------------------------------------------

  private Answer runAdapter(MetricQuery q, SourcePlan plan, @Nullable ArgosPrincipal principal) {
    Map<String, List<String>> reserved = reservedFilters(q.filters());
    Map<String, List<String>> labels = labelFilters(q.filters());
    Set<Long> candidates = matching(EntityKind.INSTANCE, reserved);
    candidates = visible(principal, candidates);
    List<Warning> warnings = warnings(q.name());
    if (candidates.isEmpty()) {
      return empty(q, null, MetricNames.unit(q.name()), plan, warnings);
    }
    checkEntities(candidates.size());
    Map<Long, EntityView> views = findAll(candidates);
    Map<Integer, EntityView> byInstance = new HashMap<>();
    Set<Long> apps = new TreeSet<>();
    for (EntityView v : views.values()) {
      if (v.instanceId() != null && v.appId() != null) {
        byInstance.put(v.instanceId(), v);
        apps.add(v.appId().longValue());
      }
    }
    if (byInstance.isEmpty()) {
      return empty(q, null, MetricNames.unit(q.name()), plan, warnings);
    }
    long[] instanceIds =
        byInstance.keySet().stream().mapToLong(Integer::longValue).sorted().toArray();
    QueryParams discovery =
        QueryParams.create()
            .int64Array("apps", apps.stream().mapToLong(Long::longValue).toArray())
            .int64Array("instances", instanceIds)
            .string("base", q.name())
            .string("prefix", q.name() + "{")
            .dateTime("from", q.from().truncatedTo(ChronoUnit.HOURS))
            .dateTime("to", q.to())
            .int64("limit", MAX_APM_DISCOVERY + 1L);
    List<QueryRow> found = rows(queries.run("metricstore/apm_series", discovery));
    if (found.size() > MAX_APM_DISCOVERY) {
      throw MetricQueryException.limit(
          "More than 5,000 series match; add filters", "filters", "too_many_series");
    }
    MetricKind kind = null;
    List<String> keys = new ArrayList<>();
    List<Long> groups = new ArrayList<>();
    Set<String> names = new TreeSet<>();
    Set<Long> instancesRead = new TreeSet<>();
    Set<Long> appsRead = new TreeSet<>();
    Grouping grouping = new Grouping(q.groupBy());
    for (QueryRow r : found) {
      int instanceId = (int) r.getLong("instance_id");
      String stored = r.getString("name");
      EntityView view = byInstance.get(instanceId);
      if (view == null || !q.name().equals(MetricNames.base(stored))) {
        continue;
      }
      Map<String, String> seriesLabels = adapterLabels(stored);
      if (!matches(seriesLabels, labels)) {
        continue;
      }
      if (kind == null) {
        kind = "counter".equals(r.getString("kind")) ? MetricKind.COUNTER : MetricKind.GAUGE;
      }
      keys.add(instanceId + "|" + stored);
      groups.add((long) grouping.index(seriesLabels, view));
      names.add(stored);
      instancesRead.add((long) instanceId);
      appsRead.add(view.appId().longValue());
    }
    checkSeries(keys.size());
    String unit = MetricNames.unit(q.name());
    if (keys.isEmpty()) {
      return empty(q, kind, unit, plan, warnings);
    }
    MetricQueryPlanner.checkKind(q, kind);
    int maxSeries = MetricQueryPlanner.maxSeries(plan);
    QueryParams params =
        QueryParams.create()
            .int64Array("apps", appsRead.stream().mapToLong(Long::longValue).toArray())
            .int64Array("instances", instancesRead.stream().mapToLong(Long::longValue).toArray())
            .stringArray("names", names)
            .stringArray("keys", keys)
            .int64Array("groups", groups.stream().mapToLong(Long::longValue).toArray())
            .int64("counter", kind == MetricKind.COUNTER ? 1 : 0);
    bindAggregations(params, q, maxSeries, plan);
    List<QueryRow> result =
        rows(queries.run("metricstore/apm_points.outer", "metricstore/apm_points", plan, params));
    return answer(q, kind, unit, plan, grouping, result, maxSeries, keys.size(), warnings);
  }

  /**
   * The labels of a stored APM series name as series labels: the label part of the name (C-291),
   * without keys that are not tag keys or are reserved (a reserved key always means the entity's
   * tag).
   */
  static Map<String, String> adapterLabels(String stored) {
    Map<String, String> out = new TreeMap<>();
    for (Map.Entry<String, String> e : MetricNames.labels(stored).entrySet()) {
      if (MetricTags.KEY.matcher(e.getKey()).matches()
          && !MetricTags.RESERVED.contains(e.getKey())) {
        out.put(e.getKey(), e.getValue());
      }
    }
    return out;
  }

  // --- shared ----------------------------------------------------------------------------------

  private static void bindAggregations(
      QueryParams params, MetricQuery q, int maxSeries, SourcePlan plan) {
    params
        .string("time", q.timeAggregation().key())
        .string("space", q.spaceAggregation().key())
        .int64("max_groups", maxSeries + 1L)
        .int64("max_rows", (maxSeries + 1L) * plan.buckets());
  }

  private static List<QueryRow> rows(Iterable<QueryRow> result) {
    List<QueryRow> out = new ArrayList<>();
    result.forEach(out::add);
    return out;
  }

  private Answer answer(
      MetricQuery q,
      MetricKind kind,
      @Nullable String unit,
      SourcePlan plan,
      Grouping grouping,
      List<QueryRow> rows,
      int maxSeries,
      int seriesRead,
      List<Warning> warnings) {
    List<Instant> timestamps = plan.bucketStarts();
    LinkedHashMap<Integer, List<Double>> values = new LinkedHashMap<>();
    boolean truncated = false;
    for (QueryRow r : rows) {
      int g = (int) r.getLong("g");
      List<Double> series = values.get(g);
      if (series == null) {
        if (values.size() >= maxSeries) {
          truncated = true;
          continue;
        }
        series = new ArrayList<>(java.util.Collections.nCopies(timestamps.size(), (Double) null));
        values.put(g, series);
      }
      int i = plan.bucketIndex(r.getInstant("b"));
      if (i >= 0) {
        series.set(i, Values.round(r.getDoubleOrNull("v"), 6));
      }
    }
    List<MetricQueryResult.Series> out = new ArrayList<>();
    for (Map.Entry<Integer, List<Double>> e : values.entrySet()) {
      out.add(
          new MetricQueryResult.Series(
              grouping.labels(e.getKey()), java.util.Collections.unmodifiableList(e.getValue())));
    }
    MetricQueryResult result =
        new MetricQueryResult(
            q.name(),
            kind,
            unit,
            plan.step(),
            plan.level().label(),
            timestamps,
            List.copyOf(out),
            truncated);
    return new Answer(result, plan, seriesRead, warnings);
  }

  private static Answer empty(
      MetricQuery q,
      @Nullable MetricKind kind,
      @Nullable String unit,
      SourcePlan plan,
      List<Warning> warnings) {
    return new Answer(
        new MetricQueryResult(
            q.name(),
            kind,
            unit,
            plan.step(),
            plan.level().label(),
            plan.bucketStarts(),
            List.of(),
            false),
        plan,
        0,
        warnings);
  }

  private List<Warning> warnings(String name) {
    List<Warning> out = new ArrayList<>();
    for (DropLog.Drop d : store.drops().forName(name, queries.now())) {
      out.add(new Warning("series_dropped", d.reason(), d.points(), d.last()));
    }
    return out;
  }

  private static void checkEntities(int count) {
    if (count > MetricStoreLimits.MAX_QUERY_ENTITIES) {
      throw MetricQueryException.limit(
          "More than 5,000 entities match; add filters", "filters", "too_many_entities");
    }
  }

  private static void checkSeries(int count) {
    if (count > MetricStoreLimits.MAX_QUERY_SERIES) {
      throw MetricQueryException.limit(
          "More than 5,000 series match; add filters", "filters", "too_many_series");
    }
  }

  static Map<String, List<String>> reservedFilters(Map<String, List<String>> filters) {
    Map<String, List<String>> out = new TreeMap<>();
    filters.forEach(
        (k, v) -> {
          if (MetricTags.RESERVED.contains(k)) {
            out.put(k, List.copyOf(v));
          }
        });
    return out;
  }

  static Map<String, List<String>> labelFilters(Map<String, List<String>> filters) {
    Map<String, List<String>> out = new TreeMap<>();
    filters.forEach(
        (k, v) -> {
          if (!MetricTags.RESERVED.contains(k)) {
            out.put(k, List.copyOf(v));
          }
        });
    return out;
  }

  static boolean matches(Map<String, String> labels, Map<String, List<String>> filters) {
    for (Map.Entry<String, List<String>> f : filters.entrySet()) {
      String v = labels.get(f.getKey());
      if (v == null || !f.getValue().contains(v)) {
        return false;
      }
    }
    return true;
  }

  /** The entities of {@code kind} (null: every kind) matching the reserved-tag filters. */
  private Set<Long> matching(@Nullable EntityKind kind, Map<String, List<String>> reserved) {
    EntityRegistry registry = entities.getIfAvailable();
    if (registry == null) {
      return Set.of();
    }
    Set<Long> found = registry.matching(kind, reserved);
    return found == null ? Set.of() : new LinkedHashSet<>(found);
  }

  /**
   * The visible subset: every id for a null principal (the alert engine, system jobs), else {@link
   * EntityAccess#visible}. Without the entity catalog's access bean only administrators see
   * anything.
   */
  private Set<Long> visible(@Nullable ArgosPrincipal principal, Set<Long> ids) {
    if (principal == null || ids.isEmpty()) {
      return ids;
    }
    EntityAccess a = access.getIfAvailable();
    if (a == null) {
      return principal.hasRole(io.argos.server.auth.Role.ADMIN) ? ids : Set.of();
    }
    Set<Long> v = a.visible(principal, ids);
    return v == null ? Set.of() : new LinkedHashSet<>(v);
  }

  private Map<Long, EntityView> findAll(Collection<Long> ids) {
    EntityRegistry registry = entities.getIfAvailable();
    if (registry == null || ids.isEmpty()) {
      return Map.of();
    }
    Map<Long, EntityView> found = registry.findAll(ids);
    return found == null ? Map.of() : found;
  }

  /** The entity views needed for reserved group-by keys (none without such a key). */
  private Map<Long, EntityView> entityViews(
      List<String> groupBy, java.util.stream.Stream<Long> entityIds) {
    boolean needed = groupBy.stream().anyMatch(MetricTags.RESERVED::contains);
    if (!needed) {
      return Map.of();
    }
    return findAll(entityIds.collect(java.util.stream.Collectors.toCollection(HashSet::new)));
  }

  /** The value of a reserved tag of an entity ({@code env} falls back to the entity's env). */
  static String tag(@Nullable EntityView view, String key) {
    if (view == null) {
      return "";
    }
    String v = view.tags() == null ? null : view.tags().get(key);
    if (v == null && "env".equals(key)) {
      v = view.env();
    }
    if (v == null && "instance".equals(key) && view.kind() == EntityKind.INSTANCE) {
      v = view.name();
    }
    return v == null ? "" : v;
  }

  /** The group index (1..n) of each distinct combination of group-by values. */
  static final class Grouping {
    private final List<String> keys;
    private final Map<List<String>, Integer> index = new HashMap<>();
    private final List<Map<String, String>> labels = new ArrayList<>();

    Grouping(List<String> keys) {
      this.keys = List.copyOf(keys);
    }

    int index(Map<String, String> seriesLabels, @Nullable EntityView view) {
      List<String> values = new ArrayList<>(keys.size());
      for (String key : keys) {
        values.add(
            MetricTags.RESERVED.contains(key)
                ? tag(view, key)
                : seriesLabels.getOrDefault(key, ""));
      }
      Integer i = index.get(values);
      if (i == null) {
        i = labels.size() + 1;
        index.put(values, i);
        Map<String, String> group = new LinkedHashMap<>();
        for (int k = 0; k < keys.size(); k++) {
          group.put(keys.get(k), values.get(k));
        }
        labels.add(java.util.Collections.unmodifiableMap(group));
      }
      return i;
    }

    Map<String, String> labels(int groupIndex) {
      return groupIndex >= 1 && groupIndex <= labels.size() ? labels.get(groupIndex - 1) : Map.of();
    }

    int size() {
      return labels.size();
    }
  }

  /** The current HTTP request (the debug header), or null outside a request. */
  private static @Nullable HttpServletRequest currentRequest() {
    RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
    return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
  }
}
