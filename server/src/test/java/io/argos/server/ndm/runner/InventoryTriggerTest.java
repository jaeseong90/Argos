/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.ndm.items.InventoryItem;
import io.argos.server.ndm.items.Mib;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Immediate inventory runs (docs/24 section 5.8, T-SV-321) with the production reachability,
 * interface state and inventory items over a fake device: the inventory interval is one hour, so an
 * inventory within a minute is a trigger. One inventory run = one inventory row write.
 */
@Tag("req:C-307")
class InventoryTriggerTest {

  private RunnerRig rig;
  private UUID id;
  private long uptime = 500_000;

  @BeforeEach
  void start() {
    rig =
        new RunnerRig(
            1,
            1,
            true,
            (repo, inventory) -> {
              List<SnmpItem> all = RunnerRig.pollingItems(repo, inventory);
              return List.of(all.get(0), all.get(1), all.get(4)); // reachability, state, inventory
            });
    rig.load(RunnerRig.ports(4, 0));
    put(Mib.IF_TABLE_LAST_CHANGE, SnmpValue.timeTicks(1_000));
    put(Mib.ENT_LAST_CHANGE, SnmpValue.timeTicks(2_000));
    id = rig.devices.get(0).id(); // v2c: no engineBoots until a test sets one
    rig.runner.startManual(Runnable::run);
    run(5);
    run(120);
    assertThat(inventories()).as("the first inventory only").isEqualTo(1);
    assertThat(rig.profiles).containsExactly("cisco-ios");
  }

  private void put(Oid oid, SnmpValue value) {
    rig.transport.data.put(oid.toString(), value);
  }

  /** Runs {@code seconds} in 5-second passes while sysUpTime advances with the clock. */
  private void run(int seconds) {
    for (int t = 0; t < seconds; t += 5) {
      uptime += 500;
      put(Mib.SYS_UPTIME, SnmpValue.timeTicks(uptime));
      rig.run(5);
    }
  }

  private int inventories() {
    return rig.profiles.size();
  }

  private long reboots() {
    return rig.events.stream().filter(e -> e.type() == NdmEvent.Type.REBOOT).count();
  }

  @Test
  @DisplayName(
      "T-SV-321a sysUpTime going back or engineBoots going up is a restart: a REBOOT event and the"
          + " inventory at the next pass instead of its 1-hour interval; a steady device runs none")
  void restart() {
    uptime = 3_000; // the device restarted 30 s ago
    run(20);
    assertThat(reboots()).isEqualTo(1);
    assertThat(inventories()).isEqualTo(2);
    assertThat(rig.health(id, InventoryItem.ID).lastSuccessAt()).isNotNull();

    // v3: engineBoots is learnt first (no restart), then going up is one even though sysUpTime
    // only grew. With an unchanged engineBoots a falling sysUpTime is the 32-bit wrap (rule 4).
    rig.transport.engineBoots = 7;
    run(20);
    assertThat(reboots()).isEqualTo(1);
    assertThat(inventories()).isEqualTo(2);
    rig.transport.engineBoots = 8;
    run(20);
    assertThat(reboots()).isEqualTo(2);
    assertThat(inventories()).isEqualTo(3);

    run(300);
    assertThat(reboots()).isEqualTo(2);
    assertThat(inventories()).as("steady: no trigger").isEqualTo(3);
  }

  @Test
  @DisplayName(
      "T-SV-321b ifNumber or ifTableLastChange changing between interface state polls runs the"
          + " inventory at once (no REBOOT event), and once read the new values trigger nothing")
  void interfacesChanged() {
    put(Mib.IF_NUMBER, SnmpValue.integer(5));
    run(40);
    assertThat(inventories()).isEqualTo(2);

    put(Mib.IF_TABLE_LAST_CHANGE, SnmpValue.timeTicks(9_000));
    run(40);
    assertThat(inventories()).isEqualTo(3);

    run(300);
    assertThat(inventories()).isEqualTo(3);
    assertThat(reboots()).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-321c entLastChangeTime changing (a module or power supply added or removed) runs the"
          + " inventory at once")
  void entityChanged() {
    put(Mib.ENT_LAST_CHANGE, SnmpValue.timeTicks(8_000));
    run(40);
    assertThat(inventories()).isEqualTo(2);
    run(300);
    assertThat(inventories()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-321d sysObjectID changing (another device behind the address, or a new OS) runs the"
          + " inventory at once and the profile is selected again")
  void sysObjectIdChanged() {
    put(Mib.SYS_OBJECT_ID, SnmpValue.oid(Oid.parse("1.3.6.1.4.1.2636.1.1.1.2.21")));
    run(20);
    assertThat(inventories()).isEqualTo(2);
    assertThat(rig.profiles).containsExactly("cisco-ios", "juniper-junos");
    run(300);
    assertThat(inventories()).isEqualTo(2);
  }
}
