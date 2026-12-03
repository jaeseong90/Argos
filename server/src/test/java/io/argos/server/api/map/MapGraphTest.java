/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.stats.StatsViews;
import io.argos.server.storage.query.lookup.MapDirectory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-API-016a: the application map assembly without storage (14 §4.8 map, 15 §9.15): hops from the
 * centre, which databases and hosts are nodes, the {@code client} edge winning over the {@code
 * trace} edge of a pair, the 200-node cap, the host resolution rules and the trace window.
 */
@Tag("req:F-U11")
class MapGraphTest {

  private static final long DB = 0xF000_0000_0000_0001L; // above 2^63: an unsigned key
  private static final long HOST_EXT = 0x7000_0000_0000_0002L;
  private static final long HOST_B = 0x7000_0000_0000_0003L;

  private static Map<Integer, MapGraph.AppMeta> apps(int... ids) {
    Map<Integer, MapGraph.AppMeta> out = new LinkedHashMap<>();
    for (int id : ids) {
      out.put(id, new MapGraph.AppMeta(id, "app-" + id, "prod", "UP"));
    }
    return out;
  }

  private static MapGraph.StatRow stat(int app, long key, long count, long errors, long timeouts) {
    List<Long> buckets = new ArrayList<>(Collections.nCopies(15, 0L));
    buckets.set(2, count); // (2, 5] ms
    return new MapGraph.StatRow(app, key, count, errors, timeouts, count * 4, 4, buckets);
  }

  private static MapGraph.Input input(
      Integer center,
      int depth,
      Map<Integer, MapGraph.AppMeta> apps,
      List<MapGraph.TraceRow> traces,
      List<MapGraph.StatRow> dbs,
      List<MapGraph.StatRow> hosts,
      Map<String, Integer> resolved,
      int maxNodes) {
    Map<Integer, MapGraph.AppTotals> totals = new LinkedHashMap<>();
    apps.keySet().forEach(id -> totals.put(id, new MapGraph.AppTotals(600L * id, 6, 60_000, 25.0)));
    return new MapGraph.Input(
        center,
        depth,
        "prod",
        apps,
        totals,
        traces,
        dbs,
        hosts,
        Map.of(DB, "postgresql://db1:5432/shop"),
        Map.of(HOST_EXT, "https://pay.example:443", HOST_B, "http://b-1:8080"),
        resolved,
        60.0,
        30.0,
        new StatsViews.RawWindow(Instant.EPOCH, Instant.EPOCH.plusSeconds(1800)),
        maxNodes);
  }

  private static List<String> ids(MapViews.AppMap map) {
    return map.nodes().stream().map(MapViews.Node::id).toList();
  }

  private static MapViews.Edge edge(MapViews.AppMap map, String from, String to) {
    return map.edges().stream()
        .filter(e -> e.from().equals(from) && e.to().equals(to))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no edge " + from + " -> " + to));
  }

  @Test
  @DisplayName(
      "T-API-016a depth 1 lists the centre, its callers and callees and the centre's databases"
          + " and hosts; depth 2 adds the next hop and the databases of the first hop")
  void depth() {
    // 1 -> 2 -> 3 -> 4, 5 -> 1; 2 uses the database.
    List<MapGraph.TraceRow> traces =
        List.of(
            new MapGraph.TraceRow(1, 2, 120, 6, 1200, 9.5),
            new MapGraph.TraceRow(2, 3, 60, 0, 600, 4.0),
            new MapGraph.TraceRow(3, 4, 30, 0, 300, 3.0),
            new MapGraph.TraceRow(5, 1, 10, 1, 100, 2.0));
    List<MapGraph.StatRow> dbs = List.of(stat(2, DB, 1000, 10, 0));
    List<MapGraph.StatRow> hosts = List.of(stat(1, HOST_EXT, 50, 5, 2));
    MapGraph.Result one =
        MapGraph.build(input(1, 1, apps(1, 2, 3, 4, 5), traces, dbs, hosts, Map.of(), 200));
    assertThat(ids(one.map())).first().isEqualTo("app:1");
    assertThat(ids(one.map()))
        .containsExactlyInAnyOrder("app:1", "app:2", "app:5", "ext:" + HOST_EXT);
    assertThat(one.map().centerAppId()).isEqualTo(1);
    assertThat(one.map().depth()).isEqualTo(1);
    assertThat(one.truncated()).isFalse();

    MapGraph.Result two =
        MapGraph.build(input(1, 2, apps(1, 2, 3, 4, 5), traces, dbs, hosts, Map.of(), 200));
    assertThat(ids(two.map()))
        .containsExactlyInAnyOrder(
            "app:1",
            "app:2",
            "app:3",
            "app:5",
            "db:" + Long.toUnsignedString(DB),
            "ext:" + HOST_EXT);
    MapViews.Edge trace = edge(two.map(), "app:1", "app:2");
    assertThat(trace.basis()).isEqualTo("trace");
    assertThat(trace.calls()).isEqualTo(120);
    assertThat(trace.callsPerMin()).isEqualTo(4.0); // 120 / 30 trace minutes
    assertThat(trace.errorRate()).isEqualTo(0.05);
    assertThat(trace.p95Ms()).isEqualTo(9.5);
    assertThat(trace.avgMs()).isEqualTo(10.0);
    assertThat(trace.timeoutRate()).isNull();
    assertThat(trace.estimated()).isFalse();

    MapViews.Edge db = edge(two.map(), "app:2", "db:" + Long.toUnsignedString(DB));
    assertThat(db.basis()).isEqualTo("client");
    assertThat(db.callsPerMin()).isEqualTo(16.667); // 1000 / 60 range minutes
    assertThat(db.timeoutRate()).isNull();
    assertThat(db.timeShare()).isEqualTo(0.0667); // 4000 / 60000
    assertThat(db.estimated()).isTrue();
    MapViews.Node dbNode =
        two.map().nodes().stream().filter(n -> n.type().equals("db")).findFirst().orElseThrow();
    assertThat(dbNode.name()).isEqualTo("postgresql://db1:5432/shop");
    assertThat(dbNode.vendor()).isEqualTo("postgresql");
    assertThat(dbNode.dbId()).isEqualTo(Long.toUnsignedString(DB));
    assertThat(dbNode.sqlTimeMs()).isEqualTo(4000);
    assertThat(dbNode.p95Ms()).isEqualTo(4.0); // 2 + 3 x 0.95 = 4.85, capped at the maximum 4
    assertThat(dbNode.instrumented()).isFalse();
    MapViews.Node ext =
        two.map().nodes().stream()
            .filter(n -> n.type().equals("external"))
            .findFirst()
            .orElseThrow();
    assertThat(ext.timeoutRate()).isEqualTo(0.04);
    assertThat(ext.errorRate()).isEqualTo(0.1);
  }

  @Test
  @DisplayName(
      "T-API-016a a host that resolves to an application is that application's node: a client"
          + " edge (timeouts, time share) wins over the trace edge of the pair, and the host name"
          + " is listed on the node")
  void resolvedHost() {
    List<MapGraph.TraceRow> traces = List.of(new MapGraph.TraceRow(1, 2, 7, 0, 70, 1.0));
    List<MapGraph.StatRow> hosts = List.of(stat(1, HOST_B, 90, 9, 3), stat(1, HOST_EXT, 10, 0, 0));
    Map<String, Integer> resolved = Map.of(MapGraph.pair(1, HOST_B), 2);
    MapViews.AppMap map =
        MapGraph.build(input(null, 0, apps(1, 2), traces, List.of(), hosts, resolved, 200)).map();
    assertThat(map.centerAppId()).isNull();
    assertThat(map.depth()).isNull();
    assertThat(ids(map)).containsExactlyInAnyOrder("app:1", "app:2", "ext:" + HOST_EXT);
    MapViews.Edge e = edge(map, "app:1", "app:2");
    assertThat(e.basis()).isEqualTo("client");
    assertThat(e.calls()).isEqualTo(90);
    assertThat(e.timeoutRate()).isEqualTo(0.033333);
    assertThat(e.errorRate()).isEqualTo(0.1);
    assertThat(map.edges()).hasSize(2);
    MapViews.Node b =
        map.nodes().stream().filter(n -> n.id().equals("app:2")).findFirst().orElseThrow();
    assertThat(b.hosts()).containsExactly("http://b-1:8080");
    assertThat(b.instrumented()).isTrue();
    assertThat(b.tps()).isEqualTo(0.333333); // 1200 / 3600 s
  }

  @Test
  @DisplayName(
      "T-API-016a at most maxNodes nodes: the centre first, then by volume; edges to dropped"
          + " nodes are gone and nodes_total counts every node")
  void cap() {
    Map<Integer, MapGraph.AppMeta> apps = apps(1, 2, 3, 4, 5, 6);
    List<MapGraph.TraceRow> traces = new ArrayList<>();
    for (int i = 2; i <= 6; i++) {
      traces.add(new MapGraph.TraceRow(1, i, i, 0, i, 1.0));
    }
    MapGraph.Result r =
        MapGraph.build(input(1, 1, apps, traces, List.of(), List.of(), Map.of(), 3));
    assertThat(r.truncated()).isTrue();
    assertThat(r.map().nodesTotal()).isEqualTo(6);
    // Totals are 600 x id: the busiest after the centre are 6 and 5.
    assertThat(ids(r.map())).containsExactly("app:1", "app:6", "app:5");
    assertThat(r.map().edges())
        .extracting(MapViews.Edge::to)
        .containsExactlyInAnyOrder("app:6", "app:5");
  }

  @Test
  @DisplayName("T-API-016a hops are undirected and stop at the depth")
  void distances() {
    Set<List<Integer>> edges = Set.of(List.of(1, 2), List.of(3, 2), List.of(3, 4));
    assertThat(MapGraph.distances(2, 1, edges)).containsOnlyKeys(2, 1, 3);
    assertThat(MapGraph.distances(1, 2, edges)).containsEntry(3, 2).doesNotContainKey(4);
  }

  @Test
  @DisplayName(
      "T-API-016a host resolution: instance name host:port, instance host plus port, the"
          + " application name in the caller's environment, default ports; ambiguous or unknown"
          + " hosts stay external")
  void hostResolution() {
    HostResolver r =
        new HostResolver(
            List.of(
                new HostResolver.App(1, "order-api", "prod"),
                new HostResolver.App(2, "payment-api", "prod"),
                new HostResolver.App(3, "payment-api", "stage"),
                new HostResolver.App(4, "web", "prod"),
                new HostResolver.App(5, "twin", "prod")),
            List.of(
                new MapDirectory.Endpoint(1, "Order-1:8080", "order-1"),
                new MapDirectory.Endpoint(4, "web-a:443", "web-a.internal"),
                new MapDirectory.Endpoint(5, "dup:9000", "dup"),
                new MapDirectory.Endpoint(2, "dup:9000", "dup"),
                new MapDirectory.Endpoint(99, "ghost:1", "ghost")));
    assertThat(r.resolve("http://order-1:8080", "prod")).isEqualTo(1);
    assertThat(r.resolve("HTTP://ORDER-1:8080/x", "prod")).isEqualTo(1);
    assertThat(r.resolve("https://web-a.internal", "prod")).as("host + default port").isEqualTo(4);
    assertThat(r.resolve("http://payment-api:8080", "prod")).isEqualTo(2);
    assertThat(r.resolve("http://payment-api:8080", "stage")).isEqualTo(3);
    assertThat(r.resolve("http://dup:9000", "prod")).as("two applications").isZero();
    assertThat(r.resolve("http://ghost:1", "prod")).as("not a listed application").isZero();
    assertThat(r.resolve("https://pay.example:443", "prod")).isZero();
    assertThat(r.resolve("not a url", "prod")).isZero();
    assertThat(r.resolve(null, "prod")).isZero();
  }

  @Test
  @DisplayName(
      "T-API-016a the trace window is the last hour of the range up to now, inside the raw"
          + " retention; depth is 1 or 2")
  void windowAndDepth() {
    Instant now = Instant.parse("2026-12-02T12:00:00Z");
    StatsViews.RawWindow w =
        MapService.traceWindow(now.minus(Duration.ofHours(6)), now, now, Duration.ofDays(30));
    assertThat(w.from()).isEqualTo(now.minus(Duration.ofHours(1)));
    assertThat(w.to()).isEqualTo(now);
    StatsViews.RawWindow short15 =
        MapService.traceWindow(now.minus(Duration.ofMinutes(15)), now, now, Duration.ofDays(30));
    assertThat(short15.from()).isEqualTo(now.minus(Duration.ofMinutes(15)));
    assertThat(
            MapService.traceWindow(
                now.minus(Duration.ofDays(40)),
                now.minus(Duration.ofDays(35)),
                now,
                Duration.ofDays(30)))
        .as("older than the raw retention")
        .isNull();
    assertThat(MapController.depth(null)).isEqualTo(1);
    assertThat(MapController.depth(2)).isEqualTo(2);
    assertThatThrownBy(() -> MapController.depth(3)).isInstanceOf(ApiException.class);
  }

  @Test
  @DisplayName("T-API-016a the vendor of a JDBC target text")
  void vendor() {
    assertThat(MapGraph.vendor("mysql://db:3306/shop")).isEqualTo("mysql");
    assertThat(MapGraph.vendor("jdbc:oracle://db:1521/x")).isEqualTo("oracle");
    assertThat(MapGraph.vendor("something")).isNull();
  }
}
