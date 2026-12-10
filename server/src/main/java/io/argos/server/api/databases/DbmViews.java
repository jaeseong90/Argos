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
      @JsonProperty("calling_services") int callingServices,
      @Schema(
              description =
                  "The replication role the metrics item last read (ADR-0011 C-323): primary,"
                      + " replica, writer, reader or mixed; null before the first read or for a"
                      + " cluster entity",
              allowableValues = {"primary", "replica", "writer", "reader", "mixed"})
          @JsonProperty("replication_role")
          @Nullable String replicationRole,
      @Schema(description = "When the role last changed, or null") @JsonProperty("role_changed_at")
          @Nullable Instant roleChangedAt,
      @Schema(description = "The cluster entity the instance is a member of (unsigned decimal)")
          @JsonProperty("cluster_entity_id")
          @Nullable String clusterEntityId,
      @Schema(
              description =
                  "The status of the database list (docs/26 section 2.1.1, ADR-0011 C-326): the"
                      + " highest severity of its firing alerts, else collection_failed (collection"
                      + " stopped), warning (reduced collection) or ok",
              allowableValues = {"critical", "warning", "ok", "collection_failed"})
          @Nullable String status,
      @Schema(
              description = "The highest severity of its firing alerts, or null",
              allowableValues = {"warn", "critical"})
          @JsonProperty("alert_severity")
          @Nullable String alertSeverity,
      @Schema(description = "Its firing or acknowledged alerts") @JsonProperty("alerts_firing")
          int alertsFiring,
      @Schema(description = "The alert event of the most severe firing alert, or null")
          @JsonProperty("alert_event_id")
          @Nullable String alertEventId,
      @Schema(description = "The longest running statement now (newest point within 60 s)")
          @JsonProperty("longest_running_seconds")
          @Nullable Double longestRunningSeconds,
      @Schema(description = "The longest blocking now (newest point within 60 s)")
          @JsonProperty("longest_blocking_seconds")
          @Nullable Double longestBlockingSeconds,
      @Schema(description = "The largest replication lag of its replicas (newest within 15 min)")
          @JsonProperty("replication_lag_seconds")
          @Nullable Double replicationLagSeconds,
      @Schema(description = "Average active sessions over the range in 24 steps (null: no sample)")
          @JsonProperty("load_trend")
          List<@Nullable Double> loadTrend) {

    /** The list columns without the area additions (ADR-0011 C-306, C-323). */
    public Summary(
        String entityId,
        @Nullable Double load,
        Map<String, Double> loadByWaitGroup,
        @Nullable Double avgLatencyMs,
        @Nullable Double callsPerSecond,
        @Nullable Double blockedRatio,
        @Nullable Double connectionsUsed,
        @Nullable Double connectionsMax,
        @Nullable Double connectionUsage,
        String collectionStatus,
        int callingServices,
        @Nullable String replicationRole,
        @Nullable Instant roleChangedAt,
        @Nullable String clusterEntityId) {
      this(
          entityId,
          load,
          loadByWaitGroup,
          avgLatencyMs,
          callsPerSecond,
          blockedRatio,
          connectionsUsed,
          connectionsMax,
          connectionUsage,
          collectionStatus,
          callingServices,
          replicationRole,
          roleChangedAt,
          clusterEntityId,
          null,
          null,
          0,
          null,
          null,
          null,
          null,
          List.of());
    }

    /** This row with the area columns (DbmFleetQueries#enrich, ADR-0011 C-326). */
    public Summary withArea(
        String status,
        @Nullable String alertSeverity,
        int alertsFiring,
        @Nullable String alertEventId,
        @Nullable Double longestRunningSeconds,
        @Nullable Double longestBlockingSeconds,
        @Nullable Double replicationLagSeconds,
        List<@Nullable Double> loadTrend) {
      return new Summary(
          entityId,
          load,
          loadByWaitGroup,
          avgLatencyMs,
          callsPerSecond,
          blockedRatio,
          connectionsUsed,
          connectionsMax,
          connectionUsage,
          collectionStatus,
          callingServices,
          replicationRole,
          roleChangedAt,
          clusterEntityId,
          status,
          alertSeverity,
          alertsFiring,
          alertEventId,
          longestRunningSeconds,
          longestBlockingSeconds,
          replicationLagSeconds,
          loadTrend);
    }
  }

  /** One member of a cluster (ADR-0011 C-323). */
  @Schema(name = "DbmClusterMember")
  public record ClusterMember(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted String name,
      @Schema(allowableValues = {"primary", "replica", "writer", "reader", "mixed"})
          @JsonProperty("replication_role")
          @Nullable String replicationRole,
      @JsonProperty("role_changed_at") @Nullable Instant roleChangedAt,
      @JsonProperty("role_seen_at") @Nullable Instant roleSeenAt) {}

  /** {@code GET /databases/{entityId}/dbm/cluster} (ADR-0011 C-323). */
  @Schema(name = "DbmCluster")
  public record Cluster(
      @Schema(description = "The entity asked for (unsigned decimal)") @JsonProperty("entity_id")
          String entityId,
      @Schema(description = "The cluster entity, or null when the database is in none")
          @JsonProperty("cluster_entity_id")
          @Nullable String clusterEntityId,
      @ArgosUntrusted @JsonProperty("cluster_name") @Nullable String clusterName,
      @Schema(description = "The members (the instance itself when in no cluster), at most 64")
          List<ClusterMember> members,
      @Schema(description = "The role changes of the members, newest first, at most 50 (30 days)")
          @JsonProperty("role_changes")
          List<Event> roleChanges) {}

  /** One Database Monitoring event (ADR-0011 C-323). */
  @Schema(name = "DbmEvent")
  public record Event(
      String id,
      Instant ts,
      @Schema(allowableValues = {"role_change", "plan_cost_change", "aws_event"}) String type,
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted @JsonProperty("entity_name") @Nullable String entityName,
      @JsonProperty("cluster_entity_id") @Nullable String clusterEntityId,
      @JsonProperty("from_role") @Nullable String fromRole,
      @JsonProperty("to_role") @Nullable String toRole,
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      @JsonProperty("plan_signature") @Nullable String planSignature,
      @JsonProperty("previous_plan_signature") @Nullable String previousPlanSignature,
      @Nullable Double cost,
      @JsonProperty("previous_cost") @Nullable Double previousCost,
      @JsonProperty("cost_ratio") @Nullable Double costRatio,
      @ArgosUntrusted @Nullable String database,
      @Schema(
              description =
                  "aws_event: the RDS event category (failover, failure, maintenance,"
                      + " notification, availability, low storage, ...)",
              maxLength = 32)
          @Nullable String category,
      @Schema(description = "aws_event: the RDS event message", maxLength = 512) @ArgosUntrusted
          @Nullable String message) {}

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
      @JsonProperty("report_truncated") @Nullable Boolean reportTruncated,
      @Schema(
              description =
                  "The wait-for graph read from the masked report (SQL Server); only on the single"
                      + " deadlock, null when the report is cut or not a SQL Server deadlock"
                      + " document")
          DeadlockGraphs.@Nullable Graph graph) {}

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
                "query_regression",
                "disk_queue_depth",
                "low_storage"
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
                      + " the optimizer (source optimizer) also lists equality_columns,"
                      + " inequality_columns and included_columns; missing_index from sequential"
                      + " scans (source seq_scan, PostgreSQL) lists equality_columns,"
                      + " inequality_columns, live_rows, seq_scans, seq_rows_read, index_scans,"
                      + " seq_scan_share, size_bytes, estimated_rows and queries (signatures);"
                      + " disk_queue_depth and low_storage (source cloudwatch, managed databases)"
                      + " list avg_disk_queue_depth, max_disk_queue_depth, minutes or"
                      + " free_storage_percent, free_storage_bytes, allocated_storage_bytes,"
                      + " max_allocated_storage_bytes, storage_autoscaling"
                      + " (collected names, text only)")
          @ArgosUntrusted
          Map<String, Object> detail,
      @Schema(
              description =
                  "When the recommendation monitor (every 5 minutes) first found it, this"
                      + " occurrence (docs/26 section 2.6); null when it was found by this read"
                      + " and the monitor has not stored it yet")
          @JsonProperty("first_seen")
          @Nullable Instant firstSeen,
      @Schema(description = "The last monitor run that found it; null as first_seen")
          @JsonProperty("last_seen")
          @Nullable Instant lastSeen,
      @Schema(
              description =
                  "open: found by the last evaluation; resolved: the monitor no longer finds it"
                      + " (kept 90 days)",
              allowableValues = {"open", "resolved"})
          @Nullable String state,
      @Schema(description = "When the monitor no longer found it; null while open")
          @JsonProperty("resolved_at")
          @Nullable Instant resolvedAt) {

    /** A recommendation as computed, without the stored times (state open). */
    public Recommendation(
        String kind,
        String severity,
        @Nullable String database,
        @Nullable String schema,
        @Nullable String table,
        @Nullable String index,
        @Nullable String signature,
        @Nullable String text,
        Map<String, Object> detail) {
      this(
          kind, severity, database, schema, table, index, signature, text, detail, null, null,
          "open", null);
    }

    /** This recommendation with the stored times of its occurrence. */
    public Recommendation withStored(
        @Nullable Instant first, @Nullable Instant last, String st, @Nullable Instant resolved) {
      return new Recommendation(
          kind, severity, database, schema, table, index, signature, text, detail, first, last, st,
          resolved);
    }
  }

  /** An application calling the database. */
  @Schema(name = "DbmCallingService")
  public record CallingService(
      @JsonProperty("app_id") int appId,
      @ArgosUntrusted @JsonProperty("app_name") @Nullable String appName,
      @Schema(description = "Linked query signatures of this database") int queries,
      @Schema(description = "Database-side calls of those queries in the range") long calls,
      @Schema(description = "Whether the link comes from the agent's db_target only (no statement)")
          @JsonProperty("relation_only")
          boolean relationOnly,
      @Schema(
              description =
                  "Database-side calls of the linked queries per second over the range (calls"
                      + " divided by the range seconds)")
          @JsonProperty("calls_per_second")
          double callsPerSecond,
      @Schema(
              description =
                  "The application's transactions of every kind (HTTP, batch, message) per second"
                      + " over the range from the APM statistics; null when unknown (not among"
                      + " the 50 busiest callers, or no transaction in the range)")
          @JsonProperty("requests_per_second")
          @Nullable Double requestsPerSecond,
      @Schema(description = "Share of those transactions that failed, 0 to 1; null when unknown")
          @JsonProperty("error_rate")
          @Nullable Double errorRate,
      @Schema(description = "Average transaction time in milliseconds; null when unknown")
          @JsonProperty("avg_latency_ms")
          @Nullable Double avgLatencyMs,
      @Schema(description = "The application's latest deploy marker in the range, else null")
          @JsonProperty("last_deploy")
          @Nullable Deploy lastDeploy) {

    /** A deploy marker of a calling application. */
    @Schema(name = "DbmCallingServiceDeploy")
    public record Deploy(
        Instant ts,
        @Schema(description = "The version of the marker, null when it has none") @ArgosUntrusted
            @Nullable String version,
        @Schema(description = "The marker's title") @ArgosUntrusted @Nullable String title) {}
  }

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
