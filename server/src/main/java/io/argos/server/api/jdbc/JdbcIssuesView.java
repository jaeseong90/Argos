/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.jdbc;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The JDBC resource issues of an application (14 §4.8 {@code GET /apps/{appId}/jdbc-issues}, 15
 * §9.6, ADR-0011 C-310).
 *
 * @param totals transactions per issue kind of the range (every transaction, xlog)
 * @param groups the issue groups (profiled transactions, a sample)
 * @param heldLongNow connections held past the threshold right now, per instance and pool
 * @param outsideTx connections held outside a transaction (agent events, newest first)
 */
@Schema(name = "JdbcIssues")
public record JdbcIssuesView(
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Totals totals,
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Group> groups,
    @JsonProperty("held_long_now") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        List<HeldLong> heldLongNow,
    @JsonProperty("outside_tx") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        List<OutsideTx> outsideTx) {

  public JdbcIssuesView {
    groups = List.copyOf(groups);
    heldLongNow = List.copyOf(heldLongNow);
    outsideTx = List.copyOf(outsideTx);
  }

  /**
   * Transactions of the range with each issue kind (xlog.jdbc_issues, complete counts; the {@code
   * kind} filter narrows the groups only).
   */
  @Schema(name = "JdbcIssueTotals")
  public record Totals(
      @JsonProperty("connection_not_closed") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          long connectionNotClosed,
      @JsonProperty("statement_not_closed") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          long statementNotClosed,
      @JsonProperty("resultset_not_closed") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          long resultsetNotClosed,
      @JsonProperty("commit_missing") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          long commitMissing,
      @JsonProperty("fetch_excess") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          long fetchExcess,
      @JsonProperty("connection_held_long") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          long connectionHeldLong) {

    /** The totals of the counts by kind number (index 1 to 6). */
    static Totals of(long[] byKind) {
      return new Totals(byKind[1], byKind[2], byKind[3], byKind[4], byKind[5], byKind[6]);
    }
  }

  /**
   * One issue group.
   *
   * @param kind the issue kind
   * @param sqlId the statement (group_by sql, statement, result set and fetch issues), or absent
   * @param sqlNormalized the normalized statement, at most 2 KB, or absent
   * @param pool the connection pool (group_by sql or pool, connection issues), or absent
   * @param serviceId the service (group_by service), or absent
   * @param service the service name, or absent
   * @param db the JDBC target (group_by sql), or absent
   * @param count JDBC_ISSUE steps of the group in the profiled transactions
   * @param transactions transactions: every one (xlog) for group_by kind and service, the profiled
   *     ones otherwise
   * @param firstTs the first transaction start of the group
   * @param lastTs the last transaction start of the group
   * @param maxHeldMs the longest hold (connection issues), or absent
   * @param maxRows the largest count (open statements, fetched rows), or absent
   * @param exampleTxId the newest transaction of the group
   * @param exampleTs its start
   * @param hasStack whether that step carries the acquisition stack
   */
  @Schema(name = "JdbcIssueGroup")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Group(
      @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              allowableValues = {
                "connection_not_closed",
                "statement_not_closed",
                "resultset_not_closed",
                "commit_missing",
                "fetch_excess",
                "connection_held_long"
              })
          String kind,
      @JsonProperty("sql_id") @Nullable String sqlId,
      @JsonProperty("sql_normalized") @ArgosUntrusted @Nullable String sqlNormalized,
      @ArgosUntrusted @Nullable String pool,
      @JsonProperty("service_id") @Nullable String serviceId,
      @ArgosUntrusted @Nullable String service,
      @ArgosUntrusted @Nullable String db,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long count,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long transactions,
      @JsonProperty("first_ts") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Instant firstTs,
      @JsonProperty("last_ts") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant lastTs,
      @JsonProperty("max_held_ms") @Nullable Long maxHeldMs,
      @JsonProperty("max_rows") @Nullable Long maxRows,
      @JsonProperty("example_tx_id") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          String exampleTxId,
      @JsonProperty("example_ts") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Instant exampleTs,
      @JsonProperty("has_stack") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          boolean hasStack) {}

  /**
   * Connections of a pool held past {@code jdbc.leak.held-threshold-ms} on an instance right now
   * (gauge {@code jdbc_connections_held_long}, latest sample of the last minute).
   *
   * @param instanceId the instance
   * @param pool the pool
   * @param count the connections
   */
  @Schema(name = "JdbcHeldLong")
  public record HeldLong(
      @JsonProperty("instance_id") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          int instanceId,
      @ArgosUntrusted @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String pool,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long count) {}

  /**
   * A connection held outside a transaction (agent event {@code JDBC_LEAK_SUSPECTED}: a batch or
   * scheduler thread of its own).
   *
   * @param ts when the server received it
   * @param instanceId the instance
   * @param pool the pool
   * @param heldS the longest hold in seconds
   * @param count the connections held past the threshold
   */
  @Schema(name = "JdbcOutsideTx")
  public record OutsideTx(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant ts,
      @JsonProperty("instance_id") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          int instanceId,
      @ArgosUntrusted @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String pool,
      @JsonProperty("held_s") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long heldS,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long count) {}
}
