/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ingest.api;

import io.argos.proto.v1.TransactionKind;
import java.util.Objects;

/**
 * One XLog point for the realtime bus (12 §3.7 topic {@code xlog}), with the values as stored in
 * {@code xlog}: {@code tsMs} after the C-129 correction and the D-15 clamp.
 *
 * @param txId {@code tx_id} (never corrected, C-129 (6))
 * @param tsMs stored {@code ts}, epoch milliseconds
 * @param elapsedMs stored {@code elapsed_ms}
 * @param kind transaction kind (never UNSPECIFIED: such items do not reach the pipeline, C-143 (1))
 * @param serviceId {@code service_id}
 * @param error {@code error}
 * @param httpStatus stored {@code http_status} (BATCH: 1 failure, 0 success, C-143 (3))
 * @param errorGroupId {@code error_group_id} (C-131), 0 without an error
 * @param jdbcIssues stored {@code jdbc_issues} (ADR-0011 C-310): JdbcIssueKind bits, 0 when none
 * @param depth the stored Y-axis columns of the point (ADR-0011 C-331 (2): the WebSocket {@code
 *     xlog} {@code fields}), {@link Depth#NONE} when the caller has none
 */
public record XlogPoint(
    long txId,
    long tsMs,
    int elapsedMs,
    TransactionKind kind,
    long serviceId,
    boolean error,
    int httpStatus,
    long errorGroupId,
    int jdbcIssues,
    Depth depth) {

  /**
   * The stored values of the XLog Y-axis views (ADR-0011 C-331 (1)), as written to {@code xlog}.
   *
   * @param sqlCount {@code sql_count}
   * @param sqlTimeMs {@code sql_time_ms}
   * @param extCount {@code ext_count}
   * @param extTimeMs {@code ext_time_ms}
   * @param cpuTimeMs {@code cpu_time_ms}, -1 when not measured (D-23, virtual threads)
   * @param dbcWaitMs {@code dbc_wait_ms}
   */
  public record Depth(
      int sqlCount, int sqlTimeMs, int extCount, int extTimeMs, int cpuTimeMs, int dbcWaitMs) {

    /** No values (tests and callers without them): zero counts and times, CPU not measured. */
    public static final Depth NONE = new Depth(0, 0, 0, 0, -1, 0);
  }

  /** Validates the kind. */
  public XlogPoint {
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(depth, "depth");
  }

  /** A point without the Y-axis columns (before ADR-0011 C-331). */
  public XlogPoint(
      long txId,
      long tsMs,
      int elapsedMs,
      TransactionKind kind,
      long serviceId,
      boolean error,
      int httpStatus,
      long errorGroupId,
      int jdbcIssues) {
    this(
        txId,
        tsMs,
        elapsedMs,
        kind,
        serviceId,
        error,
        httpStatus,
        errorGroupId,
        jdbcIssues,
        Depth.NONE);
  }

  /** A point without JDBC resource issues (the fields before ADR-0011 C-310). */
  public XlogPoint(
      long txId,
      long tsMs,
      int elapsedMs,
      TransactionKind kind,
      long serviceId,
      boolean error,
      int httpStatus,
      long errorGroupId) {
    this(txId, tsMs, elapsedMs, kind, serviceId, error, httpStatus, errorGroupId, 0, Depth.NONE);
  }
}
