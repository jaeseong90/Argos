/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.topology;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.ndm.topology.TopologyGraph.Device;
import io.argos.server.ndm.topology.TopologyGraph.Iface;
import io.argos.server.ndm.topology.TopologyGraph.Input;
import io.argos.server.ndm.topology.TopologyGraph.Link;
import io.argos.server.ndm.topology.TopologyGraph.ManualLink;
import io.argos.server.ndm.topology.TopologyGraph.Neighbor;
import io.argos.server.ndm.topology.TopologyGraph.Result;
import io.argos.server.ndm.topology.TopologyGraph.Status;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-517a~e: manual links in the topology graph (docs/26 section 3.3, ADR-0011 C-327): a manual
 * link is one more member of its pair, an observation on the same interfaces wins, the status comes
 * from the chosen interfaces, a link to a hidden device is counted and not drawn.
 */
@Tag("req:C-327")
class TopologyGraphManualLinkTest {

  private static final Instant T = Instant.parse("2026-12-10T10:00:00Z");

  private final Device a = new Device(1001, new UUID(0x5000L, 1), "fw-a", false);
  private final Device b = new Device(1002, new UUID(0x5000L, 2), "core-b", false);
  private final Device c = new Device(1003, new UUID(0x5000L, 3), "lb-c", false);

  private static Iface iface(
      long idx, String name, @Nullable String status, @Nullable Double util) {
    return new Iface(
        idx,
        "name:" + name,
        name,
        name,
        name,
        5000L + idx,
        true,
        status,
        1_000_000_000L,
        util,
        util == null ? null : 1.0);
  }

  private Map<UUID, List<Iface>> interfaces() {
    Map<UUID, List<Iface>> m = new HashMap<>();
    m.put(a.id(), List.of(iface(1, "eth1", "up", 10.0), iface(2, "eth2", "down", null)));
    m.put(b.id(), List.of(iface(1, "Gi0/1", "up", 95.0), iface(2, "Gi0/2", "up", 5.0)));
    m.put(c.id(), List.of());
    return m;
  }

  private Neighbor seen(Device local, long localIf, Device remote, String port) {
    return new Neighbor(
        local.id(),
        "lldp",
        localIf,
        "chassis-" + remote.name(),
        port,
        remote.name(),
        null,
        remote.id(),
        T);
  }

  private static ManualLink manual(
      int n, Device x, @Nullable String xIf, Device y, @Nullable String yIf) {
    return new ManualLink(
        new UUID(0x6000L, n),
        x.id(),
        xIf == null ? null : "name:" + xIf,
        xIf,
        y.id(),
        yIf == null ? null : "name:" + yIf,
        yIf);
  }

  private Result build(
      List<Device> devices, Set<UUID> hidden, List<Neighbor> rows, List<ManualLink> manual) {
    return TopologyGraph.build(
        new Input(
            devices, hidden, Set.of(), interfaces(), rows, List.of(), false, false, 80, manual));
  }

  @Test
  @DisplayName(
      "T-SV-517a a manual link between two devices without observation is a link of its own:"
          + " observed manual, protocols [manual], manual_links 1, the id of the pair")
  void manualOnly() {
    Result r = build(List.of(a, c), Set.of(), List.of(), List.of(manual(1, a, "eth1", c, null)));
    assertThat(r.links()).hasSize(1);
    Link l = r.links().get(0);
    assertThat(l.manual()).isTrue();
    assertThat(l.protocols()).containsExactly("manual");
    assertThat(l.manualLinks()).isEqualTo(1);
    assertThat(l.bothSides()).isFalse();
    assertThat(l.stale()).isFalse();
    assertThat(l.id()).isEqualTo(TopologyGraph.linkId("1001", "1003"));
    assertThat(l.members().get(0).manualLinkId()).isEqualTo(new UUID(0x6000L, 1));
    assertThat(l.members().get(0).a().iface()).isEqualTo("eth1");
    assertThat(r.manualObserved()).containsEntry(new UUID(0x6000L, 1), false);
  }

  @Test
  @DisplayName(
      "T-SV-517b an LLDP observation of the same connection wins: the manual link is observed,"
          + " the link stays one observed member, manual_links still counts it")
  void observationWins() {
    List<Neighbor> rows = List.of(seen(a, 1, b, "Gi0/1"));
    Result r = build(List.of(a, b), Set.of(), rows, List.of(manual(1, a, "eth1", b, "Gi0/1")));
    assertThat(r.links()).hasSize(1);
    Link l = r.links().get(0);
    assertThat(l.manual()).isFalse();
    assertThat(l.members()).hasSize(1);
    assertThat(l.protocols()).containsExactly("lldp");
    assertThat(l.manualLinks()).isEqualTo(1);
    assertThat(r.manualObserved()).containsEntry(new UUID(0x6000L, 1), true);
    // Without interfaces any observation between the two devices wins.
    Result any = build(List.of(a, b), Set.of(), rows, List.of(manual(2, a, null, b, null)));
    assertThat(any.manualObserved()).containsEntry(new UUID(0x6000L, 2), true);
  }

  @Test
  @DisplayName(
      "T-SV-517c a manual link on other interfaces than the observation is one more member of the"
          + " pair (a parallel link): protocols lldp and manual, observed one_side")
  void parallelMember() {
    List<Neighbor> rows = List.of(seen(a, 1, b, "Gi0/1"));
    Result r = build(List.of(a, b), Set.of(), rows, List.of(manual(1, a, "eth2", b, "Gi0/2")));
    Link l = r.links().get(0);
    assertThat(l.members()).hasSize(2);
    assertThat(l.manual()).isFalse();
    assertThat(l.protocols()).containsExactly("lldp", "manual");
    assertThat(l.bothSides()).as("only the observed member counts").isFalse();
    assertThat(r.manualObserved()).containsEntry(new UUID(0x6000L, 1), false);
  }

  @Test
  @DisplayName(
      "T-SV-517d the status of a manual member comes from its interfaces: down when one is down,"
          + " high_util over the threshold, unknown without a monitored interface")
  void status() {
    Result down =
        build(List.of(a, b), Set.of(), List.of(), List.of(manual(1, a, "eth2", b, "Gi0/2")));
    assertThat(down.links().get(0).status()).isEqualTo(Status.DOWN);
    Result hot =
        build(List.of(a, b), Set.of(), List.of(), List.of(manual(1, a, "eth1", b, "Gi0/1")));
    assertThat(hot.links().get(0).status()).isEqualTo(Status.HIGH_UTIL);
    Result unknown =
        build(List.of(a, c), Set.of(), List.of(), List.of(manual(1, a, null, c, null)));
    assertThat(unknown.links().get(0).status()).isEqualTo(Status.UNKNOWN);
  }

  @Test
  @DisplayName(
      "T-SV-517e a manual link to a device the user may not see is not drawn; the hidden device"
          + " is counted (SEC-132)")
  void hidden() {
    Result r =
        build(List.of(a), Set.of(b.id()), List.of(), List.of(manual(1, a, "eth1", b, "Gi0/1")));
    assertThat(r.links()).isEmpty();
    assertThat(r.hiddenDevices()).isEqualTo(1);
    assertThat(r.manualObserved()).isEmpty();
  }
}
