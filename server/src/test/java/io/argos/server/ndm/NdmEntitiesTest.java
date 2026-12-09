/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.entity.EntityTagRules;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.InterfaceRecord;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Entities of network device monitoring (docs/24 section 9.1; T-SV-324a~e). */
@Tag("req:C-307")
class NdmEntitiesTest {

  private static NdmDevice device() {
    var a = AddressRules.parse("192.0.2.1");
    String identity = AddressRules.identity("dc1", a, 161);
    return new NdmDevice(
        UUID.randomUUID(),
        NdmEntities.deviceId(identity),
        identity,
        "dc1",
        a,
        161,
        "core-1",
        null,
        null,
        null,
        Map.of(),
        NdmDevice.PingSettings.DEFAULT,
        NdmDevice.InterfaceRules.DEFAULT,
        Map.of("site", "seoul"),
        true,
        "manual",
        false,
        null,
        new NdmDevice.Inventory(
            "1.3.6.1.4.1.9.1.1", "core-1", null, null, null, "cisco", "C9300", null, null),
        null,
        -1,
        null,
        0,
        0,
        "up",
        null,
        null,
        null,
        0,
        null,
        Instant.EPOCH,
        Instant.EPOCH);
  }

  @Test
  @DisplayName(
      "T-SV-324a/d/e a NETWORK_DEVICE with identity <namespace>/<address>, vendor and type as"
          + " producer-set reserved tags, operator tags kept")
  void deviceEntity() {
    EntityRegistry r = mock(EntityRegistry.class);
    when(r.upsert(any())).thenReturn(1L);
    NdmDevice d = device();
    new NdmEntities(r).device(d, "switch");
    ArgumentCaptor<EntityUpsert> u = ArgumentCaptor.forClass(EntityUpsert.class);
    verify(r).upsert(u.capture());
    assertThat(u.getValue().kind()).isEqualTo(EntityKind.NETWORK_DEVICE);
    assertThat(u.getValue().identityKey()).isEqualTo("dc1/192.0.2.1");
    assertThat(u.getValue().id())
        .isEqualTo(EntityIds.of(EntityKind.NETWORK_DEVICE, "dc1/192.0.2.1"));
    assertThat(u.getValue().tags())
        .containsEntry("device_vendor", "cisco")
        .containsEntry("device_type", "switch")
        .containsEntry("device_model", "C9300")
        .containsEntry("site", "seoul");
    // The catalog keeps device_vendor and device_type from this producer, and only for devices.
    assertThat(EntityTagRules.clean(EntityKind.NETWORK_DEVICE, u.getValue().tags()).tags())
        .containsKeys("device_vendor", "device_type");
    assertThat(EntityTagRules.clean(EntityKind.HOST, u.getValue().tags()).tags())
        .doesNotContainKeys("device_vendor", "device_type");
  }

  @Test
  @DisplayName(
      "T-SV-324b/c a monitored interface is a NETWORK_INTERFACE <device>#<basis> with interface_of,"
          + " if_type and interface_critical; LLDP links connected_to both ways")
  void interfaceEntity() {
    EntityRegistry r = mock(EntityRegistry.class);
    when(r.upsert(any())).thenReturn(7L);
    NdmDevice d = device();
    InterfaceRecord rec =
        new InterfaceRecord(
            d.id(),
            "name:Gi1/0/1",
            1,
            7L,
            "Gi1/0/1",
            "GigabitEthernet1/0/1",
            null,
            6,
            null,
            -1,
            1000,
            null,
            null,
            64,
            true,
            null,
            null,
            1,
            1,
            "up",
            true,
            null,
            null,
            null,
            -1,
            true,
            null,
            null,
            Instant.EPOCH,
            Instant.EPOCH);
    NdmEntities e = new NdmEntities(r);
    e.interfaceEntity(d, rec);
    ArgumentCaptor<EntityUpsert> u = ArgumentCaptor.forClass(EntityUpsert.class);
    verify(r).upsert(u.capture());
    assertThat(u.getValue().kind()).isEqualTo(EntityKind.NETWORK_INTERFACE);
    assertThat(u.getValue().identityKey()).isEqualTo("dc1/192.0.2.1#name:Gi1/0/1");
    assertThat(u.getValue().name()).isEqualTo("Gi1/0/1");
    assertThat(u.getValue().tags())
        .containsEntry("if_type", "6")
        .containsEntry("interface_critical", "true");
    verify(r).relate(7L, RelationKind.INTERFACE_OF, d.entityId(), NdmEntities.SOURCE);
    e.connected(7L, 9L);
    verify(r).relate(7L, RelationKind.CONNECTED_TO, 9L, NdmEntities.SOURCE);
    verify(r).relate(9L, RelationKind.CONNECTED_TO, 7L, NdmEntities.SOURCE);
    e.dependsOn(3L, 4L);
    verify(r).relate(3L, RelationKind.DEPENDS_ON, 4L, "admin");
  }
}
