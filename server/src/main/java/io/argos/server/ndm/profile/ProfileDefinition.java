/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.NdmTags.DeviceType;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * One profile file as written (docs/24 section 4.1), before inheritance is applied.
 *
 * @param name the profile name
 * @param version the profile version
 * @param description a description, or null
 * @param origin built-in or user
 * @param file the file name relative to its root (shown on errors)
 * @param extendsNames the parents, in order
 * @param sysObjectIds the sysObjectID patterns (empty: abstract)
 * @param sysDescrContains case-insensitive sysDescr substrings (empty: none)
 * @param vendor the vendor key, or null
 * @param type the device type, or null
 * @param metadata metadata key to its definition
 * @param metrics the metric definitions in file order
 */
public record ProfileDefinition(
    String name,
    int version,
    @Nullable String description,
    Origin origin,
    String file,
    List<String> extendsNames,
    List<OidPattern> sysObjectIds,
    List<String> sysDescrContains,
    @Nullable String vendor,
    @Nullable DeviceType type,
    Map<String, MetadataDef> metadata,
    List<MetricDef> metrics) {

  /** Copies the collections. */
  public ProfileDefinition {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(origin, "origin");
    extendsNames = List.copyOf(extendsNames);
    sysObjectIds = List.copyOf(sysObjectIds);
    sysDescrContains = List.copyOf(sysDescrContains);
    metadata = java.util.Collections.unmodifiableMap(new TreeMap<>(metadata));
    metrics = List.copyOf(metrics);
  }

  /** Whether the profile can be selected (it has sysObjectID patterns). */
  public boolean matchable() {
    return !sysObjectIds.isEmpty();
  }

  /** Where a profile comes from. */
  public enum Origin {
    /** Shipped in the server jar ({@code ndm/profiles}). */
    BUILTIN,
    /** The operator's directory ({@code argos.ndm.profile-dir}). */
    USER;

    /** The API name. */
    public String key() {
      return this == BUILTIN ? "builtin" : "user";
    }
  }
}
