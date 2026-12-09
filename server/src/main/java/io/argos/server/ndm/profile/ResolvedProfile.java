/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.NdmTags.DeviceType;
import io.argos.server.integrations.spi.snmp.Oid;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * A profile with its inheritance applied (docs/24 section 4.1 {@code extends}): what the engine
 * evaluates for a device.
 *
 * @param definition the profile's own file
 * @param chain the profile and its ancestors, nearest first
 * @param vendor the vendor key (the nearest that sets one), or null
 * @param type the device type (the nearest that sets one), or null
 * @param metadata the merged metadata
 * @param metrics the merged metrics (a child's definition replaces the parent's of the same name
 *     and label keys)
 */
public record ResolvedProfile(
    ProfileDefinition definition,
    List<String> chain,
    @Nullable String vendor,
    @Nullable DeviceType type,
    Map<String, MetadataDef> metadata,
    List<MetricDef> metrics) {

  /** Copies the collections. */
  public ResolvedProfile {
    chain = List.copyOf(chain);
    metadata = java.util.Collections.unmodifiableMap(new TreeMap<>(metadata));
    metrics = List.copyOf(metrics);
  }

  /** The profile name. */
  public String name() {
    return definition.name();
  }

  /** The profile version. */
  public int version() {
    return definition.version();
  }

  /** The scalar OIDs the metrics and metadata read (one GET batch set), in a stable order. */
  public List<Oid> scalarOids() {
    Set<Oid> out = new LinkedHashSet<>();
    for (MetricDef m : metrics) {
      if (m.scalar() != null) {
        out.add(m.scalar());
      }
    }
    return new ArrayList<>(out);
  }

  /** The metadata OIDs. */
  public List<Oid> metadataOids() {
    Set<Oid> out = new LinkedHashSet<>();
    for (MetadataDef m : metadata.values()) {
      if (m.oid() != null) {
        out.add(m.oid());
      }
    }
    return new ArrayList<>(out);
  }
}
