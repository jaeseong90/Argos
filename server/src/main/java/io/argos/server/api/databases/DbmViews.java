/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The response records of the Database Monitoring API (docs/14 section 4.27, docs/21 section 8,
 * ADR-0011 C-306). Signatures and entity ids are unsigned decimal strings; texts, identifiers and
 * plans are collected data (masked by the core) and render as text only.
 */
public final class DbmViews {

  private DbmViews() {}

  /** One database of the list ({@code GET /databases/dbm/summary}). */
  @Schema(name = "DbmSummary")
  public record Summary(
      @JsonProperty("entity_id") String entityId,
      @Schema(description = "Average active client sessions (database load) over the range")
          @Nullable Double load,
      @JsonProperty("load_by_wait_group") Map<String, Double> loadByWaitGroup,
      @JsonProperty("avg_latency_ms") @Nullable Double avgLatencyMs,
      @JsonProperty("calls_per_second") @Nullable Double callsPerSecond,
      @Schema(description = "Blocked sessions over all sampled sessions, 0 to 1")
          @JsonProperty("blocked_ratio")
          @Nullable Double blockedRatio,
      @JsonProperty("connections_used") @Nullable Double connectionsUsed,
      @JsonProperty("connections_max") @Nullable Double connectionsMax,
      @JsonProperty("connection_usage") @Nullable Double connectionUsage,
      @Schema(allowableValues = {"ok", "warning", "critical", "unknown"})
          @JsonProperty("collection_status")
          String collectionStatus,
      @JsonProperty("calling_services") int callingServices) {}

  /** The totals of a range. */
  @Schema(name = "DbmTotals")
  public record Totals(
      long calls,
      @JsonProperty("total_time_ms") double totalTimeMs,
      long rows,
      @Nullable Long errors,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      @JsonProperty("calls_per_second") @Nullable Double callsPerSecond) {}

  /** {@code GET /databases/{entityId}/dbm/overview}. */
  @Schema(name = "DbmOverview")
  public record Overview(
      List<Instant> buckets,
      @JsonProperty("step_seconds") long stepSeconds,
      @JsonProperty("load_by_wait_group") Map<String, List<@Nullable Double>> loadByWaitGroup,
      @JsonProperty("blocked_sessions") List<@Nullable Double> blockedSessions,
      @JsonProperty("calls_per_second") List<@Nullable Double> callsPerSecond,
      @JsonProperty("avg_latency_ms") List<@Nullable Double> avgLatencyMs,
      @JsonProperty("rows_per_second") List<@Nullable Double> rowsPerSecond,
      @JsonProperty("errors_per_second") List<@Nullable Double> errorsPerSecond,
      @JsonProperty("connections_used") List<@Nullable Double> connectionsUsed,
      @JsonProperty("connections_max") List<@Nullable Double> connectionsMax,
      Totals totals,
      @Schema(description = "Whether the last statistics poll was cut at the row limit")
          @JsonProperty("stats_truncated")
          boolean statsTruncated) {}

  /** One row of the top queries. */
  @Schema(name = "DbmQueryRow")
  public record QueryRow(
      String signature,
      @ArgosUntrusted @Nullable String text,
      boolean truncated,
      @Nullable String command,
      @ArgosUntrusted @Nullable String procedure,
      @ArgosUntrusted @Nullable String database,
      @ArgosUntrusted @Nullable String user,
      long calls,
      @JsonProperty("total_time_ms") double totalTimeMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      long rows,
      @Nullable Long errors,
      @Schema(description = "Share of the total time of the database in the range, 0 to 1")
          @Nullable Double share,
      @Schema(description = "The engine's own columns (only those the engine reports)")
          Map<String, Double> columns,
      @Schema(description = "Applications whose SQL links to this query") int services,
      @Schema(description = "True for the other-queries row (signature 0)") boolean other) {}

  /** The series of one query. */
  @Schema(name = "DbmQuerySeries")
  public record QuerySeries(
      List<@Nullable Double> calls,
      @JsonProperty("avg_ms") List<@Nullable Double> avgMs,
      List<@Nullable Double> rows,
      @JsonProperty("total_time_ms") List<@Nullable Double> totalTimeMs,
      List<@Nullable Double> errors,
      @Schema(description = "This query's share of the database time per bucket, 0 to 1")
          List<@Nullable Double> share,
      Map<String, List<@Nullable Double>> columns) {}

  /** The calls of a query per database and user. */
  @Schema(name = "DbmBreakdown")
  public record Breakdown(
      @ArgosUntrusted String database,
      @ArgosUntrusted String user,
      long calls,
      @JsonProperty("total_time_ms") double totalTimeMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs) {}

  /** One plan of a query. */
  @Schema(name = "DbmPlanSummary")
  public record PlanSummary(
      @JsonProperty("plan_signature") String planSignature,
      @Nullable String format,
      @JsonProperty("total_cost") @Nullable Double totalCost,
      @JsonProperty("estimated_rows") @Nullable Double estimatedRows,
      long samples,
      @JsonProperty("first_seen") Instant firstSeen,
      @JsonProperty("last_seen") Instant lastSeen,
      @Schema(description = "Cost over the cheapest plan of the query (1 = cheapest)")
          @JsonProperty("relative_cost")
          @Nullable Double relativeCost) {}

  /** An application statement linked to a query. */
  @Schema(name = "DbmServiceLink")
  public record ServiceLink(
      @JsonProperty("app_id") int appId,
      @ArgosUntrusted @JsonProperty("app_name") @Nullable String appName,
      @JsonProperty("sql_id") String sqlId) {}

  /** {@code GET /databases/{entityId}/dbm/queries/{signature}}. */
  @Schema(name = "DbmQueryDetail")
  public record QueryDetail(
      String signature,
      @ArgosUntrusted @Nullable String text,
      boolean truncated,
      @Nullable String command,
      @ArgosUntrusted @Nullable String procedure,
      @JsonProperty("first_seen") @Nullable Instant firstSeen,
      @JsonProperty("last_seen") @Nullable Instant lastSeen,
      QueryRow totals,
      List<Instant> buckets,
      @JsonProperty("step_seconds") long stepSeconds,
      QuerySeries series,
      List<Breakdown> breakdown,
      List<PlanSummary> plans,
      List<ServiceLink> services) {}

  /** An application a session belongs to (matched by its program name). */
  @Schema(name = "DbmSessionService")
  public record SessionService(
      @JsonProperty("app_id") int appId,
      @ArgosUntrusted @JsonProperty("app_name") String appName) {}

  /** One sampled session. */
  @Schema(name = "DbmSample")
  public record Sample(
      Instant ts,
      @ArgosUntrusted @JsonProperty("session_id") String sessionId,
      @ArgosUntrusted String database,
      @ArgosUntrusted String user,
      @ArgosUntrusted String application,
      @Schema(description = "Client address as the IP collection mode keeps it (masked by default)")
          @ArgosUntrusted
          @JsonProperty("client_addr")
          String clientAddr,
      @Schema(allowableValues = {"active", "idle_in_transaction", "idle", "other"}) String state,
      boolean background,
      @Schema(allowableValues = {"none", "cpu", "io", "lock", "commit_log", "network", "other"})
          @JsonProperty("wait_group")
          String waitGroup,
      @ArgosUntrusted @JsonProperty("wait_event") String waitEvent,
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      boolean truncated,
      @JsonProperty("statement_elapsed_ms") @Nullable Long statementElapsedMs,
      @JsonProperty("transaction_elapsed_ms") @Nullable Long transactionElapsedMs,
      @JsonProperty("state_elapsed_ms") @Nullable Long stateElapsedMs,
      @ArgosUntrusted @JsonProperty("blocked_by") List<String> blockedBy,
      @JsonProperty("blocking_count") int blockingCount,
      @JsonProperty("root_blocker") boolean rootBlocker,
      @Schema(
              description =
                  "The application whose name equals the session's program name, if the caller may"
                      + " see it")
          @JsonProperty("matched_app")
          @Nullable SessionService matchedApp) {}

  /** One plan node. */
  @Schema(name = "DbmNode")
  public record Node(
      int id,
      @JsonProperty("parent_id") @Nullable Integer parentId,
      int depth,
      @ArgosUntrusted String operation,
      @ArgosUntrusted @Nullable String object,
      @ArgosUntrusted @Nullable String index,
      @JsonProperty("estimated_rows") @Nullable Double estimatedRows,
      @JsonProperty("total_cost") @Nullable Double totalCost,
      @ArgosUntrusted @Nullable String detail) {}

  /** {@code GET /databases/{entityId}/dbm/plans/{planSignature}}. */
  @Schema(name = "DbmPlan")
  public record Plan(
      @JsonProperty("plan_signature") String planSignature,
      String signature,
      @Schema(
              allowableValues = {
                "postgresql_json",
                "mysql_json",
                "sqlserver_xml",
                "oracle_rows_json"
              })
          String format,
      @Schema(description = "The masked plan document (JSON or XML text)") @ArgosUntrusted
          String plan,
      @JsonProperty("total_cost") @Nullable Double totalCost,
      @JsonProperty("estimated_rows") @Nullable Double estimatedRows,
      @JsonProperty("last_seen") Instant lastSeen,
      List<Node> nodes) {}

  /** One activity snapshot. */
  @Schema(name = "DbmSnapshot")
  public record Snapshot(
      Instant ts,
      int sessions,
      int active,
      int blocked,
      @JsonProperty("idle_in_transaction") int idleInTransaction,
      boolean truncated) {}

  /** A node of the blocking tree. */
  @Schema(name = "DbmTreeNode")
  public record TreeNode(
      @ArgosUntrusted @JsonProperty("session_id") String sessionId, List<TreeNode> children) {}

  /** {@code GET /databases/{entityId}/dbm/activity}. */
  @Schema(name = "DbmActivity")
  public record Activity(
      @Nullable Snapshot snapshot,
      List<Sample> sessions,
      @JsonProperty("blocking_tree") List<TreeNode> blockingTree) {}

  /** A root blocker of a range. */
  @Schema(name = "DbmRootBlocker")
  public record RootBlocker(
      @ArgosUntrusted @JsonProperty("session_id") String sessionId,
      @ArgosUntrusted String user,
      @ArgosUntrusted String application,
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      long samples,
      @JsonProperty("max_blocked") long maxBlocked,
      @JsonProperty("max_duration_seconds") @Nullable Double maxDurationSeconds,
      @JsonProperty("first_seen") Instant firstSeen,
      @JsonProperty("last_seen") Instant lastSeen,
      @Schema(description = "Seen in the latest snapshot of the range") boolean active) {}

  /** A query that waited for a lock. */
  @Schema(name = "DbmWaitingQuery")
  public record WaitingQuery(
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      long samples,
      @JsonProperty("max_wait_seconds") @Nullable Double maxWaitSeconds) {}

  /** {@code GET /databases/{entityId}/dbm/blocking}. */
  @Schema(name = "DbmBlocking")
  public record Blocking(
      List<Instant> buckets,
      @JsonProperty("step_seconds") long stepSeconds,
      @JsonProperty("blocked_sessions") List<@Nullable Double> blockedSessions,
      @JsonProperty("blocking_duration_max_seconds") List<@Nullable Double> blockingDurationMax,
      @JsonProperty("root_blockers") List<RootBlocker> rootBlockers,
      @JsonProperty("waiting_queries") List<WaitingQuery> waitingQueries,
      @Schema(
              description =
                  "Blocked session time in the range (samples times the sampling interval)")
          @JsonProperty("blocking_seconds")
          double blockingSeconds,
      @Schema(description = "Distinct blocked executions (session and query) in the range")
          @JsonProperty("blocked_executions")
          long blockedExecutions) {}

  /** The load of one wait group. */
  @Schema(name = "DbmWaitGroupLoad")
  public record WaitGroupLoad(
      @JsonProperty("wait_group") String waitGroup, double load, List<@Nullable Double> series) {}

  /** The load of one wait event. */
  @Schema(name = "DbmWaitEvent")
  public record WaitEvent(
      @JsonProperty("wait_group") String waitGroup,
      @ArgosUntrusted @JsonProperty("wait_event") String waitEvent,
      double load) {}

  /** The load of one query by wait group. */
  @Schema(name = "DbmWaitQuery")
  public record WaitQuery(
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      double load,
      @JsonProperty("by_group") Map<String, Double> byGroup) {}

  /** {@code GET /databases/{entityId}/dbm/waits}. */
  @Schema(name = "DbmWaits")
  public record Waits(
      List<Instant> buckets,
      @JsonProperty("step_seconds") long stepSeconds,
      List<WaitGroupLoad> groups,
      List<WaitEvent> events,
      List<WaitQuery> queries) {}

  /** One server setting. */
  @Schema(name = "DbmSetting")
  public record Setting(
      @ArgosUntrusted String name,
      @Schema(description = "The value; **** for a setting whose name says it holds a secret")
          @ArgosUntrusted
          @Nullable String value,
      @ArgosUntrusted @Nullable String unit,
      @ArgosUntrusted @JsonProperty("default_value") @Nullable String defaultValue,
      @ArgosUntrusted @Nullable String source,
      @JsonProperty("pending_restart") boolean pendingRestart,
      @JsonProperty("changed_from_default") boolean changedFromDefault,
      @JsonProperty("value_changed_at") @Nullable Instant valueChangedAt) {}

  /** One setting change. */
  @Schema(name = "DbmSettingChange")
  public record SettingChange(
      @ArgosUntrusted String name,
      @ArgosUntrusted @JsonProperty("old_value") @Nullable String oldValue,
      @ArgosUntrusted @JsonProperty("new_value") @Nullable String newValue,
      @JsonProperty("changed_at") Instant changedAt) {}

  /** One participant of a deadlock. */
  @Schema(name = "DbmDeadlockProcess")
  public record DeadlockProcess(
      @ArgosUntrusted @JsonProperty("session_id") String sessionId,
      boolean victim,
      @ArgosUntrusted String database,
      @ArgosUntrusted String user,
      @ArgosUntrusted String application,
      @ArgosUntrusted @JsonProperty("wait_resource") String waitResource,
      @ArgosUntrusted @JsonProperty("lock_mode") String lockMode,
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text) {}

  /** One deadlock (SQL Server). */
  @Schema(name = "DbmDeadlock")
  public record Deadlock(
      @ArgosUntrusted @JsonProperty("deadlock_id") String deadlockId,
      Instant ts,
      @ArgosUntrusted @JsonProperty("victim_session") String victimSession,
      List<DeadlockProcess> processes,
      @Schema(description = "The masked report (XML text); only on the single deadlock")
          @ArgosUntrusted
          @Nullable String report,
      @JsonProperty("report_truncated") @Nullable Boolean reportTruncated) {}

  /** One recommendation. */
  @Schema(name = "DbmRecommendation")
  public record Recommendation(
      @Schema(
              allowableValues = {
                "long_running",
                "high_impact_blocker",
                "many_rows",
                "missing_index",
                "unused_index",
                "duplicate_index",
                "temp_spill",
                "query_regression"
              })
          String kind,
      @Schema(allowableValues = {"info", "warning", "critical"}) String severity,
      @ArgosUntrusted @Nullable String database,
      @ArgosUntrusted @Nullable String schema,
      @ArgosUntrusted @Nullable String table,
      @ArgosUntrusted @Nullable String index,
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      @Schema(
              description =
                  "The numbers behind the recommendation (kind-specific keys); missing_index from"
                      + " the optimizer also lists equality_columns, inequality_columns and"
                      + " included_columns (collected names, text only)")
          @ArgosUntrusted
          Map<String, Object> detail) {}

  /** An application calling the database. */
  @Schema(name = "DbmCallingService")
  public record CallingService(
      @JsonProperty("app_id") int appId,
      @ArgosUntrusted @JsonProperty("app_name") @Nullable String appName,
      @Schema(description = "Linked query signatures of this database") int queries,
      @Schema(description = "Database-side calls of those queries in the range") long calls,
      @Schema(description = "Whether the link comes from the agent's db_target only (no statement)")
          @JsonProperty("relation_only")
          boolean relationOnly) {}

  /** One stored procedure (SQL Server module). */
  @Schema(name = "DbmProcedure")
  public record Procedure(
      @ArgosUntrusted String database,
      @ArgosUntrusted String schema,
      @ArgosUntrusted String name,
      @Nullable String type,
      long calls,
      @JsonProperty("total_time_ms") double totalTimeMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      Map<String, Double> columns) {}

  /**
   * One step of an install script. The SQL is built by the server but carries the operator-typed
   * account and database names (validated), so it is text only like collected strings.
   */
  @Schema(name = "DbmInstallStep")
  public record InstallStep(
      String purpose,
      @ArgosUntrusted String sql,
      @JsonProperty("connect_as") String connectAs,
      @ArgosUntrusted @Nullable String database,
      @JsonProperty("required_for") List<String> requiredFor) {}

  /** {@code GET /admin/integrations/install-sql}. */
  @Schema(name = "DbmInstallSql")
  public record InstallSql(
      String vendor, String variant, List<InstallStep> steps, List<String> notes) {}

  /** A link from an application statement to a database query. */
  @Schema(name = "DbmSqlLink")
  public record SqlLink(
      @JsonProperty("sql_id") String sqlId,
      @JsonProperty("entity_id") String entityId,
      String signature) {}
}
