/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.Oid;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A device metadata field of a profile (docs/24 section 4.1, {@code metadata.<key>}).
 *
 * @param oid the scalar OID, or null for a constant
 * @param value the constant, or null
 * @param extract a pattern whose first group is the value, or null
 * @param map raw text to result text, empty if none
 */
public record MetadataDef(
    @Nullable Oid oid, @Nullable String value, @Nullable Pattern extract, Map<String, String> map) {

  /** The accepted metadata keys. */
  public static final List<String> KEYS =
      List.of("vendor", "model", "os_name", "os_version", "serial");

  /** Copies the map. */
  public MetadataDef {
    map = Map.copyOf(map);
  }
}
