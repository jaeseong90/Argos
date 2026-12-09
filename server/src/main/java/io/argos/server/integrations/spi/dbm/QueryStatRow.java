/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One statement row of a statistics poll, cumulative as the database keeps it (docs/21 section
 * 3.1).
 *
 * @param sourceId the row's key within the target, stable between polls: the engine's own id with
 *     whatever else makes the row unique (PostgreSQL {@code userid:dbid:queryid[:toplevel]}, MySQL
 *     {@code schema:digest}, SQL Server {@code query_hash:plan_handle}, Oracle {@code
 *     sql_id:plan_hash_value}). Used only to join polls, never as the signature (section 2).
 * @param database the database or schema, or null
 * @param user the database user, or null
 * @param text the statement text as the database returned it, or null when not read this time (see
 *     {@link DbmSink#needsText}); raw: the core masks it
 * @param textTruncated whether the database cut the text (PostgreSQL {@code
 *     track_activity_query_size}, MySQL digest length): the core then marks it and asks no plan
 * @param entrySince when the database created this row, if it says so (PostgreSQL 17 {@code
 *     stats_since}, MySQL {@code FIRST_SEEN}, SQL Server {@code creation_time}); a change means the
 *     row was recreated. Null: the core detects recreation by a decreasing count
 * @param calls executions
 * @param totalTimeMs total execution time in milliseconds
 * @param rows rows returned or affected
 * @param errors executions that ended in an error, or null when the engine does not count them
 * @param extra the engine's other cumulative counters
 * @param procedure the module the statement belongs to as {@code schema.name} (SQL Server {@code
 *     dm_exec_sql_text.objectid}), or null for an ad hoc statement or an engine without the link
 */
public record QueryStatRow(
    String sourceId,
    @Nullable String database,
    @Nullable String user,
    @Nullable String text,
    boolean textTruncated,
    @Nullable Instant entrySince,
    long calls,
    double totalTimeMs,
    long rows,
    @Nullable Long errors,
    Map<QueryStatColumn, Double> extra,
    @Nullable String procedure) {

  /** Checks the key and copies the counters. */
  public QueryStatRow {
    Objects.requireNonNull(sourceId, "sourceId");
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

  /** A row without a module (the first contract version's shape). */
  public QueryStatRow(
      String sourceId,
      @Nullable String database,
      @Nullable String user,
      @Nullable String text,
      boolean textTruncated,
      @Nullable Instant entrySince,
      long calls,
      double totalTimeMs,
      long rows,
      @Nullable Long errors,
      Map<QueryStatColumn, Double> extra) {
    this(
        sourceId,
        database,
        user,
        text,
        textTruncated,
        entrySince,
        calls,
        totalTimeMs,
        rows,
        errors,
        extra,
        null);
  }
}
