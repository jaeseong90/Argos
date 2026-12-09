/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One missing index suggestion of the engine's optimizer (docs/21 section 1 "누락 인덱스"; SQL Server
 * {@code sys.dm_db_missing_index_*}): the columns an index should have for statements the optimizer
 * compiled without one, and what it expects to gain.
 *
 * @param database the database, or null for the connection's
 * @param schema the schema or owner
 * @param table the table
 * @param equalityColumns the columns of equality predicates, in the engine's order (names only)
 * @param inequalityColumns the columns of other predicates (names only)
 * @param includedColumns the columns the index should include (names only)
 * @param seeks seeks the index would have served since the engine started
 * @param scans scans the index would have served since the engine started
 * @param avgTotalUserCost the average cost of the statements that would use it, or null
 * @param avgUserImpact the expected cost reduction in percent (0 to 100), or null
 */
public record MissingIndex(
    @Nullable String database,
    String schema,
    String table,
    List<String> equalityColumns,
    List<String> inequalityColumns,
    List<String> includedColumns,
    long seeks,
    long scans,
    @Nullable Double avgTotalUserCost,
    @Nullable Double avgUserImpact) {

  /** Checks and copies. */
  public MissingIndex {
    Objects.requireNonNull(schema, "schema");
    Objects.requireNonNull(table, "table");
    equalityColumns = equalityColumns == null ? List.of() : List.copyOf(equalityColumns);
    inequalityColumns = inequalityColumns == null ? List.of() : List.copyOf(inequalityColumns);
    includedColumns = includedColumns == null ? List.of() : List.copyOf(includedColumns);
  }
}
