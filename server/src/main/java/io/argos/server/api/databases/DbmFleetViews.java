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
 * The response records of the Database Monitoring area screens that span several databases (docs/26
 * section 2.1, docs/14 section 4.27, ADR-0011 C-326) and of the plan changes tab of a database
 * (docs/26 section 2.2). Entity ids and signatures are unsigned decimal strings; names, statements,
 * users, applications and clients are collected data and render as text only (SEC-131, SEC-134).
 */
public final class DbmFleetViews {

  private DbmFleetViews() {}

  /** The status of one monitored database (the status band, the list's first column). */
  public static final List<String> STATUSES =
      List.of("critical", "warning", "ok", "collection_failed");

  /** {@code GET /databases/dbm/fleet/status}. */
  @Schema(name = "DbmFleetStatus")
  public record Status(
      @Schema(description = "Monitored databases in scope the caller may see (at most 500 counted)")
          int monitored,
      @Schema(
              description =
                  "Per status the number of monitored databases: critical and warning are the"
                      + " highest severity of their firing alerts; without one, collection_failed is a"
                      + " collection that stopped and warning a reduced collection")
          Map<String, Integer> statuses,
      @Schema(description = "Visible databases in scope that are not monitored") int unmonitored,
      @Schema(description = "More than 500 monitored databases matched; the rest are not counted")
          boolean truncated,
      @Schema(description = "The longest blocking now (newest snapshot within 60 s), or null")
          @JsonProperty("longest_blocking_seconds")
          @Nullable Double longestBlockingSeconds,
      @Schema(description = "The database of the longest blocking, or null")
          @JsonProperty("longest_blocking_entity_id")
          @Nullable String longestBlockingEntityId,
      @ArgosUntrusted @JsonProperty("longest_blocking_name") @Nullable String longestBlockingName,
      @Schema(description = "The changes of the last 24 hours (the recent change band)")
          Changes changes) {}

  /** The changes of the recent change band (docs/26 section 2.1.1). */
  @Schema(name = "DbmFleetChanges")
  public record Changes(
      Instant from,
      Instant to,
      @JsonProperty("role_changes") long roleChanges,
      @JsonProperty("plan_cost_changes") long planCostChanges,
      @JsonProperty("setting_changes") long settingChanges,
      @Schema(description = "Deadlocks the engines counted (db_deadlocks)") long deadlocks,
      @JsonProperty("cloud_events") long cloudEvents) {}

  /** One alert interval of a database ({@code FIRING} or {@code ACKED}). */
  @Schema(name = "DbmAlertBand")
  public record AlertBand(
      Instant from,
      @Schema(description = "The end, or null while it still fires") @Nullable Instant to,
      @Schema(allowableValues = {"warn", "critical"}) String severity,
      @JsonProperty("rule_id") String ruleId) {}

  /** One database of {@code GET /databases/dbm/fleet/load}. */
  @Schema(name = "DbmFleetLoadSeries")
  public record LoadSeries(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted String name,
      @Schema(allowableValues = {"postgresql", "mysql", "sqlserver", "oracle", "other"})
          String engine,
      @Schema(description = "Average active sessions over the range") @Nullable Double load,
      @Schema(description = "The largest bucket") @Nullable Double peak,
      @Schema(description = "Average active sessions per bucket (null: no sample)")
          List<@Nullable Double> values,
      @JsonProperty("alert_bands") List<AlertBand> alertBands) {}

  /** {@code GET /databases/dbm/fleet/load}. */
  @Schema(name = "DbmFleetLoad")
  public record Load(
      List<Instant> buckets,
      @JsonProperty("step_seconds") long stepSeconds,
      @Schema(description = "The most loaded databases, at most 10, most loaded first")
          List<LoadSeries> databases,
      @Schema(
              description =
                  "The load of those databases summed per wait group (cpu, io, lock, commit_log,"
                      + " network, other) per bucket")
          @JsonProperty("load_by_wait_group")
          Map<String, List<@Nullable Double>> loadByWaitGroup,
      @Schema(description = "Monitored databases in scope with load data") int ranked) {}

  /** One database of {@code GET /databases/dbm/fleet/live}. */
  @Schema(name = "DbmLiveDatabase")
  public record LiveDatabase(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted String name,
      @Schema(allowableValues = {"postgresql", "mysql", "sqlserver", "oracle", "other"})
          String engine,
      @Schema(description = "The snapshot shown (the newest at or before at), or null when none")
          @JsonProperty("snapshot_at")
          @Nullable Instant snapshotAt,
      @Schema(description = "Seconds between the snapshot and at, or null")
          @JsonProperty("gap_seconds")
          @Nullable Long gapSeconds,
      @Schema(description = "Sessions of the snapshot (every state)") int sessions,
      @Schema(description = "Active client sessions") int active,
      @Schema(
              description =
                  "Active client sessions by statement elapsed time: below the first threshold,"
                      + " below the second, below the third, the rest")
          List<Integer> buckets,
      @Schema(description = "Sessions waiting on a lock") @JsonProperty("lock_waits") int lockWaits,
      @JsonProperty("longest_running_seconds") @Nullable Double longestRunningSeconds,
      @JsonProperty("longest_wait_seconds") @Nullable Double longestWaitSeconds,
      @JsonProperty("idle_in_transaction") int idleInTransaction,
      @JsonProperty("idle_in_transaction_seconds") @Nullable Double idleInTransactionSeconds,
      @Schema(description = "The snapshot hit the collector's session limit") boolean truncated) {}

  /** One session of the area's live tables (a root blocker, a long statement, an idle one). */
  @Schema(name = "DbmLiveSession")
  public record LiveSession(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted @JsonProperty("entity_name") String entityName,
      @JsonProperty("snapshot_at") Instant snapshotAt,
      @ArgosUntrusted @JsonProperty("session_id") String sessionId,
      @ArgosUntrusted @Nullable String database,
      @ArgosUntrusted @Nullable String user,
      @ArgosUntrusted @Nullable String application,
      @ArgosUntrusted @Nullable String client,
      String state,
      @JsonProperty("wait_group") String waitGroup,
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      @JsonProperty("statement_seconds") @Nullable Double statementSeconds,
      @JsonProperty("transaction_seconds") @Nullable Double transactionSeconds,
      @Schema(description = "Root blockers: the sessions it blocks directly")
          @Nullable Integer blocked,
      @Schema(description = "Root blockers: the longest wait of a session it blocks")
          @JsonProperty("longest_wait_seconds")
          @Nullable Double longestWaitSeconds,
      @Schema(description = "The session waits on another's lock") boolean waiting) {}

  /** {@code GET /databases/dbm/fleet/live}. */
  @Schema(name = "DbmFleetLive")
  public record Live(
      @Schema(description = "The time asked for (now when absent)") Instant at,
      @Schema(description = "The elapsed thresholds of the buckets in milliseconds")
          @JsonProperty("thresholds_ms")
          List<Integer> thresholdsMs,
      @Schema(
              description =
                  "The operator's default thresholds (argos.ui.active-thresholds-ms, the APM"
                      + " active screen's)")
          @JsonProperty("default_thresholds_ms")
          List<Integer> defaultThresholdsMs,
      List<LiveDatabase> databases,
      @JsonProperty("root_blockers") List<LiveSession> rootBlockers,
      @JsonProperty("long_running") List<LiveSession> longRunning,
      @JsonProperty("idle_in_transaction") List<LiveSession> idleInTransaction,
      @Schema(description = "Seconds a statement runs before it is highlighted (30)")
          @JsonProperty("long_running_seconds")
          int longRunningSeconds) {}

  /** One row of {@code GET /databases/dbm/fleet/queries}. */
  @Schema(name = "DbmFleetQuery")
  public record QueryRow(
      @Schema(description = "The query signature; 0 on the other-queries row") String signature,
      @Schema(description = "The rows of every other query of the range") boolean other,
      @ArgosUntrusted @Nullable String text,
      @JsonProperty("text_truncated") boolean textTruncated,
      @Schema(description = "The database (split or grouped by database), else null")
          @JsonProperty("entity_id")
          @Nullable String entityId,
      @ArgosUntrusted @JsonProperty("entity_name") @Nullable String entityName,
      @Schema(allowableValues = {"postgresql", "mysql", "sqlserver", "oracle", "other"})
          @Nullable String engine,
      @ArgosUntrusted @Nullable String database,
      @ArgosUntrusted @Nullable String user,
      @Schema(description = "Databases this signature ran on in the range") int databases,
      @Schema(description = "One database the signature ran on (the row link when databases = 1)")
          @JsonProperty("first_entity_id")
          @Nullable String firstEntityId,
      long calls,
      @JsonProperty("calls_per_second") @Nullable Double callsPerSecond,
      @JsonProperty("total_time_ms") double totalTimeMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      long rows,
      @Schema(description = "Errors, null when no engine of the row counts them")
          @Nullable Long errors,
      @Schema(description = "This row's share of the time of every query of the scope, 0 to 1")
          @Nullable Double share) {}

  /** One group of the grouped view. */
  @Schema(name = "DbmFleetQueryGroup")
  public record QueryGroup(
      @Schema(description = "The group key: engine, db (entity id), database and user values")
          Map<String, String> key,
      @ArgosUntrusted @JsonProperty("entity_name") @Nullable String entityName,
      long calls,
      @JsonProperty("total_time_ms") double totalTimeMs,
      @Nullable Double share,
      @Schema(description = "The queries of the group, at most 5") List<QueryRow> queries,
      @Schema(description = "Queries of the group beyond the 5 shown") int more) {}

  /** {@code GET /databases/dbm/fleet/queries}. */
  @Schema(name = "DbmFleetQueries")
  public record Queries(
      @Schema(description = "The rows, at most limit, then the other-queries row when not empty")
          List<QueryRow> rows,
      @Schema(description = "The groups when group is given, at most 50, else empty")
          List<QueryGroup> groups,
      @JsonProperty("total_time_ms") double totalTimeMs,
      long calls,
      @Schema(description = "Distinct signatures of the range") long signatures,
      @Schema(description = "Monitored databases read") int databases) {}

  /** One plan of a plan change. */
  @Schema(name = "DbmPlanChangePlan")
  public record ChangePlan(
      @JsonProperty("plan_signature") String planSignature,
      @JsonProperty("first_seen") Instant firstSeen,
      @JsonProperty("last_seen") Instant lastSeen,
      long samples,
      @Nullable Double cost,
      @JsonProperty("estimated_rows") @Nullable Double estimatedRows) {}

  /** One query whose plan changed ({@code GET /databases/{entityId}/dbm/plan-changes}). */
  @Schema(name = "DbmPlanChange")
  public record PlanChange(
      String signature,
      @ArgosUntrusted @Nullable String text,
      @Schema(description = "When the new plan was first seen") @JsonProperty("changed_at")
          Instant changedAt,
      @JsonProperty("before_plan") ChangePlan beforePlan,
      @JsonProperty("after_plan") ChangePlan afterPlan,
      @Schema(description = "The plans of the query in the range, newest first, at most 10")
          List<ChangePlan> plans,
      @Schema(description = "After cost over before cost, or null") @JsonProperty("cost_ratio")
          @Nullable Double costRatio,
      @Schema(description = "Average latency in the window before the change")
          @JsonProperty("before_avg_ms")
          @Nullable Double beforeAvgMs,
      @Schema(description = "Average latency in the window after the change")
          @JsonProperty("after_avg_ms")
          @Nullable Double afterAvgMs,
      @JsonProperty("before_calls") long beforeCalls,
      @JsonProperty("after_calls") long afterCalls,
      @Schema(description = "After average latency over before, or null")
          @JsonProperty("latency_ratio")
          @Nullable Double latencyRatio,
      @Schema(description = "The window before and after the change, seconds")
          @JsonProperty("window_seconds")
          long windowSeconds,
      @Schema(description = "The plan cost change event of this change, or null")
          @JsonProperty("event_id")
          @Nullable String eventId) {}
}
