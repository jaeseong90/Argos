/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import io.argos.server.auth.VisibleApps;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The map of a user who sees only some applications (ADR-0010 C-276): the nodes of hidden
 * applications are dropped, every edge between a visible node and a hidden application becomes an
 * edge to one node {@value #RESTRICTED_ID} of type {@code restricted} (no name, no environment, no
 * figures; one edge per visible node and direction, the calls summed), edges among hidden
 * applications are dropped, and so are the database and host nodes that only hidden applications
 * reach. The map is built as for every application first, so the edges to hidden applications are
 * known; nothing of a hidden application but the existence of such a call leaves the server.
 */
final class MapRedaction {

  /** The id of the one node that stands for every hidden application. */
  static final String RESTRICTED_ID = "restricted";

  /** Its type. */
  static final String RESTRICTED_TYPE = "restricted";

  private MapRedaction() {}

  /** The map as {@code visible} may see it; unchanged for a user who sees every application. */
  static MapViews.AppMap redact(MapViews.AppMap map, VisibleApps visible) {
    if (visible.all()) {
      return map;
    }
    Set<String> hidden = new HashSet<>();
    Set<String> apps = new HashSet<>();
    for (MapViews.Node n : map.nodes()) {
      if ("app".equals(n.type())) {
        apps.add(n.id());
        if (n.appId() == null || !visible.contains(n.appId())) {
          hidden.add(n.id());
        }
      }
    }
    // Edges: visible-to-visible stay; visible-to-hidden (either direction) go to RESTRICTED_ID.
    Map<String, MapViews.Edge> merged = new LinkedHashMap<>();
    Set<String> reached = new HashSet<>();
    for (MapViews.Edge e : map.edges()) {
      boolean fromHidden = hidden.contains(e.from());
      boolean toHidden = hidden.contains(e.to());
      if (fromHidden && toHidden) {
        continue;
      }
      if (!fromHidden && !toHidden) {
        merged.put(e.from() + "\u0000" + e.to() + "\u0000" + e.basis(), e);
        reached.add(e.from());
        reached.add(e.to());
        continue;
      }
      if (!apps.contains(fromHidden ? e.to() : e.from())) {
        // A hidden application's database or host: gone with it.
        continue;
      }
      String from = fromHidden ? RESTRICTED_ID : e.from();
      String to = toHidden ? RESTRICTED_ID : e.to();
      String key = from + "\u0000" + to;
      MapViews.Edge old = merged.get(key);
      long calls = (old == null ? 0 : old.calls()) + e.calls();
      merged.put(
          key,
          new MapViews.Edge(from, to, "trace", calls, null, null, null, null, null, null, true));
      reached.add(fromHidden ? e.to() : e.from());
    }
    boolean restricted = merged.keySet().stream().anyMatch(k -> k.contains(RESTRICTED_ID));
    List<MapViews.Node> nodes = new ArrayList<>();
    for (MapViews.Node n : map.nodes()) {
      if (hidden.contains(n.id())) {
        continue;
      }
      if (!"app".equals(n.type()) && !reached.contains(n.id())) {
        // A database or host that only hidden applications call.
        continue;
      }
      nodes.add(n);
    }
    // Edges whose visible end was a database or host dropped above cannot remain.
    Set<String> kept = new HashSet<>();
    nodes.forEach(n -> kept.add(n.id()));
    if (restricted) {
      kept.add(RESTRICTED_ID);
      nodes.add(restrictedNode());
    }
    List<MapViews.Edge> edges = new ArrayList<>();
    for (MapViews.Edge e : merged.values()) {
      if (kept.contains(e.from()) && kept.contains(e.to())) {
        edges.add(e);
      }
    }
    Integer center =
        map.centerAppId() != null && visible.contains(map.centerAppId()) ? map.centerAppId() : null;
    return new MapViews.AppMap(
        center,
        map.depth(),
        map.env(),
        List.copyOf(nodes),
        List.copyOf(edges),
        nodes.size(),
        map.rangeMinutes(),
        map.traceWindow());
  }

  private static MapViews.Node restrictedNode() {
    return new MapViews.Node(
        RESTRICTED_ID,
        RESTRICTED_TYPE,
        null,
        "",
        null,
        null,
        null,
        null,
        null,
        List.of(),
        true,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        false);
  }
}
