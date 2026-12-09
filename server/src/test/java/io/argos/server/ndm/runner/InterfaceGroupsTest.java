/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.integrations.spi.snmp.NdmTags;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.items.Mib;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Critical interfaces and metric groups (docs/24 sections 5.6, 6.2 and 6.5; T-SV-313b and c) with
 * the production polling items over a fake device. Operator overrides are written to the stored
 * interface rows (PostgreSQL in production) and read by the next inventory, as the admin API does.
 */
@Tag("req:C-307")
class InterfaceGroupsTest {

  private static final Set<String> CORE =
      Set.of(
          "snmp_if_bits_per_second{direction=in}",
          "snmp_if_bits_per_second{direction=out}",
          "snmp_if_utilization_percent{direction=in}",
          "snmp_if_utilization_percent{direction=out}",
          "snmp_if_errors{direction=in}",
          "snmp_if_errors{direction=out}",
          "snmp_if_discards{direction=in}",
          "snmp_if_discards{direction=out}",
          "snmp_if_status{}",
          "snmp_if_link_down{}",
          "snmp_if_speed_bits_per_second{}");

  private static final Set<String> EXTENDED =
      Set.of(
          "snmp_if_packets_per_second{direction=in}",
          "snmp_if_packets_per_second{direction=out}",
          "snmp_if_error_percent{direction=in}",
          "snmp_if_error_percent{direction=out}",
          "snmp_if_discard_percent{direction=in}",
          "snmp_if_discard_percent{direction=out}",
          "snmp_if_flaps{}",
          "snmp_if_speed_degraded{}");

  private final Set<RunnerRig> started = new HashSet<>();
  private int step;

  @Test
  @DisplayName(
      "T-SV-313c metric groups: an interface writes the core group's 11 series and, with extended"
          + " (the device default), the extended group's 8 more; with extended off the 8 are not"
          + " written; an interface's own groups override the device's in both directions")
  void groups() {
    assertThat(CORE).hasSize(11);
    assertThat(EXTENDED).hasSize(8);
    Set<String> all = new TreeSet<>(CORE);
    all.addAll(EXTENDED);

    RunnerRig on = rig(4, true, null);
    drive(on, 4);
    Map<Long, Set<String>> series = series(on);
    assertThat(series).hasSize(4);
    series.values().forEach(s -> assertThat(s).containsExactlyInAnyOrderElementsOf(all));

    RunnerRig off = rig(4, false, null);
    drive(off, 4);
    series = series(off);
    assertThat(series).hasSize(4);
    series.values().forEach(s -> assertThat(s).containsExactlyInAnyOrderElementsOf(CORE));

    // The operator turns extended on for ifIndex 2 of the device without it, and off for ifIndex 3
    // of the device with it.
    UUID offId = off.devices.get(0).id();
    override(off, offId, 2, null, "core,extended");
    UUID onId = on.devices.get(0).id();
    override(on, onId, 3, null, "core");
    for (RunnerRig r : List.of(on, off)) {
      r.runner.requestInventory(r.devices.get(0).id(), SnmpPollTrigger.Cause.POLL_CHANGE);
      r.run(5);
      r.points.clear();
    }
    drive(off, 2);
    drive(on, 2);
    Map<Long, Set<String>> offSeries = series(off);
    Map<Long, Set<String>> onSeries = series(on);
    for (DeviceState.Interface i : off.runner.memory(offId).interfaces()) {
      assertThat(offSeries.get(i.record.entityId()))
          .as("device extended off, ifIndex %d", i.record.ifIndex())
          .containsExactlyInAnyOrderElementsOf(i.record.ifIndex() == 2 ? all : CORE);
    }
    for (DeviceState.Interface i : on.runner.memory(onId).interfaces()) {
      assertThat(onSeries.get(i.record.entityId()))
          .as("device extended on, ifIndex %d", i.record.ifIndex())
          .containsExactlyInAnyOrderElementsOf(i.record.ifIndex() == 3 ? CORE : all);
    }
  }

  @Test
  @DisplayName(
      "T-SV-313b the operator's critical mark overrides the automatic one in both directions: an"
          + " access port marked critical is monitored ahead of the 1,024 cap and tagged"
          + " interface_critical=true, a LAG marked not critical is tagged false; the marks survive"
          + " the next inventories")
  void criticalOverride() {
    List<EntityUpsert> upserts = new CopyOnWriteArrayList<>();
    RunnerRig rig = rig(1_030, true, upserts);
    rig.load(RunnerRig.ports(1_030, 0));
    rig.transport.data.put(Mib.IF_TYPE.append(3).toString(), SnmpValue.integer(161)); // a LAG
    UUID id = rig.devices.get(0).id();
    rig.runner.startManual(Runnable::run);
    rig.runner.tick();
    rig.run(10);

    Map<Long, InterfaceRecord> first = byIndex(rig.stored.get(id));
    assertThat(first.get(3L).criticalAuto()).isTrue();
    assertThat(first.get(3L).critical()).isTrue();
    assertThat(first.get(1_030L).critical()).isFalse();
    assertThat(first.get(1_030L).monitored()).as("past the cap").isFalse();
    assertThat(first.values().stream().filter(InterfaceRecord::monitored).count()).isEqualTo(1024);

    override(rig, id, 1_030, true, null);
    override(rig, id, 3, false, null);
    for (int round = 0; round < 2; round++) {
      upserts.clear();
      rig.runner.requestInventory(id, SnmpPollTrigger.Cause.POLL_CHANGE);
      rig.run(10);

      Map<Long, InterfaceRecord> stored = byIndex(rig.stored.get(id));
      InterfaceRecord marked = stored.get(1_030L);
      assertThat(marked.criticalOverride()).as("round %d", round).isTrue();
      assertThat(marked.criticalAuto()).isFalse();
      assertThat(marked.critical()).isTrue();
      assertThat(marked.monitored()).as("critical first under the cap").isTrue();
      InterfaceRecord lag = stored.get(3L);
      assertThat(lag.criticalOverride()).isFalse();
      assertThat(lag.criticalAuto()).isTrue();
      assertThat(lag.critical()).isFalse();
      assertThat(stored.values().stream().filter(InterfaceRecord::monitored).count())
          .isEqualTo(1024);

      DeviceState.Interface inMemory = rig.runner.memory(id).byIndex(1_030L);
      assertThat(inMemory).isNotNull();
      assertThat(inMemory.record.critical()).isTrue();
      assertThat(rig.runner.memory(id).byIndex(3L).record.critical()).isFalse();

      NdmDevice d = rig.devices.get(0);
      assertThat(tag(upserts, d, marked)).isEqualTo("true");
      assertThat(tag(upserts, d, lag)).isEqualTo("false");
    }
  }

  // --- helpers ---

  /**
   * A rig of one device with {@code ports} interfaces and the given device-wide extended group; the
   * entity publisher records its upserts when {@code upserts} is given.
   */
  private static RunnerRig rig(int ports, boolean extended, @Nullable List<EntityUpsert> upserts) {
    NdmEntities entities;
    if (upserts == null) {
      entities = new NdmEntities(null);
    } else {
      EntityRegistry registry = mock(EntityRegistry.class);
      doAnswer(
              inv -> {
                EntityUpsert u = inv.getArgument(0);
                upserts.add(u);
                return u.id();
              })
          .when(registry)
          .upsert(any());
      entities = new NdmEntities(registry);
    }
    RunnerRig rig =
        new RunnerRig(
            1,
            1,
            true,
            (repo, inventory) -> RunnerRig.pollingItems(repo, inventory, entities),
            d -> withExtended(d, extended));
    rig.load(RunnerRig.ports(ports, 0));
    return rig;
  }

  /** Polls {@code minutes} minutes, the counters of the fake device growing each minute. */
  private void drive(RunnerRig rig, int minutes) {
    if (started.add(rig)) {
      rig.runner.startManual(Runnable::run);
      rig.runner.tick();
    }
    for (int m = 0; m < minutes; m++) {
      int ports = rig.runner.memory(rig.devices.get(0).id()).interfaces().size();
      rig.load(minute(ports, ++step));
      rig.run(60);
    }
  }

  /**
   * The fake device at minute {@code k}: every counter {@code k} higher than at minute 0. The rate
   * interval is the monotonic receive time of the polls (docs/24 section 6.3 rule 8), not the fake
   * clock, so the counters grow by so little that utilisation stays far below 100 % however little
   * real time passes between two polls (rule 7 would drop it otherwise).
   */
  private static SortedMap<Oid, SnmpValue> minute(int ports, int k) {
    SortedMap<Oid, SnmpValue> out = new TreeMap<>(RunnerRig.ports(ports, 0));
    out.replaceAll(
        (oid, v) -> {
          if (v.type() == SnmpValue.Type.COUNTER32) {
            return SnmpValue.counter32((v.longValue() + k) % (1L << 32));
          }
          if (v.type() == SnmpValue.Type.COUNTER64) {
            return SnmpValue.counter64(v.longValue() + k);
          }
          return v;
        });
    return out;
  }

  /** The interface series written (name and labels) per interface entity. */
  private static Map<Long, Set<String>> series(RunnerRig rig) {
    Set<Long> interfaces = new HashSet<>();
    for (DeviceState.Interface i : rig.runner.memory(rig.devices.get(0).id()).interfaces()) {
      if (i.record.entityId() != null) {
        interfaces.add(i.record.entityId());
      }
    }
    Map<Long, Set<String>> out = new TreeMap<>();
    for (MetricPoint p : List.copyOf(rig.points)) {
      if (interfaces.contains(p.entityId())) {
        out.computeIfAbsent(p.entityId(), k -> new TreeSet<>()).add(p.name() + p.labels());
      }
    }
    return out;
  }

  private static Map<Long, InterfaceRecord> byIndex(List<InterfaceRecord> rows) {
    Map<Long, InterfaceRecord> out = new TreeMap<>();
    rows.forEach(r -> out.put(r.ifIndex(), r));
    return out;
  }

  /** The {@code interface_critical} tag of the interface's last entity upsert. */
  private static String tag(List<EntityUpsert> upserts, NdmDevice d, InterfaceRecord r) {
    String identity = AddressRules.interfaceIdentity(d.identityKey(), r.basis());
    List<EntityUpsert> mine = new ArrayList<>();
    for (EntityUpsert u : upserts) {
      if (u.kind() == EntityKind.NETWORK_INTERFACE && u.identityKey().equals(identity)) {
        mine.add(u);
      }
    }
    assertThat(mine).as("entity of %s", r.basis()).isNotEmpty();
    return mine.get(mine.size() - 1).tags().get(NdmTags.INTERFACE_CRITICAL);
  }

  /** Writes the operator's marks of one interface into the stored rows, as the admin API does. */
  private static void override(
      RunnerRig rig,
      UUID device,
      long ifIndex,
      @Nullable Boolean critical,
      @Nullable String groups) {
    List<InterfaceRecord> rows = new ArrayList<>();
    for (InterfaceRecord r : rig.stored.get(device)) {
      rows.add(
          r.ifIndex() != ifIndex
              ? r
              : new InterfaceRecord(
                  r.deviceId(),
                  r.basis(),
                  r.ifIndex(),
                  r.entityId(),
                  r.ifName(),
                  r.ifDescr(),
                  r.ifAlias(),
                  r.ifType(),
                  r.mac(),
                  r.speed(),
                  r.highSpeed(),
                  r.customSpeedIn(),
                  r.customSpeedOut(),
                  r.counterBits(),
                  r.monitored(),
                  r.monitorOverride(),
                  r.filterReason(),
                  r.adminStatus(),
                  r.operStatus(),
                  r.status(),
                  r.everUp(),
                  r.maxSpeed30d(),
                  r.maxSpeedAt(),
                  r.expectedSpeed(),
                  r.lastChange(),
                  r.criticalAuto(),
                  critical != null ? critical : r.criticalOverride(),
                  groups != null ? groups : r.metricGroups(),
                  r.firstSeen(),
                  r.lastSeen()));
    }
    rig.stored.put(device, List.copyOf(rows));
  }

  private static NdmDevice withExtended(NdmDevice d, boolean extended) {
    NdmDevice.InterfaceRules r = d.interfaceRules();
    return new NdmDevice(
        d.id(),
        d.entityId(),
        d.identityKey(),
        d.namespace(),
        d.address(),
        d.port(),
        d.displayName(),
        d.credentialId(),
        d.credentialLearnt(),
        d.profilePin(),
        d.items(),
        d.ping(),
        new NdmDevice.InterfaceRules(
            r.includeTypes(),
            r.excludeTypes(),
            r.includeName(),
            r.excludeName(),
            r.includeAlias(),
            r.excludeAlias(),
            extended),
        d.tags(),
        d.enabled(),
        d.source(),
        d.pinned(),
        d.discoveryRangeId(),
        d.inventory(),
        d.engineId(),
        d.engineBoots(),
        d.profileName(),
        d.profileVersion(),
        d.counterBits(),
        d.state(),
        d.stateSince(),
        d.lastPollAt(),
        d.lastInventoryAt(),
        d.missingCount(),
        d.inactiveSince(),
        d.createdAt(),
        d.updatedAt());
  }
}
