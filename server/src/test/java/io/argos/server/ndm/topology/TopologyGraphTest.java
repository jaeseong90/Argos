/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.topology;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.ndm.topology.TopologyGraph.Device;
import io.argos.server.ndm.topology.TopologyGraph.End;
import io.argos.server.ndm.topology.TopologyGraph.Iface;
import io.argos.server.ndm.topology.TopologyGraph.Input;
import io.argos.server.ndm.topology.TopologyGraph.Link;
import io.argos.server.ndm.topology.TopologyGraph.Neighbor;
import io.argos.server.ndm.topology.TopologyGraph.Result;
import io.argos.server.ndm.topology.TopologyGraph.Status;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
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
 * T-SV-401a~j: the topology graph of docs/25 section 2 built from neighbour rows: links and their
 * stable ids, bundles, the status priority, unmanaged neighbours, hidden devices, unresolved remote
 * ports, freshness, dependencies and the limits.
 */
@Tag("req:C-322")
class TopologyGraphTest {

  private static final Instant T = Instant.parse("2026-12-09T10:00:00Z");

  private static UUID uuid(int n) {
    return new UUID(0x4000L, n);
  }

  private static Device device(int n, String name) {
    return new Device(1000L + n, uuid(n), name, false);
  }

  private static Iface iface(
      long ifIndex,
      String name,
      boolean monitored,
      @Nullable String status,
      @Nullable Double util) {
    return new Iface(
        ifIndex,
        "name:" + name,
        name,
        name,
        "GigabitEthernet" + name,
        monitored ? 5000L + ifIndex : null,
        monitored,
        status,
        1_000_000_000L,
        util,
        util == null ? null : 1.0);
  }

  private static Neighbor seen(
      Device local, long localIf, @Nullable Device remote, String chassis, String port) {
    return new Neighbor(
        local.id(),
        "lldp",
        localIf,
        chassis,
        port,
        remote == null ? "phone-" + chassis : remote.name(),
        remote == null ? "10.0.0.9" : null,
        remote == null ? null : remote.id(),
        T);
  }

  private static Input input(
      List<Device> devices,
      Map<UUID, List<Iface>> interfaces,
      List<Neighbor> neighbors,
      boolean unmanaged) {
    return new Input(
        devices, Set.of(), Set.of(), interfaces, neighbors, List.of(), unmanaged, false, 80);
  }

  private final Device a = device(1, "core-a");
  private final Device b = device(2, "access-b");

  private Map<UUID, List<Iface>> upInterfaces() {
    Map<UUID, List<Iface>> m = new HashMap<>();
    m.put(a.id(), List.of(iface(1, "Gi0/1", true, "up", 10.0), iface(2, "Gi0/2", true, "up", 5.0)));
    m.put(b.id(), List.of(iface(1, "Gi0/1", true, "up", 12.0), iface(2, "Gi0/2", true, "up", 3.0)));
    return m;
  }

  @Test
  @DisplayName(
      "T-SV-401a both sides report one link: one link and one member, both_sides, the node ids are"
          + " the unsigned entity ids and the link id the same whatever the input order")
  void bothSides() {
    List<Neighbor> rows =
        new ArrayList<>(
            List.of(seen(a, 1, b, "chassis-b", "Gi0/1"), seen(b, 1, a, "chassis-a", "Gi0/1")));
    Result r = TopologyGraph.build(input(List.of(a, b), upInterfaces(), rows, true));
    assertThat(r.links()).hasSize(1);
    Link l = r.links().get(0);
    assertThat(l.a()).isEqualTo("1001");
    assertThat(l.b()).isEqualTo("1002");
    assertThat(l.members()).hasSize(1);
    assertThat(l.bothSides()).isTrue();
    assertThat(l.protocols()).containsExactly("lldp");
    assertThat(l.status()).isEqualTo(Status.OK);
    assertThat(l.id()).matches("[0-9a-f]{16}").isEqualTo(TopologyGraph.linkId("1002", "1001"));
    assertThat(r.unmanaged()).as("matched neighbours are never unmanaged").isEmpty();
    Collections.reverse(rows);
    Result again = TopologyGraph.build(input(List.of(b, a), upInterfaces(), rows, true));
    assertThat(again.links().get(0).id()).isEqualTo(l.id());
    assertThat(again.links().get(0).members().get(0).id()).isEqualTo(l.members().get(0).id());
  }

  @Test
  @DisplayName(
      "T-SV-401b a bundle: two interface pairs between the same nodes are one link of two members;"
          + " one member down makes the link down with members_down 1, the speed and the highest"
          + " monitored utilisation are the link's")
  void bundle() {
    Map<UUID, List<Iface>> ifs = upInterfaces();
    ifs.put(
        b.id(),
        List.of(iface(1, "Gi0/1", true, "up", 12.0), iface(2, "Gi0/2", true, "down", null)));
    List<Neighbor> rows =
        List.of(
            seen(a, 1, b, "chassis-b", "Gi0/1"),
            seen(b, 1, a, "chassis-a", "Gi0/1"),
            seen(a, 2, b, "chassis-b", "Gi0/2"),
            seen(b, 2, a, "chassis-a", "Gi0/2"));
    Result r = TopologyGraph.build(input(List.of(a, b), ifs, rows, false));
    assertThat(r.links()).hasSize(1);
    Link l = r.links().get(0);
    assertThat(l.members()).hasSize(2);
    assertThat(l.members()).extracting(m -> m.a().iface()).containsExactly("Gi0/1", "Gi0/2");
    assertThat(l.status()).isEqualTo(Status.DOWN);
    assertThat(l.membersDown()).isEqualTo(1);
    assertThat(l.speedBps()).isEqualTo(1_000_000_000L);
    assertThat(l.utilizationPercent()).isEqualTo(12.0);
    assertThat(l.members().get(0).id()).isNotEqualTo(l.members().get(1).id());
  }

  @Test
  @DisplayName(
      "T-SV-401c status priority: down over high_util over ok over unknown; only monitored ends"
          + " count and the threshold is inclusive")
  void statusPriority() {
    End downEnd = new End("1", "Gi0/1", iface(1, "Gi0/1", true, "down", null));
    End high = new End("2", "Gi0/1", iface(1, "Gi0/1", true, "up", 80.0));
    End ok = new End("2", "Gi0/1", iface(1, "Gi0/1", true, "up", 79.9));
    End unmonitoredDown = new End("2", "Gi0/2", iface(2, "Gi0/2", false, "down", 99.0));
    End unmanaged = new End("u:0000000000000001", "port 7", null);
    assertThat(TopologyGraph.status(downEnd, high, 80)).isEqualTo(Status.DOWN);
    assertThat(TopologyGraph.status(high, ok, 80)).isEqualTo(Status.HIGH_UTIL);
    assertThat(TopologyGraph.status(ok, unmanaged, 80)).isEqualTo(Status.OK);
    assertThat(TopologyGraph.status(high, ok, 90)).isEqualTo(Status.OK);
    assertThat(TopologyGraph.status(unmonitoredDown, unmanaged, 80)).isEqualTo(Status.UNKNOWN);
    assertThat(List.of(Status.values()))
        .extracting(Status::key)
        .containsExactly("down", "high_util", "ok", "unknown");
  }

  @Test
  @DisplayName(
      "T-SV-401d unmanaged neighbours: drawn only with include_unmanaged, one node per chassis id"
          + " (u: and 16 hex digits), named by the advertised system name")
  void unmanaged() {
    List<Neighbor> rows =
        List.of(
            seen(a, 1, null, "aa:bb:cc:00:00:01", "port 3"),
            seen(b, 2, null, "aa:bb:cc:00:00:01", "port 4"));
    Result without = TopologyGraph.build(input(List.of(a, b), upInterfaces(), rows, false));
    assertThat(without.unmanaged()).isEmpty();
    assertThat(without.links()).isEmpty();
    Result with = TopologyGraph.build(input(List.of(a, b), upInterfaces(), rows, true));
    assertThat(with.unmanaged()).hasSize(1);
    TopologyGraph.Unmanaged u = with.unmanaged().get(0);
    assertThat(u.id())
        .isEqualTo(TopologyGraph.unmanagedId("aa:bb:cc:00:00:01"))
        .matches("u:[0-9a-f]{16}");
    assertThat(u.name()).isEqualTo("phone-aa:bb:cc:00:00:01");
    assertThat(u.address()).isEqualTo("10.0.0.9");
    assertThat(with.links()).hasSize(2);
    assertThat(with.links()).allSatisfy(l -> assertThat(l.bothSides()).isFalse());
    assertThat(with.links().get(0).status())
        .as("the monitored device end is up")
        .isEqualTo(Status.OK);
  }

  @Test
  @DisplayName(
      "T-SV-401e hidden devices: a neighbour that is a device the user may not see is neither a"
          + " node nor an unmanaged node nor a link; hidden_devices counts the hidden devices of"
          + " the scope and the hidden devices linked to it once each")
  void hidden() {
    Device secret = device(9, "secret-core");
    Device other = device(8, "other-hidden");
    List<Neighbor> rows =
        List.of(
            seen(a, 1, secret, "chassis-s", "Gi0/1"),
            seen(b, 1, secret, "chassis-s", "Gi0/2"),
            seen(a, 2, b, "chassis-b", "Gi0/2"));
    Input in =
        new Input(
            List.of(a, b),
            Set.of(secret.id(), other.id()),
            Set.of(other.id()),
            upInterfaces(),
            rows,
            List.<UUID[]>of(),
            true,
            false,
            80);
    Result r = TopologyGraph.build(in);
    assertThat(r.devices()).extracting(Device::name).containsExactly("access-b", "core-a");
    assertThat(r.unmanaged()).isEmpty();
    assertThat(r.links()).hasSize(1);
    assertThat(r.links().get(0).a()).isEqualTo("1001");
    assertThat(r.hiddenDevices()).isEqualTo(2);
    assertThat(r.toString()).doesNotContain("secret-core").doesNotContain("chassis-s");
  }

  @Test
  @DisplayName(
      "T-SV-401f an unresolved remote port (a MAC as port id) merges into the other device's"
          + " observation of the same interface pair: one member, both sides")
  void unresolvedPortMerges() {
    List<Neighbor> rows =
        List.of(
            seen(a, 1, b, "chassis-b", "00:1b:21:00:00:01"), seen(b, 1, a, "chassis-a", "Gi0/1"));
    Result r = TopologyGraph.build(input(List.of(a, b), upInterfaces(), rows, false));
    assertThat(r.links()).hasSize(1);
    assertThat(r.links().get(0).members()).hasSize(1);
    assertThat(r.links().get(0).bothSides()).isTrue();
    assertThat(r.links().get(0).members().get(0).a().iface()).isEqualTo("Gi0/1");
    assertThat(r.links().get(0).members().get(0).b().iface()).isEqualTo("Gi0/1");
  }

  @Test
  @DisplayName(
      "T-SV-401g freshness: a member is stale only when every observer's neighbour table is stale;"
          + " the link keeps the latest last_seen")
  void stale() {
    Device staleA = new Device(a.entityId(), a.id(), a.name(), true);
    Device freshB = new Device(b.entityId(), b.id(), b.name(), false);
    List<Neighbor> one = List.of(seen(staleA, 1, freshB, "chassis-b", "Gi0/1"));
    Result r = TopologyGraph.build(input(List.of(staleA, freshB), upInterfaces(), one, false));
    assertThat(r.links().get(0).stale()).isTrue();
    List<Neighbor> both =
        List.of(
            seen(staleA, 1, freshB, "chassis-b", "Gi0/1"),
            seen(freshB, 1, staleA, "chassis-a", "Gi0/1"));
    Result r2 = TopologyGraph.build(input(List.of(staleA, freshB), upInterfaces(), both, false));
    assertThat(r2.links().get(0).stale()).isFalse();
    assertThat(r2.links().get(0).members().get(0).lastSeen()).isEqualTo(T);
  }

  @Test
  @DisplayName(
      "T-SV-401h dependencies: drawn between two drawn devices without a physical link, not"
          + " when a link joins them, and a hidden parent is counted, never named")
  void dependencies() {
    Device c = device(3, "dist-c");
    Device secret = device(9, "secret-core");
    List<UUID[]> deps =
        List.of(
            new UUID[] {c.id(), a.id()},
            new UUID[] {b.id(), a.id()},
            new UUID[] {c.id(), secret.id()});
    Input in =
        new Input(
            List.of(a, b, c),
            Set.of(secret.id()),
            Set.of(),
            upInterfaces(),
            List.of(seen(a, 1, b, "chassis-b", "Gi0/1")),
            deps,
            false,
            true,
            80);
    Result r = TopologyGraph.build(in);
    assertThat(r.dependencies()).hasSize(1);
    assertThat(r.dependencies().get(0)).containsExactly("1003", "1001");
    assertThat(r.hiddenDevices()).isEqualTo(1);
    Input off =
        new Input(
            in.devices(),
            in.hidden(),
            in.hiddenInScope(),
            in.interfaces(),
            in.neighbors(),
            deps,
            false,
            false,
            80);
    assertThat(TopologyGraph.build(off).dependencies()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-401i limits: at most 500 devices cut by name and 100 unmanaged nodes, with truncated")
  void limits() {
    List<Device> many = new ArrayList<>();
    for (int i = 0; i < 501; i++) {
      many.add(device(10 + i, String.format("dev-%04d", i)));
    }
    Result r = TopologyGraph.build(input(many, Map.of(), List.of(), false));
    assertThat(r.devices()).hasSize(TopologyGraph.MAX_DEVICES);
    assertThat(r.devices().get(499).name()).isEqualTo("dev-0499");
    assertThat(r.truncated()).isTrue();
    List<Neighbor> phones = new ArrayList<>();
    for (int i = 0; i < 101; i++) {
      phones.add(seen(a, 1, null, "phone-" + i, "port 1"));
    }
    Result u = TopologyGraph.build(input(List.of(a), upInterfaces(), phones, true));
    assertThat(u.unmanaged()).hasSize(TopologyGraph.MAX_UNMANAGED);
    assertThat(u.truncated()).isTrue();
    Result small = TopologyGraph.build(input(List.of(a, b), upInterfaces(), List.of(), true));
    assertThat(small.truncated()).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-401j a neighbour row of a device outside the scope or of the device itself draws"
          + " nothing")
  void outsideScope() {
    Device c = device(3, "dist-c");
    List<Neighbor> rows =
        List.of(seen(c, 1, a, "chassis-a", "Gi0/1"), seen(a, 1, a, "chassis-a", "Gi0/2"));
    Result r = TopologyGraph.build(input(List.of(a, b), upInterfaces(), rows, true));
    assertThat(r.links()).isEmpty();
    assertThat(r.unmanaged()).isEmpty();
  }
}
