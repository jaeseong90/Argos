/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.routing.InhibitionRule;
import io.argos.server.alert.routing.RoutingCodec;
import io.argos.server.alert.routing.RoutingConfig;
import io.argos.server.alert.routing.RoutingConfig.ActiveAlertLabels;
import io.argos.server.alert.routing.RoutingConfig.Inhibition;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository.Dependency;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The default network inhibition rules as PG V036 stores them (parsed by the routing codec like the
 * engine does) and the topology inhibition over administrator dependencies (docs/24 section 10,
 * ADR-0011 C-307, PD-4).
 */
@Tag("req:C-307")
class NdmInhibitionTest {

  private static final Pattern ROW =
      Pattern.compile(
          "\\('(6e646d00-[0-9a-f-]{27})',\\s*'[^']*',\\s*TRUE,\\s*'(\\{.*?\\})'::jsonb\\)",
          Pattern.DOTALL);

  private static final RoutingConfig DEFAULTS = new RoutingConfig(List.of(), defaultRules());

  private static List<InhibitionRule> defaultRules() {
    String sql;
    try (InputStream in =
        NdmInhibitionTest.class.getResourceAsStream("/db/pg/V036__ndm_discovery.sql")) {
      assertThat(in).as("V036 on the classpath").isNotNull();
      sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    List<InhibitionRule> out = new ArrayList<>();
    Matcher m = ROW.matcher(sql);
    while (m.find()) {
      out.add(RoutingCodec.parseStoredInhibition(m.group(2)).toRule(UUID.fromString(m.group(1))));
    }
    return out;
  }

  private static final Map<String, Integer> SEQ = new HashMap<>();

  private static ActiveAlertLabels active(String ndm, String device, String... more) {
    Map<String, String> l = new HashMap<>();
    l.put("ndm", ndm);
    l.put("device", device);
    l.put("severity", "critical");
    for (int i = 0; i + 1 < more.length; i += 2) {
      l.put(more[i], more[i + 1]);
    }
    int n = SEQ.merge(ndm + device, 1, Integer::sum);
    return new ActiveAlertLabels(
        ndm + "|" + device + "|" + n, UUID.randomUUID(), UUID.randomUUID(), l);
  }

  private static Map<String, String> labels(String ndm, String device, String... more) {
    return active(ndm, device, more).labels();
  }

  private static Optional<Inhibition> inhibition(
      Map<String, String> target,
      List<ActiveAlertLabels> active,
      RoutingConfig.DeviceRelation relation) {
    return DEFAULTS.inhibition(target, "self", active, relation);
  }

  @Test
  @DisplayName("T-SV-337d V036 inserts the four default rules and the routing codec accepts them")
  void defaultsParse() {
    assertThat(DEFAULTS.inhibitions())
        .extracting(InhibitionRule::id)
        .containsExactly(
            UUID.fromString("6e646d00-0000-4000-8000-000000000001"),
            UUID.fromString("6e646d00-0000-4000-8000-000000000002"),
            UUID.fromString("6e646d00-0000-4000-8000-000000000003"),
            InhibitionRule.DEPENDS_ON_ID);
    assertThat(DEFAULTS.inhibitions()).allMatch(InhibitionRule::enabled);
  }

  @Test
  @DisplayName(
      "T-SV-337e every ndm label value the default rules name is the label of a network alert"
          + " template")
  void labelsExist() {
    java.util.Set<String> templateLabels = new java.util.HashSet<>();
    for (var t : io.argos.server.alert.templates.NetworkTemplates.all()) {
      templateLabels.add(t.key().substring("ndm_".length()));
    }
    java.util.Set<String> named = new java.util.HashSet<>();
    for (InhibitionRule r : DEFAULTS.inhibitions()) {
      for (var m : r.source()) {
        if (m.label().equals("ndm")) {
          named.addAll(m.values());
        }
      }
      for (var m : r.target()) {
        if (m.label().equals("ndm")) {
          named.addAll(m.values());
        }
      }
    }
    assertThat(named).isNotEmpty();
    assertThat(templateLabels).containsAll(named);
  }

  @Test
  @DisplayName(
      "T-SV-337a a device down inhibits the other network alerts of the same device, not its own"
          + " down alert or another device")
  void deviceDown() {
    List<ActiveAlertLabels> active = List.of(active("device_down", "sw-1"));
    Optional<Inhibition> cpu = inhibition(labels("cpu", "sw-1", "cpu", "0"), active, null);
    assertThat(cpu).isPresent();
    assertThat(cpu.get().rule().id())
        .isEqualTo(UUID.fromString("6e646d00-0000-4000-8000-000000000001"));
    assertThat(cpu.get().source()).isEqualTo(active.get(0));
    assertThat(inhibition(labels("link_down", "sw-1", "interface", "Gi0/1"), active, null))
        .isPresent();
    assertThat(inhibition(labels("cpu", "sw-2", "cpu", "0"), active, null)).isEmpty();
    assertThat(inhibition(labels("device_down", "sw-2"), active, null)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-337b a link down inhibits utilization, errors, discards and speed alerts of the same"
          + " interface only")
  void linkDown() {
    List<ActiveAlertLabels> active = List.of(active("link_down", "sw-1", "interface", "Gi0/1"));
    for (String ndm : List.of("bandwidth", "errors", "discards", "speed_degraded")) {
      Optional<Inhibition> same =
          inhibition(labels(ndm, "sw-1", "interface", "Gi0/1", "direction", "in"), active, null);
      assertThat(same).as(ndm).isPresent();
      assertThat(same.get().rule().id())
          .isEqualTo(UUID.fromString("6e646d00-0000-4000-8000-000000000002"));
      assertThat(inhibition(labels(ndm, "sw-1", "interface", "Gi0/2"), active, null))
          .as(ndm + " other interface")
          .isEmpty();
    }
    assertThat(inhibition(labels("flaps", "sw-1", "interface", "Gi0/1"), active, null)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-337c SNMP not answering inhibits health and interface alerts of the same device, not"
          + " the device down alert")
  void snmpUnresponsive() {
    List<ActiveAlertLabels> active = List.of(active("snmp_unresponsive", "sw-1"));
    for (String ndm :
        List.of(
            "cpu",
            "memory",
            "hardware",
            "link_down",
            "flaps",
            "bandwidth",
            "errors",
            "discards",
            "speed_degraded",
            "bgp_peer_down",
            "ha",
            "ups")) {
      Optional<Inhibition> i = inhibition(labels(ndm, "sw-1"), active, null);
      assertThat(i).as(ndm).isPresent();
      assertThat(i.get().rule().id())
          .isEqualTo(UUID.fromString("6e646d00-0000-4000-8000-000000000003"));
    }
    assertThat(inhibition(labels("device_down", "sw-1"), active, null)).isEmpty();
    assertThat(inhibition(labels("cpu", "sw-9"), active, null)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-338a an upstream device down inhibits the down and SNMP alerts of the devices that"
          + " depend on it, not unrelated or upstream ones, and nothing without the relation")
  void topology() {
    Map<UUID, String> names = new HashMap<>();
    UUID core = UUID.randomUUID();
    UUID dist = UUID.randomUUID();
    UUID access = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    names.put(core, "core-1");
    names.put(dist, "dist-1");
    names.put(access, "access-1");
    names.put(other, "other-1");
    Map<String, java.util.Set<String>> up =
        NdmTopology.compute(
            names,
            List.of(new Dependency(dist, core, "admin"), new Dependency(access, dist, "admin")));
    RoutingConfig.DeviceRelation relation = relation(up);

    List<ActiveAlertLabels> active = List.of(active("device_down", "core-1"));
    Optional<Inhibition> distDown = inhibition(labels("device_down", "dist-1"), active, relation);
    assertThat(distDown).isPresent();
    assertThat(distDown.get().rule().id()).isEqualTo(InhibitionRule.DEPENDS_ON_ID);
    assertThat(distDown.get().source().eventId()).isEqualTo(active.get(0).eventId());
    assertThat(inhibition(labels("snmp_unresponsive", "access-1"), active, relation))
        .as("two levels down")
        .isPresent();
    assertThat(inhibition(labels("device_down", "other-1"), active, relation)).isEmpty();
    assertThat(inhibition(labels("device_down", "dist-1"), active, null))
        .as("no relation: the rule inhibits nothing")
        .isEmpty();
    // The other direction: a dependent device down never inhibits its upstream.
    assertThat(
            inhibition(
                labels("device_down", "core-1"),
                List.of(active("device_down", "dist-1")),
                relation))
        .isEmpty();
  }

  @Test
  @DisplayName("T-SV-338b the topology inhibition follows at most 8 levels and stops at cycles")
  void depth() {
    Map<UUID, String> names = new HashMap<>();
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      UUID id = UUID.randomUUID();
      ids.add(id);
      names.put(id, "d" + i);
    }
    List<Dependency> deps = new ArrayList<>();
    for (int i = 1; i < ids.size(); i++) {
      deps.add(new Dependency(ids.get(i), ids.get(i - 1), "admin"));
    }
    RoutingConfig.DeviceRelation relation = relation(NdmTopology.compute(names, deps));
    List<ActiveAlertLabels> d0 = List.of(active("device_down", "d0"));
    assertThat(inhibition(labels("device_down", "d8"), d0, relation)).as("8 levels").isPresent();
    assertThat(inhibition(labels("device_down", "d9"), d0, relation)).as("9 levels").isEmpty();
    assertThat(
            inhibition(labels("device_down", "d9"), List.of(active("device_down", "d1")), relation))
        .isPresent();

    // A cycle (refused by the V035 trigger, but never followed forever here).
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    Map<UUID, String> two = Map.of(a, "a", b, "b");
    Map<String, java.util.Set<String>> cyc =
        NdmTopology.compute(
            two, List.of(new Dependency(a, b, "admin"), new Dependency(b, a, "admin")));
    assertThat(cyc.get("a")).containsExactly("b");
    assertThat(cyc.get("b")).containsExactly("a");
  }

  @Test
  @DisplayName(
      "T-SV-338c once the upstream alert is no longer active, or the dependency is removed, the"
          + " dependent alert is not inhibited (the engine releases its held notification at the"
          + " next evaluation)")
  void release() {
    UUID core = UUID.randomUUID();
    UUID dist = UUID.randomUUID();
    Map<UUID, String> names = Map.of(core, "core-1", dist, "dist-1");
    List<Dependency> deps = new ArrayList<>(List.of(new Dependency(dist, core, "admin")));
    NdmTopology topology = new NdmTopology(List::of, () -> List.copyOf(deps));
    RoutingConfig.DeviceRelation relation = relation(NdmTopology.compute(names, deps));
    Map<String, String> distDown = labels("device_down", "dist-1");
    List<ActiveAlertLabels> coreDown = List.of(active("device_down", "core-1"));
    assertThat(inhibition(distDown, coreDown, relation)).isPresent();
    assertThat(inhibition(distDown, List.of(), relation)).as("upstream recovered").isEmpty();
    deps.clear();
    RoutingConfig.DeviceRelation removed = relation(NdmTopology.compute(names, deps));
    assertThat(inhibition(distDown, coreDown, removed)).as("dependency removed").isEmpty();
    // The bean's own refresh with no devices knows no names.
    topology.refresh();
    assertThat(topology.dependsOn("dist-1", "core-1")).isFalse();
  }

  private static RoutingConfig.DeviceRelation relation(Map<String, java.util.Set<String>> up) {
    return (device, upstream) -> up.getOrDefault(device, java.util.Set.of()).contains(upstream);
  }
}
