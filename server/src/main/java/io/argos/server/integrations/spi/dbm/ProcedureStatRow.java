/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The cumulative statistics of one stored procedure, function or trigger as a whole module (docs/21
 * section 1, "상위 쿼리: SQL Server 저장 프로시저 묶음"; SQL Server {@code sys.dm_exec_procedure_stats}). The
 * core computes increases like {@link QueryStatRow} and keeps them apart from the statement rows (a
 * module's time includes its statements' time).
 *
 * @param sourceId the row's key within the target, stable between polls (SQL Server {@code
 *     proc:<database_id>:<object_id>})
 * @param database the database, or null
 * @param schema the schema, or null
 * @param name the module's name (an object name, not a text: kept as is)
 * @param type the engine's object type code (SQL Server {@code P}, {@code PC}, {@code X}, {@code
 *     FN}, {@code TR}), or null
 * @param entrySince when the engine cached it ({@code cached_time}); a change means it was
 *     recreated. Null: recreation is detected by a decreasing count
 * @param calls executions
 * @param totalTimeMs total elapsed time in milliseconds
 * @param extra the engine's other cumulative counters (SQL Server {@link
 *     QueryStatColumn#WORKER_TIME_MS}, {@link QueryStatColumn#LOGICAL_READS}, {@link
 *     QueryStatColumn#PHYSICAL_READS}, {@link QueryStatColumn#LOGICAL_WRITES}, {@link
 *     QueryStatColumn#SPILLS})
 */
public record ProcedureStatRow(
    String sourceId,
    @Nullable String database,
    @Nullable String schema,
    String name,
    @Nullable String type,
    @Nullable Instant entrySince,
    long calls,
    double totalTimeMs,
    Map<QueryStatColumn, Double> extra) {

  /** Checks the key and name and copies the counters. */
  public ProcedureStatRow {
    Objects.requireNonNull(sourceId, "sourceId");
    Objects.requireNonNull(name, "name");
    EnumMap<QueryStatColumn, Double> copy = new EnumMap<>(QueryStatColumn.class);
    if (extra != null) {
      extra.forEach(
          (k, v) -> {
            if (k != null && v != null) {
              copy.put(k, v);
            }
          });
    }
    extra = Map.copyOf(copy);
  }
}
