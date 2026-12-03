/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import io.argos.server.api.apps.InstanceStates;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.dashboard.Values;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.api.stats.StatsViews;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.catalog.CatalogRepository.AppRecord;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.argos.server.storage.query.lookup.MapDirectory;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * The application map (14 §4.8 map, 15 §9.15, F-U11). Every number is aggregated in ClickHouse;
 * this service only joins the aggregates (one row per application, pair or target, {@link
 * MapGraph}):
 *
 * <ul>
 *   <li>application nodes: {@code xlog} / {@code app_stat_1m/1h} over the range by the source rule
 *       of 14 §3 ({@code map/apps});
 *   <li>application to database: {@code sql_stat_raw/1m/1h} per application and JDBC target ({@code
 *       map/db}, complete counts, D-12);
 *   <li>application to host: {@code ext_stat_raw/1m/1h} per application and host ({@code map/ext});
 *       a host that is an instrumented application ({@link HostResolver}) becomes that application;
 *   <li>application to application: the parent/child relation of distributed traces in {@code xlog}
 *       ({@code map/trace_edges}), over the last {@value #TRACE_WINDOW_HOURS} hour of the range at
 *       most (the raw rows have no rollup with the caller; the window keeps the join of the default
 *       configuration, caller found by span id, within the reader limits).
 * </ul>
 *
 * The candidate applications are those of the environment (the centre's for an application map), at
 * most {@value #MAX_APPS}; the map lists at most {@value #MAX_NODES} nodes.
 */
@Service
public class MapService {

  /** Most nodes of a map (15 §9.15). */
  public static final int MAX_NODES = 200;

  /** Most candidate applications read from the catalog. */
  public static final int MAX_APPS = 1_000;

  /** Most aggregated rows of one map query (pairs). */
  public static final int MAX_ROWS = 10_000;

  /** Hours of the trace window (the end of the range). */
  public static final int TRACE_WINDOW_HOURS = 1;

  /** How long before the trace window a caller transaction may start. */
  static final Duration CALLER_LEAD = Duration.ofMinutes(10);

  /** How long after the trace window a caller transaction may start (two hosts' clocks). */
  static final Duration CALLER_LAG = Duration.ofMinutes(1);

  private final TimeQueries queries;
  private final CatalogRepository catalog;
  private final InstanceStates states;
  private final DictionaryNames dictionary;
  private final MapDirectory directory;

  public MapService(
      TimeQueries queries,
      CatalogRepository catalog,
      InstanceStates states,
      DictionaryNames dictionary,
      MapDirectory directory) {
    this.queries = queries;
    this.catalog = catalog;
    this.states = states;
    this.dictionary = dictionary;
    this.directory = directory;
  }

  /**
   * A map and its plan.
   *
   * @param map the map
   * @param plan the plan of the application nodes (meta.source, meta.from/to)
   * @param truncated nodes or aggregated rows were cut
   * @param retentionExceeded part of the range is older than a raw retention
   */
  public record Answer(
      MapViews.AppMap map, SourcePlan plan, boolean truncated, boolean retentionExceeded) {}

  /**
   * The map of one application (the centre) within {@code depth} hops.
   *
   * @param center the centre's catalog row
   */
  public Answer appMap(
      AppRecord center,
      int depth,
      Instant from,
      Instant to,
      QueryLimits.TxKind kind,
      HttpServletRequest request) {
    return build(center.id(), depth, center.env(), from, to, kind, request);
  }

  /** The map of every application of {@code env} (every environment when null). */
  public Answer envMap(
      @Nullable String env,
      Instant from,
      Instant to,
      QueryLimits.TxKind kind,
      HttpServletRequest request) {
    return build(null, 0, env, from, to, kind, request);
  }

  private Answer build(
      @Nullable Integer center,
      int depth,
      @Nullable String env,
      Instant from,
      Instant to,
      QueryLimits.TxKind kind,
      HttpServletRequest request) {
    QuerySources sources = queries.sources();
    SourcePlan txPlan =
        sources.plan(from, to, null, QueryLimits.SERIES_RANGE_MAX, sources.transactions(), request);
    SourcePlan statPlan =
        sources.plan(from, to, null, QueryLimits.SERIES_RANGE_MAX, sources.statistics(), request);
    Instant now = queries.now();
    Instant end = to.isAfter(now) ? now : to;
    double rangeMinutes = Math.max(0, Duration.between(from, end).toMillis()) / 60_000.0;

    List<AppRecord> records =
        catalog.apps(new CatalogRepository.AppFilter(env, null, null), MAX_APPS + 1);
    boolean truncated = records.size() > MAX_APPS;
    if (truncated) {
      records = records.subList(0, MAX_APPS);
    }
    Map<Integer, AppRecord> byId = new LinkedHashMap<>();
    records.forEach(r -> byId.put(r.id(), r));
    Set<Integer> candidates = byId.keySet();
    long[] appArray = candidates.stream().mapToLong(Integer::longValue).toArray();

    // Application -> application: the traces of the window.
    StatsViews.RawWindow window = traceWindow(from, end, now, sources.xlogRetention());
    List<MapGraph.TraceRow> traces = new ArrayList<>();
    if (window != null && appArray.length > 0) {
      QueryParams params =
          TimeQueries.kinds(QueryParams.create(), kind)
              .int64Array("apps", appArray)
              .dateTime64("from", window.from())
              .dateTime64("to", window.to())
              .dateTime64("caller_from", window.from().minus(CALLER_LEAD))
              .dateTime64("caller_to", window.to().plus(CALLER_LAG))
              .uint32("limit", MAX_ROWS + 1);
      List<QueryRow> rows = queries.run("map/trace_edges", params).rows();
      truncated |= rows.size() > MAX_ROWS;
      for (QueryRow r : rows.subList(0, Math.min(rows.size(), MAX_ROWS))) {
        long count = r.getLong("cnt");
        traces.add(
            new MapGraph.TraceRow(
                (int) r.getLong("caller"),
                (int) r.getLong("callee"),
                count,
                r.getLong("err"),
                r.getLong("sum_ms"),
                count == 0 ? null : Values.quantile(r, "q", 1)));
      }
    }

    // Application -> host, over every candidate (a resolved host links two applications).
    List<MapGraph.StatRow> hosts = new ArrayList<>();
    truncated |= stats("map/ext", statPlan, kind, appArray, true, hosts);
    Map<Long, String> hostNames = names(DictionaryNames.Kind.HOST, hosts);
    List<HostResolver.App> resolverApps = new ArrayList<>();
    byId.values().forEach(a -> resolverApps.add(new HostResolver.App(a.id(), a.name(), a.env())));
    Map<String, Integer> resolved = new HashMap<>();
    if (!hosts.isEmpty()) {
      HostResolver resolver = new HostResolver(resolverApps, directory.endpoints(candidates));
      for (MapGraph.StatRow h : hosts) {
        AppRecord caller = byId.get(h.appId());
        int target = resolver.resolve(hostNames.get(h.key()), caller == null ? null : caller.env());
        if (target != 0) {
          resolved.put(MapGraph.pair(h.appId(), h.key()), target);
        }
      }
    }

    // The applications of the map (MapGraph decides again which databases and hosts are nodes).
    Set<Integer> listed;
    if (center != null) {
      listed =
          new LinkedHashSet<>(
              MapGraph.distances(
                      center, depth, MapGraph.appEdges(traces, hosts, resolved, candidates))
                  .keySet());
      listed.retainAll(candidates);
    } else {
      listed = new LinkedHashSet<>(candidates);
    }
    long[] listedArray = listed.stream().mapToLong(Integer::longValue).toArray();

    List<MapGraph.StatRow> dbs = new ArrayList<>();
    truncated |= stats("map/db", statPlan, kind, listedArray, false, dbs);
    Map<Long, String> dbNames = names(DictionaryNames.Kind.DB_TARGET, dbs);

    Map<Integer, MapGraph.AppTotals> totals = new HashMap<>();
    if (listedArray.length > 0) {
      QueryParams params =
          TimeQueries.kinds(QueryParams.create(), kind)
              .int64Array("apps", listedArray)
              .uint32("limit", MAX_APPS + 1);
      for (QueryRow r : queries.run("map/apps.outer", "map/apps", txPlan, params)) {
        long count = r.getLong("cnt");
        totals.put(
            (int) r.getLong("a"),
            new MapGraph.AppTotals(
                count,
                r.getLong("err"),
                r.getLong("sum_ms"),
                count == 0 ? null : Values.quantile(r, "q", 1)));
      }
    }

    Map<Integer, List<Integer>> instances =
        catalog.instanceIdsByApp(listed, InstanceStates.SUMMARY_INSTANCES_MAX);
    Map<Integer, MapGraph.AppMeta> apps = new LinkedHashMap<>();
    for (int id : listed) {
      AppRecord a = byId.get(id);
      apps.put(
          id,
          new MapGraph.AppMeta(
              id,
              clean(a.name()),
              clean(a.env()),
              states.summarize(instances.getOrDefault(id, List.of())).status()));
    }
    Double traceMinutes =
        window == null ? null : Duration.between(window.from(), window.to()).toMillis() / 60_000.0;
    MapGraph.Result result =
        MapGraph.build(
            new MapGraph.Input(
                center,
                depth,
                env == null ? null : clean(env),
                apps,
                totals,
                traces,
                dbs,
                hosts,
                cleanAll(dbNames),
                cleanAll(hostNames),
                resolved,
                rangeMinutes,
                traceMinutes,
                window,
                MAX_NODES));
    return new Answer(
        result.map(),
        txPlan,
        truncated || result.truncated(),
        txPlan.retentionExceeded() || statPlan.retentionExceeded());
  }

  /**
   * The trace window: the last {@value #TRACE_WINDOW_HOURS} hour of {@code [from, end)} at most,
   * not before the raw xlog retention; null when nothing is left.
   */
  static StatsViews.@Nullable RawWindow traceWindow(
      Instant from, Instant end, Instant now, Duration xlogRetention) {
    Instant start = from;
    Instant hour = end.minus(Duration.ofHours(TRACE_WINDOW_HOURS));
    if (start.isBefore(hour)) {
      start = hour;
    }
    Instant cut = now.minus(xlogRetention);
    if (start.isBefore(cut)) {
      start = cut;
    }
    start = start.truncatedTo(ChronoUnit.MILLIS);
    Instant stop = end.truncatedTo(ChronoUnit.MILLIS);
    return start.isBefore(stop) ? new StatsViews.RawWindow(start, stop) : null;
  }

  /**
   * Reads one statistics family per application and key into {@code out}.
   *
   * @return whether rows were cut at {@value #MAX_ROWS}
   */
  private boolean stats(
      String fragments,
      SourcePlan plan,
      QueryLimits.TxKind kind,
      long[] apps,
      boolean withTimeouts,
      List<MapGraph.StatRow> out) {
    if (apps.length == 0) {
      return false;
    }
    QueryParams params =
        TimeQueries.kinds(QueryParams.create(), kind)
            .int64Array("apps", apps)
            .uint32("limit", MAX_ROWS + 1);
    List<QueryRow> rows = queries.run(fragments + ".outer", fragments, plan, params).rows();
    String key = withTimeouts ? "host_id" : "db_id";
    for (QueryRow r : rows.subList(0, Math.min(rows.size(), MAX_ROWS))) {
      out.add(
          new MapGraph.StatRow(
              (int) r.getLong("a"),
              r.getLong(key),
              r.getLong("cnt"),
              r.getLong("err"),
              withTimeouts ? r.getLong("timeouts") : 0,
              r.getLong("sum_ms"),
              r.getLong("max_ms"),
              longs(r.getLongArray("buckets"))));
    }
    return rows.size() > MAX_ROWS;
  }

  /**
   * The texts of the keys of {@code rows} (the dictionary keys are per application, but a key is
   * the hash of its text, so the first application that knows it names it).
   */
  private Map<Long, String> names(DictionaryNames.Kind kind, List<MapGraph.StatRow> rows) {
    Map<Integer, Set<Long>> byApp = new LinkedHashMap<>();
    for (MapGraph.StatRow r : rows) {
      byApp.computeIfAbsent(r.appId(), k -> new LinkedHashSet<>()).add(r.key());
    }
    Map<Long, String> out = new HashMap<>();
    for (Map.Entry<Integer, Set<Long>> e : byApp.entrySet()) {
      Collection<Long> keys = new ArrayList<>(e.getValue());
      keys.removeIf(out::containsKey);
      if (keys.isEmpty()) {
        continue;
      }
      dictionary.entries(e.getKey(), kind, keys).forEach((k, entry) -> out.put(k, entry.text()));
    }
    return out;
  }

  private static List<Long> longs(long[] values) {
    List<Long> out = new ArrayList<>(values.length);
    for (long v : values) {
      out.add(v);
    }
    return out;
  }

  private static Map<Long, String> cleanAll(Map<Long, String> names) {
    Map<Long, String> out = new HashMap<>();
    names.forEach((k, v) -> out.put(k, clean(v)));
    return out;
  }

  private static String clean(String raw) {
    return raw == null ? null : UntrustedStrings.name(raw).value();
  }
}
