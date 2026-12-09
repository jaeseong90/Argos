/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One poll of the statement statistics of a target (docs/21 sections 3.1 and 3.2).
 *
 * @param at when the poll ran (server clock)
 * @param statsResetAt when the whole statistics store was last reset, if the engine says so
 *     (PostgreSQL 14+ {@code pg_stat_statements_info.stats_reset}); a change resets the baseline
 * @param rows the rows read
 * @param truncated whether the source was cut at the row limit, or full (MySQL digest table: the
 *     NULL-digest row counts what did not fit): the core shows it on the collection status
 * @param procedures the cumulative statistics of stored procedures, functions and triggers as whole
 *     modules (SQL Server {@code sys.dm_exec_procedure_stats}), empty for engines without them
 * @param overflow the cumulative counters of the statements the source could not keep a row for
 *     (MySQL: the NULL-digest row of a full digest table), or null. Its {@code sourceId}, texts,
 *     database and user are ignored; the core adds its increase to the "other queries" row
 *     (signature 0) of the window (added for the MySQL lane, C-306)
 */
public record QueryStatPoll(
    Instant at,
    @Nullable Instant statsResetAt,
    List<QueryStatRow> rows,
    boolean truncated,
    List<ProcedureStatRow> procedures,
    @Nullable QueryStatRow overflow) {

  /** Checks and copies. */
  public QueryStatPoll {
    Objects.requireNonNull(at, "at");
    rows = List.copyOf(rows);
    procedures = procedures == null ? List.of() : List.copyOf(procedures);
  }

  /** A poll without an overflow row. */
  public QueryStatPoll(
      Instant at,
      @Nullable Instant statsResetAt,
      List<QueryStatRow> rows,
      boolean truncated,
      List<ProcedureStatRow> procedures) {
    this(at, statsResetAt, rows, truncated, procedures, null);
  }

  /** A poll without module statistics (the first contract version's shape). */
  public QueryStatPoll(
      Instant at, @Nullable Instant statsResetAt, List<QueryStatRow> rows, boolean truncated) {
    this(at, statsResetAt, rows, truncated, List.of(), null);
  }
}
