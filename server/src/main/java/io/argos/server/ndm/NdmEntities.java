/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.spi.snmp.NdmTags;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.InterfaceRecord;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The entities of network device monitoring (docs/24 section 9.1, ADR-0011 C-307 (7)): a
 * NETWORK_DEVICE per device and a NETWORK_INTERFACE per monitored interface, with {@code
 * interface_of}, {@code connected_to} and {@code depends_on}. Producer source {@code integration}.
 * The catalog computes {@code device}, {@code device_namespace} and {@code interface}; this class
 * gives {@code device_vendor} and {@code device_type} (producer-settable reserved keys of network
 * devices) and the other tags.
 */
public final class NdmEntities {

  /** The producer source. */
  public static final String SOURCE = "integration";

  private final @Nullable EntityRegistry registry;

  /** A publisher; a null registry makes it a no-op (tests without the catalog). */
  public NdmEntities(@Nullable EntityRegistry registry) {
    this.registry = registry;
  }

  /** The entity id of a device identity. */
  public static long deviceId(String identityKey) {
    return EntityIds.of(EntityKind.NETWORK_DEVICE, identityKey);
  }

  /** The entity id of an interface. */
  public static long interfaceId(String deviceIdentity, String basis) {
    return EntityIds.of(
        EntityKind.NETWORK_INTERFACE, AddressRules.interfaceIdentity(deviceIdentity, basis));
  }

  /** Registers or refreshes a device entity. */
  public long device(NdmDevice d, @Nullable String type) {
    Map<String, String> tags = new LinkedHashMap<>();
    d.tags().forEach(tags::put);
    if (d.inventory().vendor() != null) {
      tags.put(NdmTags.DEVICE_VENDOR, d.inventory().vendor());
    }
    if (type != null) {
      tags.put(NdmTags.DEVICE_TYPE, type);
    }
    if (d.inventory().model() != null) {
      tags.put(NdmTags.DEVICE_MODEL, d.inventory().model());
    }
    EntityUpsert u =
        new EntityUpsert(
            EntityKind.NETWORK_DEVICE, d.identityKey(), d.displayName(), null, tags, SOURCE);
    if (registry == null) {
      return u.id();
    }
    return registry.upsert(u);
  }

  /** Registers or refreshes a monitored interface and its {@code interface_of} relation. */
  public long interfaceEntity(NdmDevice d, InterfaceRecord r) {
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put(NdmTags.IF_TYPE, Integer.toString(r.ifType()));
    tags.put(NdmTags.INTERFACE_CRITICAL, Boolean.toString(r.critical()));
    EntityUpsert u =
        new EntityUpsert(
            EntityKind.NETWORK_INTERFACE,
            AddressRules.interfaceIdentity(d.identityKey(), r.basis()),
            cut(r.displayName()),
            null,
            tags,
            SOURCE);
    if (registry == null) {
      return u.id();
    }
    long id = registry.upsert(u);
    registry.relate(id, RelationKind.INTERFACE_OF, d.entityId(), SOURCE);
    return id;
  }

  /** Records an LLDP/CDP link between two interface entities (both directions). */
  public void connected(long interfaceA, long interfaceB) {
    if (registry == null || interfaceA == interfaceB) {
      return;
    }
    registry.relate(interfaceA, RelationKind.CONNECTED_TO, interfaceB, SOURCE);
    registry.relate(interfaceB, RelationKind.CONNECTED_TO, interfaceA, SOURCE);
  }

  /** Records an administrator dependency (child device depends on parent device). */
  public void dependsOn(long childDevice, long parentDevice) {
    if (registry == null || childDevice == parentDevice) {
      return;
    }
    registry.relate(childDevice, RelationKind.DEPENDS_ON, parentDevice, "admin");
  }

  private static String cut(String s) {
    return s.length() <= 255 ? s : s.substring(0, 255);
  }
}
