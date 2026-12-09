/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One index (docs/21 section 2, for the missing and unused index recommendations).
 *
 * @param database the database, or null for the connection's
 * @param schema the schema or owner
 * @param table the table
 * @param index the index
 * @param columns the key columns in order (expressions as the engine prints them, raw: the core
 *     masks literals)
 * @param unique whether it is unique
 * @param primary whether it is the primary key
 * @param scans index scans since the statistics were reset, or null
 * @param sizeBytes its size, or null
 */
public record IndexInfo(
    @Nullable String database,
    String schema,
    String table,
    String index,
    List<String> columns,
    boolean unique,
    boolean primary,
    @Nullable Long scans,
    @Nullable Long sizeBytes) {

  /** Checks and copies. */
  public IndexInfo {
    Objects.requireNonNull(schema, "schema");
    Objects.requireNonNull(table, "table");
    Objects.requireNonNull(index, "index");
    columns = columns == null ? List.of() : List.copyOf(columns);
  }
}
