/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The scan statistics of one table (ADR-0011 C-323, docs/21 §5.5 missing index): what the engine
 * counts since its statistics reset (PostgreSQL {@code pg_stat_user_tables}). Raw values; the core
 * cleans the names and keeps at most 20,000 tables per database entity.
 *
 * @param database the database ('' for the connection's)
 * @param schema the schema
 * @param table the table
 * @param liveRows estimated live rows, or null
 * @param seqScans sequential scans, or null
 * @param seqRowsRead rows read by sequential scans, or null
 * @param indexScans index scans, or null
 * @param sizeBytes the table's size, or null
 */
public record TableStat(
    String database,
    String schema,
    String table,
    @Nullable Long liveRows,
    @Nullable Long seqScans,
    @Nullable Long seqRowsRead,
    @Nullable Long indexScans,
    @Nullable Long sizeBytes) {

  /** Checks the names. */
  public TableStat {
    database = database == null ? "" : database;
    Objects.requireNonNull(schema, "schema");
    Objects.requireNonNull(table, "table");
  }
}
