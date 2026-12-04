/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.VisibleApps;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-062d: the application map for a user who sees only some applications (ADR-0010 C-276, PM
 * decision): hidden applications disappear, edges to them become edges to one {@code restricted}
 * node without a name, and databases and hosts that only hidden applications call go too.
 */
@Tag("req:SEC-50")
class MapRedactionTest {

  private static MapViews.Node app(int id, String name) {
    return new MapViews.Node(
        "app:" + id,
        "app",
        id,
        name,
        "prod",
        "UP",
        null,
        null,
        null,
        List.of(),
        true,
        10,
        1.0,
        1.0,
        5.0,
        0.0,
        null,
        null,
        false);
  }

  private static MapViews.Node db(String id, String name) {
    return new MapViews.Node(
        id,
        "db",
        null,
        name,
        null,
        null,
        id,
        "postgres",
        null,
        List.of(),
        true,
        10,
        1.0,
        null,
        5.0,
        0.0,
        0.0,
        10L,
        false);
  }

  private static MapViews.Edge edge(String from, String to, long calls) {
    return new MapViews.Edge(from, to, "trace", calls, 1.0, 2.0, 3.0, 0.0, 0.0, 0.5, false);
  }

  private static MapViews.AppMap map() {
    return new MapViews.AppMap(
        null,
        null,
        "prod",
        List.of(
            app(1, "orders"),
            app(2, "payments"),
            app(3, "ledger"),
            db("db:7", "orders-db"),
            db("db:8", "ledger-db")),
        List.of(
            edge("app:1", "app:2", 5),
            edge("app:1", "app:3", 2),
            edge("app:2", "app:3", 9),
            edge("app:3", "app:1", 4),
            edge("app:1", "db:7", 20),
            edge("app:3", "db:8", 30)),
        5,
        60,
        null);
  }

  @Test
  @DisplayName(
      "T-SV-062d hidden applications become one restricted node (no name, calls summed per"
          + " direction); their databases and edges among them are gone")
  void restricted() {
    MapViews.AppMap out = MapRedaction.redact(map(), VisibleApps.only(Set.of(1)));
    assertThat(out.nodes())
        .extracting(MapViews.Node::id)
        .containsExactly("app:1", "db:7", "restricted");
    MapViews.Node r = out.nodes().get(2);
    assertThat(r.type()).isEqualTo("restricted");
    assertThat(r.name()).isEmpty();
    assertThat(r.appId()).isNull();
    assertThat(r.env()).isNull();
    assertThat(out.edges())
        .extracting(e -> e.from() + ">" + e.to() + ":" + e.calls())
        .containsExactlyInAnyOrder("app:1>restricted:7", "restricted>app:1:4", "app:1>db:7:20");
    assertThat(out.toString()).doesNotContain("payments", "ledger");
    assertThat(out.nodesTotal()).isEqualTo(3);
  }

  @Test
  @DisplayName("T-SV-062d no restricted node without an edge to a hidden application")
  void noEdgeNoNode() {
    MapViews.AppMap out = MapRedaction.redact(map(), VisibleApps.only(Set.of(1, 2, 3)));
    assertThat(out.nodes()).extracting(MapViews.Node::type).doesNotContain("restricted");
    assertThat(out.edges()).hasSize(6);
    MapViews.AppMap none = MapRedaction.redact(map(), VisibleApps.only(Set.of()));
    assertThat(none.nodes()).isEmpty();
    assertThat(none.edges()).isEmpty();
  }

  @Test
  @DisplayName("T-SV-062d a user who sees every application gets the map unchanged")
  void all() {
    MapViews.AppMap m = map();
    assertThat(MapRedaction.redact(m, VisibleApps.ALL)).isSameAs(m);
  }
}
