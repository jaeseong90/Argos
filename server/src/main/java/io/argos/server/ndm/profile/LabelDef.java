/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.Oid;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Where a metric label's value comes from (docs/24 section 4.1, {@code labels.<key>}): exactly one
 * of the whole row index, a part of a composite index, a same-index column, a lookup in another
 * table or a constant; then an optional regular expression (first group) and an optional map.
 *
 * @param index the whole row index (dotted)
 * @param indexPart the 1-based part of a composite index, or 0
 * @param column a same-index column, or null
 * @param lookupColumn a column of another table, or null
 * @param lookupIndexFrom a column of this row whose value is the index into the lookup table, or
 *     null (the same index)
 * @param value a constant, or null
 * @param extract a pattern whose first group is the value, or null
 * @param map raw text to label text, empty if none
 */
public record LabelDef(
    boolean index,
    int indexPart,
    @Nullable Oid column,
    @Nullable Oid lookupColumn,
    @Nullable Oid lookupIndexFrom,
    @Nullable String value,
    @Nullable Pattern extract,
    Map<String, String> map) {

  /** Copies the map. */
  public LabelDef {
    map = Map.copyOf(map);
  }
}
