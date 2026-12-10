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
 * The response bodies of the Database Monitoring area's change, analysis and recommendation reads
 * (docs/26 sections 2.1.4 to 2.1.6, 2.2 to 2.4, ADR-0011 C-326; {@link DbmAnalysisController}).
 * Collected names (databases, settings, sessions, applications) are untrusted text.
 */
public final class DbmAnalysisViews {

  private DbmAnalysisViews() {}

  /** A database of a fleet response. */
  @Schema(name = "DbmFleetDatabase")
  public record Database(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted String name,
      @Schema(allowableValues = {"postgresql", "mysql", "sqlserver", "oracle", "other"})
          String engine) {}

  // --- changes and events (2.1.4)
  // ------------------------------------------------------------------------

  /** One change or event of a database. */
  @Schema(name = "DbmFleetEvent")
  public record FleetEvent(
      @Schema(description = "Stable id: the source and the source's key") String id,
      Instant ts,
      @Schema(
              allowableValues = {
                "role_change",
                "plan_cost_change",
                "aws_event",
                "setting_change",
                "deadlock",
                "collection_status",
                "deploy",
                "alert"
              })
          String type,
      @Schema(allowableValues = {"info", "warning", "critical"}) String severity,
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted @JsonProperty("entity_name") String entityName,
      String engine,
      @Schema(description = "The query of a plan cost change") @Nullable String signature,
      @JsonProperty("plan_signature") @Nullable String planSignature,
      @JsonProperty("previous_plan_signature") @Nullable String previousPlanSignature,
      @JsonProperty("cost_ratio") @Nullable Double costRatio,
      @Schema(description = "Replication role before a role change, or collection status before")
          @JsonProperty("from_state")
          @Nullable String fromState,
      @Schema(description = "Replication role after, collection status after, alert state")
          @JsonProperty("to_state")
          @Nullable String toState,
      @Schema(description = "The setting of a setting change") @ArgosUntrusted
          @Nullable String setting,
      @ArgosUntrusted @JsonProperty("old_value") @Nullable String oldValue,
      @ArgosUntrusted @JsonProperty("new_value") @Nullable String newValue,
      @ArgosUntrusted @JsonProperty("deadlock_id") @Nullable String deadlockId,
      @Schema(description = "The RDS event category") @ArgosUntrusted @Nullable String category,
      @Schema(description = "The RDS event message, the deploy title") @ArgosUntrusted
          @Nullable String text,
      @JsonProperty("app_id") @Nullable Integer appId,
      @ArgosUntrusted @JsonProperty("app_name") @Nullable String appName,
      @ArgosUntrusted @Nullable String version,
      @JsonProperty("rule_id") @Nullable String ruleId,
      @ArgosUntrusted @JsonProperty("rule_name") @Nullable String ruleName) {}

  /** The events of a minute bucket of the density band. */
  @Schema(name = "DbmFleetEventBucket")
  public record Bucket(Instant ts, int total, int critical, int warning, int info) {}

  /** The changes and events of the databases of a scope. */
  @Schema(name = "DbmFleetEvents")
  public record FleetEvents(
      List<FleetEvent> items,
      @Schema(description = "Bucket width of the density band in seconds (60 or more)")
          @JsonProperty("step_s")
          long stepSeconds,
      @Schema(description = "The density band: every event of the range per bucket (non-empty)")
          List<Bucket> density,
      @Schema(description = "Events of the range before the row limit (each source capped)")
          int total,
      int databases,
      @Schema(description = "More than 500 databases matched; the first 500 by name were read")
          @JsonProperty("scope_truncated")
          boolean scopeTruncated) {}

  // --- recommendations (2.1.6)
  // --------------------------------------------------------------------------

  /** One stored recommendation of a database. */
  @Schema(name = "DbmFleetRecommendation")
  public record FleetRecommendation(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted @JsonProperty("entity_name") String entityName,
      String engine,
      String kind,
      @Schema(allowableValues = {"info", "warning", "critical"}) String severity,
      @ArgosUntrusted @Nullable String database,
      @ArgosUntrusted @Nullable String schema,
      @ArgosUntrusted @Nullable String table,
      @ArgosUntrusted @Nullable String index,
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      @ArgosUntrusted Map<String, Object> detail,
      @JsonProperty("first_seen") Instant firstSeen,
      @JsonProperty("last_seen") Instant lastSeen,
      @Schema(allowableValues = {"open", "resolved"}) String state,
      @JsonProperty("resolved_at") @Nullable Instant resolvedAt,
      @Schema(
              description =
                  "An incident-related kind (long_running, high_impact_blocker, disk_queue_depth,"
                      + " low_storage): listed first")
          @JsonProperty("incident_related")
          boolean incidentRelated) {}

  /** The stored recommendations of the databases of a scope. */
  @Schema(name = "DbmFleetRecommendations")
  public record FleetRecommendations(
      List<FleetRecommendation> items,
      @Schema(description = "Open recommendations of the scope per kind (before the filters)")
          @JsonProperty("open_by_kind")
          Map<String, Long> openByKind,
      @Schema(description = "Databases of the scope the monitor has evaluated") int evaluated,
      @Schema(description = "Databases of the scope not evaluated yet (new, or no statistics)")
          int unevaluated,
      int databases,
      @JsonProperty("scope_truncated") boolean scopeTruncated) {}

  // --- analysis (2.1.5)
  // ---------------------------------------------------------------------------------

  /** The hours of one database of a day summary. */
  @Schema(name = "DbmDayDatabase")
  public record DayDatabase(
      @JsonProperty("entity_id") String entityId,
      @Schema(
              description =
                  "Average active sessions per wait group (cpu, io, lock, commit_log, network,"
                      + " other) per hour; null: no snapshot in that hour")
          Map<String, List<@Nullable Double>> load,
      @Schema(description = "Average blocked sessions per hour; null: no snapshot")
          List<@Nullable Double> blocked,
      @Schema(description = "Database time (ms) of every statement per hour; null: none")
          @JsonProperty("db_time_ms")
          List<@Nullable Double> dbTimeMs,
      List<@Nullable Long> calls) {}

  /** The busiest hour of a day summary. */
  @Schema(name = "DbmDayPeak")
  public record DayPeak(@JsonProperty("entity_id") String entityId, Instant ts, double load) {}

  /** A day summary of one to ten databases. */
  @Schema(name = "DbmDaySummary")
  public record DaySummary(
      List<Database> databases,
      @Schema(description = "The start of each hour") List<Instant> hours,
      List<DayDatabase> series,
      @Schema(description = "The hour with the highest load (active sessions) of any database")
          @Nullable DayPeak peak,
      @Schema(
              description =
                  "Part of the day is older than the snapshots (15 days): load and blocked are"
                      + " null there, database time comes from the statistics")
          @JsonProperty("activity_retention_exceeded")
          boolean activityRetentionExceeded,
      @JsonProperty("scope_truncated") boolean scopeTruncated) {}

  /** The snapshot of a range with the most blocked sessions. */
  @Schema(name = "DbmMostBlocked")
  public record MostBlocked(
      DbmViews.@Nullable Snapshot snapshot,
      @Schema(description = "The range is older than the snapshots (15 days)")
          @JsonProperty("retention_exceeded")
          boolean retentionExceeded) {}

  /** The statistics of a query in one period. */
  @Schema(name = "DbmPeriodQuery")
  public record Period(
      @Schema(description = "1-based rank by database time in the period") int rank,
      long calls,
      @JsonProperty("total_time_ms") double totalTimeMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      long rows) {}

  /** A query of the period comparison. */
  @Schema(name = "DbmQueryChange")
  public record QueryChange(
      @JsonProperty("entity_id") String entityId,
      String signature,
      @ArgosUntrusted @Nullable String text,
      @Nullable Period current,
      @Nullable Period base,
      @Schema(allowableValues = {"new", "gone", "up", "down", "same"}) String change,
      @Schema(description = "base rank - current rank (positive: moved up)")
          @JsonProperty("rank_delta")
          @Nullable Integer rankDelta,
      @JsonProperty("total_time_ratio") @Nullable Double totalTimeRatio,
      @JsonProperty("avg_ratio") @Nullable Double avgRatio,
      @JsonProperty("calls_ratio") @Nullable Double callsRatio) {}

  /** The load of a database in both periods. */
  @Schema(name = "DbmLoadChange")
  public record LoadChange(
      @JsonProperty("entity_id") String entityId,
      @Schema(description = "Average active sessions per wait group; null: no snapshot")
          @Nullable Map<String, Double> current,
      @Nullable Map<String, Double> base,
      @JsonProperty("current_db_time_ms") double currentDbTimeMs,
      @JsonProperty("base_db_time_ms") double baseDbTimeMs,
      @JsonProperty("current_calls") long currentCalls,
      @JsonProperty("base_calls") long baseCalls) {}

  /** A calling application in both periods. */
  @Schema(name = "DbmAppChange")
  public record AppChange(
      @JsonProperty("app_id") int appId,
      @ArgosUntrusted @JsonProperty("app_name") @Nullable String appName,
      @JsonProperty("current_calls") long currentCalls,
      @JsonProperty("base_calls") long baseCalls,
      @JsonProperty("calls_ratio") @Nullable Double callsRatio) {}

  /** The comparison of two periods. */
  @Schema(name = "DbmPeriodCompare")
  public record Compare(
      List<Database> databases,
      @JsonProperty("base_from") Instant baseFrom,
      @JsonProperty("base_to") Instant baseTo,
      List<LoadChange> load,
      @Schema(description = "Top queries of either period, by database time of the current one")
          List<QueryChange> queries,
      List<AppChange> apps,
      @JsonProperty("activity_retention_exceeded") boolean activityRetentionExceeded,
      @JsonProperty("scope_truncated") boolean scopeTruncated) {}

  /** One side of a plan change. */
  @Schema(name = "DbmFleetPlanSide")
  public record PlanSide(
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      long calls,
      long rows,
      @Nullable Double cost,
      @JsonProperty("estimated_rows") @Nullable Double estimatedRows) {}

  /** A query whose plan changed. */
  @Schema(name = "DbmFleetPlanChange")
  public record PlanChange(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted @JsonProperty("entity_name") String entityName,
      String engine,
      String signature,
      @ArgosUntrusted @Nullable String text,
      @JsonProperty("changed_at") Instant changedAt,
      @JsonProperty("plan_signature") String planSignature,
      @JsonProperty("previous_plan_signature") String previousPlanSignature,
      @Schema(description = "The 24 hours (at most) before the change") PlanSide before,
      @Schema(description = "The 24 hours (at most) after the change") PlanSide after,
      @JsonProperty("cost_ratio") @Nullable Double costRatio,
      @JsonProperty("avg_ratio") @Nullable Double avgRatio) {}

  /** The plan changes of the databases of a scope. */
  @Schema(name = "DbmFleetPlanChanges")
  public record PlanChanges(
      List<PlanChange> items,
      int databases,
      @JsonProperty("scope_truncated") boolean scopeTruncated) {}

  // --- database detail additions (2.2, 2.3)
  // ------------------------------------------------------------

  /** A query in the previous period of the same length. */
  @Schema(name = "DbmPreviousQuery")
  public record PreviousQuery(
      String signature,
      long calls,
      @JsonProperty("total_time_ms") double totalTimeMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      long rows) {}

  /** The previous period of a query list. */
  @Schema(name = "DbmPreviousPeriod")
  public record PreviousPeriod(
      Instant from,
      Instant to,
      @JsonProperty("total_time_ms") double totalTimeMs,
      long calls,
      List<PreviousQuery> queries) {}

  /** One side of a query's blocking history. */
  @Schema(name = "DbmBlockingSide")
  public record BlockingSide(
      @Schema(description = "Session samples on this side") long samples,
      @Schema(description = "Distinct minutes with a sample") long minutes,
      @Schema(description = "Longest wait (blocked) or statement time (blocking), ms")
          @JsonProperty("max_ms")
          @Nullable Long maxMs,
      @Schema(description = "Most sessions blocked by one sample (blocking side)")
          @JsonProperty("max_blocked")
          int maxBlocked,
      @JsonProperty("last_seen") @Nullable Instant lastSeen) {}

  /** A query on the other side of the blocking. */
  @Schema(name = "DbmBlockingCounterpart")
  public record Counterpart(
      @Nullable String signature,
      @ArgosUntrusted @Nullable String text,
      @Schema(
              description = "blocker: it blocked this query; blocked: this query blocked it",
              allowableValues = {"blocker", "blocked"})
          String role,
      long samples,
      @JsonProperty("last_seen") Instant lastSeen) {}

  /** One sample of the query blocked or blocking. */
  @Schema(name = "DbmBlockingEpisode")
  public record Episode(
      Instant ts,
      @Schema(allowableValues = {"blocked", "blocking"}) String role,
      @ArgosUntrusted @JsonProperty("session_id") String sessionId,
      @ArgosUntrusted @JsonProperty("other_sessions") List<String> otherSessions,
      @JsonProperty("other_signatures") List<String> otherSignatures,
      @JsonProperty("wait_ms") @Nullable Long waitMs,
      @ArgosUntrusted @JsonProperty("wait_event") @Nullable String waitEvent,
      @JsonProperty("blocking_count") int blockingCount) {}

  /** The blocking history of one query. */
  @Schema(name = "DbmQueryBlocking")
  public record QueryBlocking(
      BlockingSide blocked,
      BlockingSide blocking,
      List<Counterpart> counterparts,
      @Schema(description = "Latest first, at most 200") List<Episode> episodes,
      @JsonProperty("retention_exceeded") boolean retentionExceeded) {}

  /** A session blocked, directly or not, by the session of a sample. */
  @Schema(name = "DbmBlockedSession")
  public record BlockedSession(
      @Schema(description = "1: waits for the session itself; 2 and more: through others")
          int depth,
      DbmViews.Sample session) {}

  /** The same session around a sample, with its blockers and the sessions it blocks. */
  @Schema(name = "DbmSessionAround")
  public record SessionAround(
      @ArgosUntrusted @JsonProperty("session_id") String sessionId,
      Instant at,
      @Schema(description = "The snapshot at or before at (the blocker lists are of it)")
          @JsonProperty("snapshot_ts")
          @Nullable Instant snapshotTs,
      @Schema(
              description =
                  "The session in the snapshots of [at - 1 min, at + 1 min], oldest first")
          List<DbmViews.Sample> samples,
      @Schema(description = "The sessions it waits for, nearest first, up to the root blocker")
          List<DbmViews.Sample> blockers,
      @Schema(description = "The sessions waiting for it, directly (depth 1) or not")
          List<BlockedSession> blocked,
      @JsonProperty("retention_exceeded") boolean retentionExceeded) {}

  /** A connection pool of a calling application. */
  @Schema(name = "DbmJdbcPool")
  public record Pool(
      @ArgosUntrusted String pool,
      int instances,
      @JsonProperty("active_avg") @Nullable Double activeAvg,
      @JsonProperty("active_max") @Nullable Double activeMax,
      @JsonProperty("idle_avg") @Nullable Double idleAvg,
      @Nullable Double max,
      @Schema(description = "Peak active / pool maximum, 0 to 1") @JsonProperty("usage_max")
          @Nullable Double usageMax,
      @JsonProperty("waiting_max") @Nullable Double waitingMax,
      @JsonProperty("wait_count") double waitCount,
      @JsonProperty("wait_seconds") double waitSeconds) {}

  /** The JDBC resource issues of a calling application. */
  @Schema(name = "DbmJdbcIssues")
  public record Issues(
      long total,
      @Schema(description = "Transactions per issue kind (C-310)") @JsonProperty("by_kind")
          Map<String, Long> byKind,
      @Schema(description = "The issue range: the newest 7 days of the request range at most")
          Instant from,
      Instant to) {}

  /** The JDBC side of a calling application. */
  @Schema(name = "DbmCallingJdbc")
  public record CallingJdbc(
      @JsonProperty("app_id") int appId,
      @ArgosUntrusted @JsonProperty("app_name") @Nullable String appName,
      @Schema(
              description =
                  "The application's connection pools (every pool of the application: the agent"
                      + " does not tell which database a pool connects to)")
          List<Pool> pools,
      @Nullable Issues issues) {}

  // --- APM to DB (2.4)
  // ----------------------------------------------------------------------------------

  /** A database session that may run a running transaction's SQL. */
  @Schema(name = "DbmMatchedSession")
  public record MatchedSession(
      @Schema(
              description =
                  "both: the application name and the statement match; signature: the statement"
                      + " (linked to the transaction's SQL) matches; application: the program or"
                      + " application name is the application's name",
              allowableValues = {"both", "signature", "application"})
          String match,
      DbmViews.Sample session) {}

  /** The database sessions of a running transaction in SQL. */
  @Schema(name = "DbmActiveDbSessions")
  public record ActiveDbSessions(
      @Schema(
              allowableValues = {
                "ok",
                "not_sql",
                "no_database",
                "not_monitored",
                "no_snapshot",
                "no_match"
              })
          String status,
      @JsonProperty("entity_id") @Nullable String entityId,
      @ArgosUntrusted @JsonProperty("entity_name") @Nullable String entityName,
      @Nullable String engine,
      @JsonProperty("snapshot_ts") @Nullable Instant snapshotTs,
      @Schema(description = "The DBM signature linked to the transaction's SQL, when known")
          @Nullable String signature,
      @Schema(description = "Best match first, at most 20") List<MatchedSession> sessions) {}
}
