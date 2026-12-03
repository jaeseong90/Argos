/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import io.argos.server.api.dashboard.Values;
import io.argos.server.api.stats.LatencyEstimate;
import io.argos.server.api.stats.StatsViews;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Builds the application map from aggregated rows (14 §4.8 map, F-U11): no ClickHouse row per
 * transaction ever reaches this class, only one row per application, per caller and callee pair,
 * per application and database, per application and host.
 *
 * <ul>
 *   <li>Application map ({@code center} set): the applications within {@code depth} hops of the
 *       centre over the application edges (both directions), the databases and hosts of the
 *       applications within {@code depth - 1} hops, and every edge between listed nodes.
 *   <li>Environment map: every application given, every database and host they call.
 *   <li>An outgoing call host that resolves to an application ({@link HostResolver}) is that
 *       application's node; its calls make a {@code client} edge, which wins over a {@code trace}
 *       edge of the same pair (complete counts over the whole range, with timeouts).
 *   <li>At most {@code maxNodes} nodes: the centre, then the largest volume ({@code calls}), then
 *       the id; edges to dropped nodes are dropped.
 * </ul>
 */
final class MapGraph {

  /** {@code vendor://...} of a JDBC target text (the jdbc: prefix and sub-protocols dropped). */
  private static final Pattern VENDOR = Pattern.compile("([A-Za-z][A-Za-z0-9+.:-]*)://.*");

  /** Most resolved host names listed on an application node. */
  static final int MAX_HOSTS = 5;

  private MapGraph() {}

  /**
   * An application of the map.
   *
   * @param id application id
   * @param name name
   * @param env environment
   * @param status worst instance state
   */
  record AppMeta(int id, String name, String env, String status) {}

  /**
   * An application's transactions in the range.
   *
   * @param count transactions
   * @param errors errors
   * @param sumMs elapsed sum
   * @param p95Ms p95 (DD), null without transactions
   */
  record AppTotals(long count, long errors, long sumMs, @Nullable Double p95Ms) {}

  /**
   * A caller and callee pair from the distributed traces (callee transactions).
   *
   * @param caller caller application
   * @param callee callee application
   * @param count callee transactions
   * @param errors their errors
   * @param sumMs their elapsed sum
   * @param p95Ms their p95 (DD)
   */
  record TraceRow(int caller, int callee, long count, long errors, long sumMs, Double p95Ms) {}

  /**
   * An application and database or host pair from the complete statistics.
   *
   * @param appId calling application
   * @param key {@code db_id} or {@code host_id}
   * @param count calls
   * @param errors errors
   * @param timeouts timeouts (hosts; 0 for databases)
   * @param sumMs call time sum
   * @param maxMs maximum
   * @param buckets the 15 latency bucket counts
   */
  record StatRow(
      int appId,
      long key,
      long count,
      long errors,
      long timeouts,
      long sumMs,
      long maxMs,
      List<Long> buckets) {

    /** Copies the list. */
    StatRow {
      buckets = List.copyOf(buckets);
    }
  }

  /**
   * The inputs of {@link #build}.
   *
   * @param center the centre application, or null for the environment map
   * @param depth hops from the centre (ignored without a centre)
   * @param env the map's environment, or null
   * @param apps the applications that may appear, by id
   * @param totals transactions per application
   * @param traces application edges from the traces
   * @param dbs application and database pairs
   * @param hosts application and host pairs
   * @param dbNames JDBC target texts by key
   * @param hostNames host texts by key
   * @param resolved {@code appId:hostId} pairs whose host resolved to an application, to it
   * @param rangeMinutes minutes of the range up to now
   * @param traceMinutes minutes of the trace window, null without one
   * @param traceWindow the trace window, or null
   * @param maxNodes most nodes
   */
  record Input(
      @Nullable Integer center,
      int depth,
      @Nullable String env,
      Map<Integer, AppMeta> apps,
      Map<Integer, AppTotals> totals,
      List<TraceRow> traces,
      List<StatRow> dbs,
      List<StatRow> hosts,
      Map<Long, String> dbNames,
      Map<Long, String> hostNames,
      Map<String, Integer> resolved,
      double rangeMinutes,
      @Nullable Double traceMinutes,
      StatsViews.@Nullable RawWindow traceWindow,
      int maxNodes) {}

  /**
   * The map and whether nodes were dropped.
   *
   * @param map the map
   * @param truncated whether {@code maxNodes} cut nodes
   */
  record Result(MapViews.AppMap map, boolean truncated) {}

  /** The key of a resolved host of an application. */
  static String pair(int appId, long hostId) {
    return appId + ":" + Long.toUnsignedString(hostId);
  }

  /**
   * Hops from {@code center} over undirected application edges, up to {@code depth}: application id
   * to hops (the centre 0).
   */
  static Map<Integer, Integer> distances(int center, int depth, Set<List<Integer>> edges) {
    Map<Integer, Set<Integer>> adjacent = new HashMap<>();
    for (List<Integer> e : edges) {
      adjacent.computeIfAbsent(e.get(0), k -> new HashSet<>()).add(e.get(1));
      adjacent.computeIfAbsent(e.get(1), k -> new HashSet<>()).add(e.get(0));
    }
    Map<Integer, Integer> hops = new LinkedHashMap<>();
    hops.put(center, 0);
    Deque<Integer> queue = new ArrayDeque<>();
    queue.add(center);
    while (!queue.isEmpty()) {
      int at = queue.poll();
      int h = hops.get(at);
      if (h >= depth) {
        continue;
      }
      for (int next : adjacent.getOrDefault(at, Set.of())) {
        if (!hops.containsKey(next)) {
          hops.put(next, h + 1);
          queue.add(next);
        }
      }
    }
    return hops;
  }

  /**
   * The application edges (caller, callee) of the traces and of the resolved hosts, among {@code
   * apps}.
   */
  static Set<List<Integer>> appEdges(
      List<TraceRow> traces,
      List<StatRow> hosts,
      Map<String, Integer> resolved,
      Set<Integer> apps) {
    Set<List<Integer>> out = new LinkedHashSet<>();
    for (TraceRow t : traces) {
      if (apps.contains(t.caller()) && apps.contains(t.callee())) {
        out.add(List.of(t.caller(), t.callee()));
      }
    }
    for (StatRow h : hosts) {
      Integer target = resolved.get(pair(h.appId(), h.key()));
      if (target != null && apps.contains(h.appId()) && apps.contains(target)) {
        out.add(List.of(h.appId(), target));
      }
    }
    return out;
  }

  /** Accumulated statistics of one edge or node. */
  private static final class Acc {
    long count;
    long errors;
    long timeouts;
    long sumMs;
    long maxMs;
    final long[] buckets = new long[15];

    void add(StatRow r) {
      count += r.count();
      errors += r.errors();
      timeouts += r.timeouts();
      sumMs += r.sumMs();
      maxMs = Math.max(maxMs, r.maxMs());
      for (int i = 0; i < Math.min(buckets.length, r.buckets().size()); i++) {
        buckets[i] += r.buckets().get(i);
      }
    }

    Double p95() {
      List<Long> list = new ArrayList<>(buckets.length);
      for (long b : buckets) {
        list.add(b);
      }
      return LatencyEstimate.quantile(list, 0.95, (double) maxMs);
    }
  }

  /** Builds the map. */
  static Result build(Input in) {
    Set<Integer> appIds = in.apps().keySet();
    Map<Integer, Integer> hops = null;
    Set<Integer> listedApps;
    Set<Integer> callingApps;
    if (in.center() != null) {
      hops =
          distances(
              in.center(), in.depth(), appEdges(in.traces(), in.hosts(), in.resolved(), appIds));
      listedApps = new LinkedHashSet<>(hops.keySet());
      listedApps.retainAll(appIds);
      callingApps = new LinkedHashSet<>();
      for (Map.Entry<Integer, Integer> e : hops.entrySet()) {
        if (e.getValue() <= in.depth() - 1 && appIds.contains(e.getKey())) {
          callingApps.add(e.getKey());
        }
      }
    } else {
      listedApps = new LinkedHashSet<>(appIds);
      callingApps = listedApps;
    }

    // Edges, by (from, to) node id.
    Map<String, MapViews.Edge> edges = new LinkedHashMap<>();
    Map<String, Acc> dbNodes = new LinkedHashMap<>();
    Map<String, Acc> extNodes = new LinkedHashMap<>();
    Map<String, Long> dbKeys = new HashMap<>();
    Map<String, Long> extKeys = new HashMap<>();
    Map<Integer, Set<String>> resolvedNames = new HashMap<>();

    for (TraceRow t : in.traces()) {
      if (!listedApps.contains(t.caller()) || !listedApps.contains(t.callee())) {
        continue;
      }
      edges.put(
          key(appId(t.caller()), appId(t.callee())),
          new MapViews.Edge(
              appId(t.caller()),
              appId(t.callee()),
              "trace",
              t.count(),
              perMinute(t.count(), in.traceMinutes()),
              Values.ratio(t.sumMs(), t.count(), 3),
              t.p95Ms(),
              Values.ratio(t.errors(), t.count(), 6),
              null,
              null,
              false));
    }

    // Outgoing calls: resolved hosts become application edges (summed per pair), the rest hosts.
    Map<String, Acc> clientAppEdges = new LinkedHashMap<>();
    Map<String, Acc> extEdges = new LinkedHashMap<>();
    Set<String> extCalledByCallers = new HashSet<>();
    for (StatRow h : in.hosts()) {
      if (!listedApps.contains(h.appId())) {
        continue;
      }
      Integer target = in.resolved().get(pair(h.appId(), h.key()));
      if (target != null) {
        if (!listedApps.contains(target)) {
          continue;
        }
        clientAppEdges.computeIfAbsent(key(appId(h.appId()), appId(target)), k -> new Acc()).add(h);
        String name = in.hostNames().get(h.key());
        if (name != null) {
          resolvedNames.computeIfAbsent(target, k -> new LinkedHashSet<>()).add(name);
        }
        continue;
      }
      String node = "ext:" + Long.toUnsignedString(h.key());
      extKeys.put(node, h.key());
      extEdges.computeIfAbsent(key(appId(h.appId()), node), k -> new Acc()).add(h);
      extNodes.computeIfAbsent(node, k -> new Acc()).add(h);
      if (callingApps.contains(h.appId())) {
        extCalledByCallers.add(node);
      }
    }
    for (Map.Entry<String, Acc> e : clientAppEdges.entrySet()) {
      String[] ends = e.getKey().split(">", 2);
      edges.put(e.getKey(), clientEdge(ends[0], ends[1], e.getValue(), in, true));
    }

    Set<String> dbCalledByCallers = new HashSet<>();
    Map<String, Acc> dbEdges = new LinkedHashMap<>();
    for (StatRow d : in.dbs()) {
      if (!listedApps.contains(d.appId())) {
        continue;
      }
      String node = "db:" + Long.toUnsignedString(d.key());
      dbKeys.put(node, d.key());
      dbEdges.computeIfAbsent(key(appId(d.appId()), node), k -> new Acc()).add(d);
      dbNodes.computeIfAbsent(node, k -> new Acc()).add(d);
      if (callingApps.contains(d.appId())) {
        dbCalledByCallers.add(node);
      }
    }

    // Nodes before the cap.
    List<Candidate> candidates = new ArrayList<>();
    for (int id : listedApps) {
      AppMeta a = in.apps().get(id);
      AppTotals t = in.totals().getOrDefault(id, new AppTotals(0, 0, 0, null));
      List<String> hostNames = new ArrayList<>(resolvedNames.getOrDefault(id, Set.of()));
      hostNames.sort(Comparator.naturalOrder());
      if (hostNames.size() > MAX_HOSTS) {
        hostNames = hostNames.subList(0, MAX_HOSTS);
      }
      candidates.add(
          new Candidate(
              new MapViews.Node(
                  appId(id),
                  "app",
                  id,
                  a.name(),
                  a.env(),
                  a.status(),
                  null,
                  null,
                  null,
                  List.copyOf(hostNames),
                  true,
                  t.count(),
                  perMinute(t.count(), in.rangeMinutes()),
                  Values.tps(t.count(), in.rangeMinutes() * 60),
                  t.count() == 0 ? null : t.p95Ms(),
                  Values.ratio(t.errors(), t.count(), 6),
                  null,
                  null,
                  false),
              in.center() != null && in.center() == id));
    }
    for (Map.Entry<String, Acc> e : dbNodes.entrySet()) {
      if (!dbCalledByCallers.contains(e.getKey())) {
        continue;
      }
      long k = dbKeys.get(e.getKey());
      Acc acc = e.getValue();
      String target = in.dbNames().getOrDefault(k, "<unknown:" + Long.toUnsignedString(k) + ">");
      candidates.add(
          new Candidate(
              new MapViews.Node(
                  e.getKey(),
                  "db",
                  null,
                  target,
                  null,
                  null,
                  Long.toUnsignedString(k),
                  vendor(target),
                  null,
                  List.of(),
                  false,
                  acc.count,
                  perMinute(acc.count, in.rangeMinutes()),
                  null,
                  acc.p95(),
                  Values.ratio(acc.errors, acc.count, 6),
                  null,
                  acc.sumMs,
                  true),
              false));
    }
    for (Map.Entry<String, Acc> e : extNodes.entrySet()) {
      if (!extCalledByCallers.contains(e.getKey())) {
        continue;
      }
      long k = extKeys.get(e.getKey());
      Acc acc = e.getValue();
      candidates.add(
          new Candidate(
              new MapViews.Node(
                  e.getKey(),
                  "external",
                  null,
                  in.hostNames().getOrDefault(k, "<unknown:" + Long.toUnsignedString(k) + ">"),
                  null,
                  null,
                  null,
                  null,
                  Long.toUnsignedString(k),
                  List.of(),
                  false,
                  acc.count,
                  perMinute(acc.count, in.rangeMinutes()),
                  null,
                  acc.p95(),
                  Values.ratio(acc.errors, acc.count, 6),
                  Values.ratio(acc.timeouts, acc.count, 6),
                  null,
                  true),
              false));
    }
    candidates.sort(
        Comparator.comparing((Candidate c) -> !c.center())
            .thenComparingLong(c -> -c.node().calls())
            .thenComparing(c -> c.node().id()));
    int total = candidates.size();
    boolean truncated = total > in.maxNodes();
    List<MapViews.Node> nodes = new ArrayList<>();
    Set<String> kept = new HashSet<>();
    for (Candidate c : candidates.subList(0, Math.min(total, in.maxNodes()))) {
      nodes.add(c.node());
      kept.add(c.node().id());
    }

    for (Map.Entry<String, Acc> e : dbEdges.entrySet()) {
      String[] ends = e.getKey().split(">", 2);
      edges.put(e.getKey(), clientEdge(ends[0], ends[1], e.getValue(), in, false));
    }
    for (Map.Entry<String, Acc> e : extEdges.entrySet()) {
      String[] ends = e.getKey().split(">", 2);
      edges.put(e.getKey(), clientEdge(ends[0], ends[1], e.getValue(), in, true));
    }
    List<MapViews.Edge> out = new ArrayList<>();
    for (MapViews.Edge e : edges.values()) {
      if (kept.contains(e.from()) && kept.contains(e.to())) {
        out.add(e);
      }
    }
    out.sort(
        Comparator.comparingLong((MapViews.Edge e) -> -e.calls())
            .thenComparing(MapViews.Edge::from)
            .thenComparing(MapViews.Edge::to));
    return new Result(
        new MapViews.AppMap(
            in.center(),
            in.center() == null ? null : in.depth(),
            in.env(),
            List.copyOf(nodes),
            List.copyOf(out),
            total,
            Values.round(in.rangeMinutes(), 3),
            in.traceWindow()),
        truncated);
  }

  /** A node before the cap. */
  private record Candidate(MapViews.Node node, boolean center) {}

  private static MapViews.Edge clientEdge(
      String from, String to, Acc acc, Input in, boolean outgoing) {
    Integer caller = parseApp(from);
    AppTotals t = caller == null ? null : in.totals().get(caller);
    return new MapViews.Edge(
        from,
        to,
        "client",
        acc.count,
        perMinute(acc.count, in.rangeMinutes()),
        Values.ratio(acc.sumMs, acc.count, 3),
        acc.p95(),
        Values.ratio(acc.errors, acc.count, 6),
        outgoing ? Values.ratio(acc.timeouts, acc.count, 6) : null,
        t == null ? null : Values.ratio(acc.sumMs, t.sumMs(), 4),
        true);
  }

  /** {@code count} per minute (3 decimals), null without minutes. */
  static @Nullable Double perMinute(long count, @Nullable Double minutes) {
    return minutes == null || minutes <= 0 ? null : Values.round(count / minutes, 3);
  }

  /** The database vendor of a JDBC target text, or null. */
  static @Nullable String vendor(String target) {
    if (target == null) {
      return null;
    }
    Matcher m = VENDOR.matcher(target);
    if (!m.matches()) {
      return null;
    }
    String vendor = m.group(1);
    int colon = vendor.lastIndexOf(':');
    if (colon >= 0) {
      vendor = vendor.substring(colon + 1);
    }
    return vendor.isEmpty() ? null : vendor;
  }

  static String appId(int id) {
    return "app:" + id;
  }

  private static @Nullable Integer parseApp(String nodeId) {
    return nodeId.startsWith("app:") ? Integer.valueOf(nodeId.substring(4)) : null;
  }

  private static String key(String from, String to) {
    return from + ">" + to;
  }
}
