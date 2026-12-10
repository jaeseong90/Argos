/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.topology;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The impact of one device of docs/26 section 3.3: what the network loses when that device goes
 * down. A pure function of its input (no I/O, no clock); the same input gives the same answer.
 *
 * <ul>
 *   <li>The graph: physical links (LLDP and CDP observations and manual links, both directions) and
 *       administrator dependencies (from the upstream device to the dependent one only). Hidden
 *       devices are part of it (they carry traffic); the caller leaves them out of what it shows.
 *   <li>The roots of the failed device's connected part: the devices at the top of its dependencies
 *       (dependents but no upstream device); without dependencies the core, the device with the
 *       most physical links (of the map's scope when there is one; ties by name, then id).
 *   <li>Affected: the nodes the roots reach with the failed device and do not reach without it, and
 *       the failed device's dependents up to {@value #MAX_DEPENDENCY_DEPTH} levels. When the failed
 *       device is the only root, its whole connected part is affected.
 * </ul>
 */
public final class TopologyImpact {

  /** The deepest dependency chain followed (as the dependency trigger allows, V035). */
  public static final int MAX_DEPENDENCY_DEPTH = 8;

  private TopologyImpact() {}

  /**
   * A node of the graph.
   *
   * @param id the node id (entity id of a device, {@code u:...} of an unmanaged neighbour)
   * @param name its name (case-insensitive tie breaks)
   * @param device whether it is an Argos device (only devices are roots)
   * @param inScope whether it is in the map's scope (core selection; every node without a map)
   */
  public record Node(String id, String name, boolean device, boolean inScope) {}

  /**
   * The input.
   *
   * @param nodes every node
   * @param links physical links: two node ids each (any order, duplicates allowed)
   * @param dependencies administrator dependencies: dependent node id, upstream node id
   * @param failed the node id of the failed device
   */
  public record Input(
      List<Node> nodes, List<String[]> links, List<String[]> dependencies, String failed) {}

  /** Why a node is affected. */
  public enum Reason {
    /** It depends on the failed device (directly or through other dependents). */
    DEPENDENCY,
    /** Every path from the roots to it goes through the failed device. */
    PATH;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** How the root was chosen. */
  public enum Basis {
    /** The top of the dependencies. */
    DEPENDENCY,
    /** The device with the most links. */
    CORE,
    /** The failed device is the only root. */
    SELF,
    /** The failed device has no link and no dependency. */
    NONE;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * The answer.
   *
   * @param roots the roots (node ids, in name order)
   * @param basis how they were chosen
   * @param affected affected node id to its reason, in name order
   * @param links the physical links between nodes of the failed device and the affected nodes (two
   *     node ids each, the lower first, no duplicates)
   */
  public record Result(
      List<String> roots, Basis basis, Map<String, Reason> affected, List<String[]> links) {}

  /** Computes the impact. */
  public static Result compute(Input in) {
    Map<String, Node> nodes = new LinkedHashMap<>();
    for (Node n : in.nodes()) {
      nodes.put(n.id(), n);
    }
    String failed = in.failed();
    Map<String, Set<String>> adjacent = new HashMap<>();
    for (String[] l : in.links()) {
      if (l[0].equals(l[1]) || !nodes.containsKey(l[0]) || !nodes.containsKey(l[1])) {
        continue;
      }
      adjacent.computeIfAbsent(l[0], k -> new LinkedHashSet<>()).add(l[1]);
      adjacent.computeIfAbsent(l[1], k -> new LinkedHashSet<>()).add(l[0]);
    }
    Map<String, Set<String>> dependents = new HashMap<>();
    Map<String, Set<String>> upstream = new HashMap<>();
    for (String[] d : in.dependencies()) {
      if (d[0].equals(d[1]) || !nodes.containsKey(d[0]) || !nodes.containsKey(d[1])) {
        continue;
      }
      dependents.computeIfAbsent(d[1], k -> new LinkedHashSet<>()).add(d[0]);
      upstream.computeIfAbsent(d[0], k -> new LinkedHashSet<>()).add(d[1]);
    }
    if (!nodes.containsKey(failed)) {
      return new Result(List.of(), Basis.NONE, Map.of(), List.of());
    }
    // The connected part of the failed device (links and dependencies, either direction).
    Set<String> part = new LinkedHashSet<>();
    ArrayDeque<String> queue = new ArrayDeque<>();
    part.add(failed);
    queue.add(failed);
    while (!queue.isEmpty()) {
      String n = queue.poll();
      for (Set<String> next :
          List.of(
              adjacent.getOrDefault(n, Set.of()),
              dependents.getOrDefault(n, Set.of()),
              upstream.getOrDefault(n, Set.of()))) {
        for (String m : next) {
          if (part.add(m)) {
            queue.add(m);
          }
        }
      }
    }
    if (part.size() == 1) {
      return new Result(List.of(), Basis.NONE, Map.of(), List.of());
    }
    Comparator<String> byName =
        Comparator.comparing((String id) -> nodes.get(id).name().toLowerCase(Locale.ROOT))
            .thenComparing(id -> id);
    // Roots: the tops of the dependencies, else the core.
    List<String> roots = new ArrayList<>();
    Basis basis;
    for (String n : part) {
      if (nodes.get(n).device()
          && !dependents.getOrDefault(n, Set.of()).isEmpty()
          && upstream.getOrDefault(n, Set.of()).isEmpty()) {
        roots.add(n);
      }
    }
    if (!roots.isEmpty()) {
      basis = Basis.DEPENDENCY;
    } else {
      String core = core(part, nodes, adjacent, byName, true);
      if (core == null) {
        core = core(part, nodes, adjacent, byName, false);
      }
      if (core != null) {
        roots.add(core);
      }
      basis = Basis.CORE;
    }
    roots.sort(byName);
    Map<String, Reason> affected = new HashMap<>();
    if (roots.size() == 1 && roots.get(0).equals(failed)) {
      basis = Basis.SELF;
      for (String n : part) {
        if (!n.equals(failed)) {
          affected.put(n, Reason.PATH);
        }
      }
    } else {
      Set<String> before = reach(roots, null, adjacent, dependents);
      List<String> others = new ArrayList<>(roots);
      others.remove(failed);
      Set<String> after = reach(others, failed, adjacent, dependents);
      for (String n : before) {
        if (!n.equals(failed) && !after.contains(n)) {
          affected.put(n, Reason.PATH);
        }
      }
    }
    // The dependents of the failed device, whatever other path reaches them.
    Set<String> level = new LinkedHashSet<>(dependents.getOrDefault(failed, Set.of()));
    Set<String> seen = new HashSet<>();
    seen.add(failed);
    for (int depth = 1; depth <= MAX_DEPENDENCY_DEPTH && !level.isEmpty(); depth++) {
      Set<String> next = new LinkedHashSet<>();
      for (String n : level) {
        if (!seen.add(n)) {
          continue;
        }
        affected.put(n, Reason.DEPENDENCY);
        next.addAll(dependents.getOrDefault(n, Set.of()));
      }
      level = next;
    }
    List<String> order = new ArrayList<>(affected.keySet());
    order.sort(byName);
    Map<String, Reason> sorted = new LinkedHashMap<>();
    for (String n : order) {
      sorted.put(n, affected.get(n));
    }
    // The links inside the failed device and the affected nodes.
    Set<String> inside = new HashSet<>(affected.keySet());
    inside.add(failed);
    Set<String> pairs = new HashSet<>();
    List<String[]> links = new ArrayList<>();
    for (String n : order.isEmpty() ? List.<String>of() : concat(failed, order)) {
      for (String m : adjacent.getOrDefault(n, Set.of())) {
        if (!inside.contains(m)) {
          continue;
        }
        String lo = n.compareTo(m) <= 0 ? n : m;
        String hi = lo.equals(n) ? m : n;
        if (pairs.add(lo + "|" + hi)) {
          links.add(new String[] {lo, hi});
        }
      }
    }
    links.sort(Comparator.comparing((String[] l) -> l[0]).thenComparing(l -> l[1]));
    return new Result(List.copyOf(roots), basis, sorted, links);
  }

  /** The device of the part with the most links ({@code scoped}: of the map's scope only). */
  private static @Nullable String core(
      Set<String> part,
      Map<String, Node> nodes,
      Map<String, Set<String>> adjacent,
      Comparator<String> byName,
      boolean scoped) {
    String best = null;
    int bestDegree = -1;
    for (String n : part) {
      Node node = nodes.get(n);
      if (!node.device() || (scoped && !node.inScope())) {
        continue;
      }
      int degree = adjacent.getOrDefault(n, Set.of()).size();
      if (degree > bestDegree || (degree == bestDegree && byName.compare(n, best) < 0)) {
        best = n;
        bestDegree = degree;
      }
    }
    return best;
  }

  /**
   * The nodes the roots reach over links (either direction) and dependencies (upstream to
   * dependent), without {@code without}.
   */
  private static Set<String> reach(
      List<String> roots,
      @Nullable String without,
      Map<String, Set<String>> adjacent,
      Map<String, Set<String>> dependents) {
    Set<String> seen = new HashSet<>();
    ArrayDeque<String> queue = new ArrayDeque<>();
    for (String r : roots) {
      if (!r.equals(without) && seen.add(r)) {
        queue.add(r);
      }
    }
    while (!queue.isEmpty()) {
      String n = queue.poll();
      for (Set<String> next :
          List.of(adjacent.getOrDefault(n, Set.of()), dependents.getOrDefault(n, Set.of()))) {
        for (String m : next) {
          if (!m.equals(without) && seen.add(m)) {
            queue.add(m);
          }
        }
      }
    }
    return seen;
  }

  private static List<String> concat(String first, List<String> rest) {
    List<String> out = new ArrayList<>(rest.size() + 1);
    out.add(first);
    out.addAll(rest);
    return out;
  }
}
