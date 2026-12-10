/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.topology;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.ndm.topology.TopologyImpact.Basis;
import io.argos.server.ndm.topology.TopologyImpact.Input;
import io.argos.server.ndm.topology.TopologyImpact.Node;
import io.argos.server.ndm.topology.TopologyImpact.Reason;
import io.argos.server.ndm.topology.TopologyImpact.Result;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-515a~h: the impact of a device of docs/26 section 3.3 (ADR-0011 C-327): the root (the top of
 * the dependencies, else the core with the most links), what the root no longer reaches without the
 * device, the dependents, the device as its own root, links of the affected part, determinism and
 * the time on 5,000 devices.
 */
@Tag("req:C-327")
class TopologyImpactTest {

  private static Node d(String id) {
    return new Node(id, "dev-" + id, true, true);
  }

  private static String[] l(String a, String b) {
    return new String[] {a, b};
  }

  /** core 1 with distribution 2 and 3; access 4 and 5 under 2, 6 under 3; 7 behind 4. */
  private static List<String[]> tree() {
    return List.of(l("1", "2"), l("1", "3"), l("2", "4"), l("2", "5"), l("3", "6"), l("4", "7"));
  }

  private static List<Node> nodes(String... ids) {
    List<Node> out = new ArrayList<>();
    for (String id : ids) {
      out.add(d(id));
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-515a without dependencies the core is the device with the most links; an access switch"
          + " takes down what hangs below it, and the links inside that part")
  void coreAndPath() {
    Result r =
        TopologyImpact.compute(
            new Input(nodes("1", "2", "3", "4", "5", "6", "7"), tree(), List.of(), "4"));
    assertThat(r.basis()).isEqualTo(Basis.CORE);
    assertThat(r.roots()).as("2 has three links: 1, 4 and 5").containsExactly("2");
    assertThat(r.affected()).containsExactlyInAnyOrderEntriesOf(Map.of("7", Reason.PATH));
    assertThat(r.links()).extracting(x -> x[0] + "-" + x[1]).containsExactly("4-7");
  }

  @Test
  @DisplayName(
      "T-SV-515b with a uplink-heavy core: the core is chosen, a distribution switch takes down"
          + " its access switches and what is behind them, reason path")
  void distribution() {
    List<String[]> links = new ArrayList<>(tree());
    links.add(l("1", "8"));
    links.add(l("1", "9"));
    Result r =
        TopologyImpact.compute(
            new Input(nodes("1", "2", "3", "4", "5", "6", "7", "8", "9"), links, List.of(), "2"));
    assertThat(r.basis()).isEqualTo(Basis.CORE);
    assertThat(r.roots()).containsExactly("1");
    assertThat(r.affected())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("4", Reason.PATH, "5", Reason.PATH, "7", Reason.PATH));
    assertThat(r.affected().keySet()).as("by name").containsExactly("4", "5", "7");
    assertThat(r.links()).extracting(x -> x[0] + "-" + x[1]).containsExactly("2-4", "2-5", "4-7");
  }

  @Test
  @DisplayName(
      "T-SV-515c a redundant path keeps a device: two uplinks to two cores, one switch down,"
          + " nothing else is lost")
  void redundancy() {
    List<String[]> links =
        List.of(l("1", "2"), l("1", "3"), l("2", "4"), l("3", "4"), l("1", "5"), l("1", "6"));
    Result r =
        TopologyImpact.compute(
            new Input(nodes("1", "2", "3", "4", "5", "6"), links, List.of(), "2"));
    assertThat(r.roots()).containsExactly("1");
    assertThat(r.affected()).isEmpty();
    assertThat(r.links()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-515d the root itself down: its whole connected part is affected (basis self); a"
          + " device without link nor dependency affects nothing (basis none)")
  void selfAndNone() {
    List<String[]> links = new ArrayList<>(tree());
    links.add(l("1", "8"));
    Result r =
        TopologyImpact.compute(
            new Input(nodes("1", "2", "3", "4", "5", "6", "7", "8", "9"), links, List.of(), "1"));
    assertThat(r.basis()).isEqualTo(Basis.SELF);
    assertThat(r.affected().keySet()).containsExactlyInAnyOrder("2", "3", "4", "5", "6", "7", "8");
    assertThat(r.affected().keySet()).doesNotContain("9", "1");
    Result alone =
        TopologyImpact.compute(
            new Input(nodes("1", "2", "3", "4", "5", "6", "7", "8", "9"), links, List.of(), "9"));
    assertThat(alone.basis()).isEqualTo(Basis.NONE);
    assertThat(alone.roots()).isEmpty();
    assertThat(alone.affected()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-515e administrator dependencies: the top of the dependencies is the root, a device"
          + " with dependents takes them down (reason dependency, 8 levels) even when a link still"
          + " reaches them")
  void dependencies() {
    // 10 is a firewall all the others depend on; 11 depends on 12 that depends on 13.
    List<String[]> links = List.of(l("10", "11"), l("10", "12"), l("10", "13"), l("12", "13"));
    List<String[]> deps = List.of(l("11", "10"), l("12", "10"), l("13", "12"));
    Result r = TopologyImpact.compute(new Input(nodes("10", "11", "12", "13"), links, deps, "12"));
    assertThat(r.basis()).isEqualTo(Basis.DEPENDENCY);
    assertThat(r.roots()).containsExactly("10");
    assertThat(r.affected()).containsExactlyInAnyOrderEntriesOf(Map.of("13", Reason.DEPENDENCY));
    // A chain of 10 dependents with links from the top to the last two: 8 levels are followed.
    List<Node> chain = new ArrayList<>();
    List<String[]> chainDeps = new ArrayList<>();
    for (int i = 0; i <= 10; i++) {
      chain.add(d("c" + i));
      if (i > 0) {
        chainDeps.add(l("c" + i, "c" + (i - 1)));
      }
    }
    chain.add(d("top"));
    chainDeps.add(l("c0", "top"));
    Result deep =
        TopologyImpact.compute(
            new Input(chain, List.of(l("top", "c9"), l("top", "c10")), chainDeps, "c0"));
    assertThat(deep.roots()).containsExactly("top");
    assertThat(deep.affected().keySet())
        .containsExactlyInAnyOrder("c1", "c2", "c3", "c4", "c5", "c6", "c7", "c8");
    assertThat(deep.affected().values()).containsOnly(Reason.DEPENDENCY);
  }

  @Test
  @DisplayName(
      "T-SV-515f unmanaged neighbours are affected nodes but never roots; with a map the core is"
          + " chosen among the map's devices")
  void unmanagedAndScope() {
    List<Node> nodes = new ArrayList<>(nodes("1", "2", "3"));
    nodes.add(new Node("u:aaaaaaaaaaaaaaaa", "phone", false, true));
    nodes.add(new Node("u:bbbbbbbbbbbbbbbb", "ap", false, true));
    nodes.add(new Node("u:cccccccccccccccc", "cam", false, true));
    List<String[]> links =
        List.of(
            l("1", "2"),
            l("2", "3"),
            l("3", "u:aaaaaaaaaaaaaaaa"),
            l("3", "u:bbbbbbbbbbbbbbbb"),
            l("3", "u:cccccccccccccccc"));
    Result r = TopologyImpact.compute(new Input(nodes, links, List.of(), "2"));
    assertThat(r.roots()).as("3 has four links").containsExactly("3");
    assertThat(r.affected().keySet()).containsExactly("1");
    List<Node> scoped = new ArrayList<>();
    scoped.add(d("1"));
    scoped.add(d("2"));
    scoped.add(new Node("3", "dev-3", true, false));
    scoped.addAll(nodes.subList(3, 6));
    Result s = TopologyImpact.compute(new Input(scoped, links, List.of(), "2"));
    assertThat(s.roots()).as("of the map's devices 1 and 2, 2 has more links").containsExactly("2");
    assertThat(s.basis()).isEqualTo(Basis.SELF);
  }

  @Test
  @DisplayName("T-SV-515g the same input in another order gives the same answer")
  void deterministic() {
    List<String[]> links = new ArrayList<>(tree());
    links.add(l("1", "8"));
    links.add(l("1", "9"));
    List<Node> nodes = nodes("1", "2", "3", "4", "5", "6", "7", "8", "9");
    Result first = TopologyImpact.compute(new Input(nodes, links, List.of(), "2"));
    List<Node> shuffledNodes = new ArrayList<>(nodes);
    List<String[]> shuffledLinks = new ArrayList<>();
    for (String[] x : links) {
      shuffledLinks.add(new String[] {x[1], x[0]});
    }
    Collections.shuffle(shuffledNodes, new Random(7));
    Collections.shuffle(shuffledLinks, new Random(7));
    Result again = TopologyImpact.compute(new Input(shuffledNodes, shuffledLinks, List.of(), "2"));
    assertThat(again.roots()).isEqualTo(first.roots());
    assertThat(again.affected()).containsExactlyEntriesOf(first.affected());
    assertThat(again.links())
        .extracting(x -> x[0] + "-" + x[1])
        .containsExactlyElementsOf(first.links().stream().map(x -> x[0] + "-" + x[1]).toList());
  }

  @Test
  @DisplayName(
      "T-SV-515h 5,000 devices (a three-tier network with redundant uplinks and 20,000 links):"
          + " the impact of a distribution switch takes under one second")
  void fiveThousandDevices() {
    List<Node> nodes = new ArrayList<>();
    List<String[]> links = new ArrayList<>();
    nodes.add(d("core-1"));
    nodes.add(d("core-2"));
    links.add(l("core-1", "core-2"));
    int dist = 100;
    for (int i = 0; i < dist; i++) {
      String id = "dist-" + i;
      nodes.add(d(id));
      links.add(l(id, "core-1"));
      links.add(l(id, "core-2"));
    }
    Random random = new Random(42);
    for (int i = 0; nodes.size() < 5000; i++) {
      String id = "acc-" + i;
      nodes.add(d(id));
      int up = i % dist;
      links.add(l(id, "dist-" + up));
      if (i % 3 != 0) {
        links.add(l(id, "dist-" + ((up + 1) % dist)));
      }
      while (links.size() < 4 * nodes.size()) {
        links.add(l(id, "acc-" + random.nextInt(i + 1)));
      }
    }
    assertThat(nodes).hasSize(5000);
    // Warm once, then measure.
    TopologyImpact.compute(new Input(nodes, links, List.of(), "dist-0"));
    long start = System.nanoTime();
    Result r = TopologyImpact.compute(new Input(nodes, links, List.of(), "dist-0"));
    long ms = (System.nanoTime() - start) / 1_000_000;
    System.out.println("[c327-impact] devices=5000 links=" + links.size() + " ms=" + ms);
    assertThat(ms).isLessThan(1000);
    assertThat(r.basis()).isEqualTo(Basis.CORE);
  }
}
