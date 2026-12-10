/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.proto.v1.ActiveTransaction;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.api.query.Source;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.session.AgentSession;
import io.argos.server.session.SessionRegistry;
import io.argos.server.storage.query.DictionaryNames;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Database Monitoring area's changes, analysis and recommendation reads and the P1 additions of
 * the database, query and sample details (docs/14 section 4.27, docs/26 sections 2.1.4 to 2.1.6 and
 * 2.2 to 2.5, ADR-0011 C-326). The fleet reads take the scope filter of {@link DbmFleetScope}
 * ({@code engine}, {@code tag}, {@code team}, {@code caller}, {@code cluster}, {@code db}); a
 * database the caller may not see is in no row, count or total (SEC-134), and a single-database
 * read of a hidden or unknown database is 404.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class DbmAnalysisController {

  /** Longest range of the changes list (docs/26 section 2.1.4). */
  static final Duration EVENT_RANGE = Duration.ofDays(30);

  /** Longest day of a day summary (a 25-hour day of a daylight saving change). */
  static final Duration DAY_RANGE = Duration.ofHours(25);

  /** Longest period of a comparison. */
  static final Duration COMPARE_RANGE = Duration.ofDays(7);

  /** Longest range of the plan change history (plans are kept 30 days). */
  static final Duration PLAN_CHANGE_RANGE = Duration.ofDays(30);

  /** Longest range of the most-blocked snapshot. */
  static final Duration MOST_BLOCKED_RANGE = Duration.ofDays(1);

  /** Longest range of the activity reads (snapshots are kept 15 days). */
  static final Duration ACTIVITY_RANGE = Duration.ofDays(15);

  /** Signatures of the previous-period read at most. */
  static final int MAX_PREVIOUS_SIGNATURES = 200;

  /** Longest session id accepted. */
  static final int MAX_SESSION_ID = 128;

  private static final Set<String> STATES = Set.of("open", "resolved", "all");

  private static final Pattern TX_ID = Pattern.compile("[0-9]{1,20}");

  private final DbmAnalysisQueries queries;
  private final DbmFleetScope scope;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;
  private final ObjectProvider<SessionRegistry> sessions;
  private final ObjectProvider<DictionaryNames> names;
  private final AppAccessPolicy apps;
  private final Clock clock;

  public DbmAnalysisController(
      DbmAnalysisQueries queries,
      DbmFleetScope scope,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access,
      ObjectProvider<SessionRegistry> sessions,
      ObjectProvider<DictionaryNames> names,
      AppAccessPolicy apps,
      Clock clock) {
    this.queries = queries;
    this.scope = scope;
    this.registry = registry;
    this.access = access;
    this.sessions = sessions;
    this.names = names;
    this.apps = apps;
    this.clock = clock;
  }

  // --- fleet: changes, recommendations, analysis
  // ----------------------------------------------------------

  /** The changes and events of the databases of a scope. */
  @GetMapping("/api/v1/databases/dbm/fleet/events")
  @Operation(
      operationId = "dbm_fleet_events_list",
      summary = "Changes and events across databases",
      description =
          "In [from, to) (at most 30 days), latest first, for the visible monitored databases of"
              + " the scope (engine, tag, team, caller, cluster, db; at most 500 databases):"
              + " replication role changes, plan cost changes and RDS events (dbm_events), setting"
              + " changes, deadlocks, collection status changes (worst item per minute), deploys of"
              + " the calling applications the caller may see, and the alert transitions of"
              + " database metric groups. Severity: role change and RDS failover or failure"
              + " critical; plan cost change, deadlock, collection status turning critical or"
              + " unknown, a firing warn alert and RDS low storage, availability or recovery"
              + " warning; a firing critical alert critical; the rest info. type and severity"
              + " filter (comma-separated). data.density counts every filtered event per bucket"
              + " of data.step_s seconds; at most limit (default 500, at most 1,000) rows"
              + " (meta.truncated).")
  @ArgosLimits(rangeMax = "30d", rowsMax = DbmAnalysisQueries.MAX_EVENTS, timeoutS = 10)
  @ArgosSource({
    "dbm_deadlock",
    "metric_point_1m",
    "postgres:dbm_events",
    "postgres:dbm_settings_history",
    "postgres:events",
    "postgres:alert_events"
  })
  public ResponseEnvelope<DbmAnalysisViews.FleetEvents> fleetEvents(
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @Parameter(
              description =
                  "Event types (comma-separated): "
                      + "role_change, plan_cost_change,"
                      + " aws_event, setting_change, deadlock, collection_status, deploy, alert")
          @RequestParam(value = "type", required = false)
          String type,
      @Parameter(description = "Severities (comma-separated): critical, warning, info")
          @RequestParam(value = "severity", required = false)
          String severity,
      @RequestParam(value = "limit", required = false) Integer limit,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, EVENT_RANGE);
    Set<String> types = values("type", type, DbmAnalysisQueries.EVENT_TYPES);
    Set<String> severities = values("severity", severity, DbmAnalysisQueries.SEVERITIES);
    int n = QueryLimits.limit("limit", limit, 500, DbmAnalysisQueries.MAX_EVENTS);
    ArgosPrincipal p = principal();
    DbmFleetScope.Resolved r =
        scope.resolve(p, scope.filter(engine, tag, team, caller, cluster, db));
    DbmAnalysisViews.FleetEvents data = queries.events(r, f, t, types, severities, n, p);
    return ResponseEnvelope.builder(data)
        .range(f, t)
        .source(Source.RAW)
        .truncated(data.items().size() < data.total())
        .build();
  }

  /** The stored recommendations of the databases of a scope. */
  @GetMapping("/api/v1/databases/dbm/fleet/recommendations")
  @Operation(
      operationId = "dbm_fleet_recommendations_list",
      summary = "Recommendations across databases",
      description =
          "The recommendations the 5-minute monitor stored (docs/26 section 2.6) for the visible"
              + " monitored databases of the scope: kind, severity, target, evidence (detail),"
              + " first seen, last seen and state (open; resolved, kept 90 days). Incident-related"
              + " kinds (long_running, high_impact_blocker, disk_queue_depth, low_storage) first,"
              + " then by severity and last seen. kind and severity filter (comma-separated); state"
              + " open (default), resolved or all; at most limit (default 500, at most 1,000) rows"
              + " (meta.truncated). data.open_by_kind counts the scope's open recommendations.")
  @ArgosLimits(rowsMax = DbmAnalysisQueries.MAX_RECOMMENDATIONS, timeoutS = 10)
  @ArgosSource({"postgres:dbm_recommendations", "postgres:dbm_query_text"})
  public ResponseEnvelope<DbmAnalysisViews.FleetRecommendations> fleetRecommendations(
      @Parameter(description = "Kinds (comma-separated)")
          @RequestParam(value = "kind", required = false)
          String kind,
      @Parameter(description = "Severities (comma-separated): critical, warning, info")
          @RequestParam(value = "severity", required = false)
          String severity,
      @Parameter(description = "open (default), resolved or all")
          @RequestParam(value = "state", required = false)
          String state,
      @RequestParam(value = "limit", required = false) Integer limit,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db) {
    Set<String> kinds = values("kind", kind, DbmRecommendationMonitor.KINDS);
    Set<String> severities = values("severity", severity, DbmAnalysisQueries.SEVERITIES);
    String st = state(state);
    int n = QueryLimits.limit("limit", limit, 500, DbmAnalysisQueries.MAX_RECOMMENDATIONS);
    ArgosPrincipal p = principal();
    DbmFleetScope.Resolved r =
        scope.resolve(p, scope.filter(engine, tag, team, caller, cluster, db));
    Boolean open = "all".equals(st) ? null : "open".equals(st);
    DbmAnalysisViews.FleetRecommendations data =
        queries.recommendations(r, kinds, severities, open, n + 1);
    boolean truncated = data.items().size() > n;
    if (truncated) {
      data =
          new DbmAnalysisViews.FleetRecommendations(
              List.copyOf(data.items().subList(0, n)),
              data.openByKind(),
              data.evaluated(),
              data.unevaluated(),
              data.databases(),
              data.scopeTruncated());
    }
    return ResponseEnvelope.builder(data).truncated(truncated).build();
  }

  /** A day summary of up to ten databases. */
  @GetMapping("/api/v1/databases/dbm/fleet/analysis/day")
  @Operation(
      operationId = "dbm_fleet_analysis_day",
      summary = "Day summary of databases",
      description =
          "Per hour of [from, to) (at most 25 hours) for the first 10 visible monitored databases"
              + " of the scope (data.scope_truncated when more matched): average active sessions per"
              + " wait group and blocked sessions (snapshots, kept 15 days;"
              + " data.activity_retention_exceeded when part of the day is older), database time"
              + " and calls (statistics), and the busiest hour (data.peak).")
  @ArgosLimits(rangeMax = "25h", rowsMax = 250, timeoutS = 10)
  @ArgosSource({"dbm_activity", "dbm_query_stat_1m", "dbm_query_stat_1h"})
  public ResponseEnvelope<DbmAnalysisViews.DaySummary> day(
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db,
      HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, DAY_RANGE);
    ArgosPrincipal p = principal();
    DbmFleetScope.Resolved r =
        scope.resolve(p, scope.filter(engine, tag, team, caller, cluster, db));
    DbmAnalysisViews.DaySummary data = queries.day(r, f, t, request);
    return ResponseEnvelope.builder(data)
        .range(f, t)
        .retentionExceeded(data.activityRetentionExceeded())
        .build();
  }

  /** The comparison of two periods. */
  @GetMapping("/api/v1/databases/dbm/fleet/analysis/compare")
  @Operation(
      operationId = "dbm_fleet_analysis_compare",
      summary = "Compare two periods of databases",
      description =
          "[from, to) against [base_from, base_to) (each at most 7 days; the default base is the"
              + " same range a week earlier) for the first 10 visible monitored databases of the"
              + " scope: load per wait group and database time per database, the top 50 queries by"
              + " database time of either period per database (new, gone, up, down, same; rank and"
              + " ratios of database time, average latency and calls), and the calls of every"
              + " calling application the caller may see.")
  @ArgosLimits(rangeMax = "7d", rowsMax = 1_000, timeoutS = 10)
  @ArgosSource({
    "dbm_activity",
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "postgres:dbm_query_text",
    "postgres:dbm_apm_links"
  })
  public ResponseEnvelope<DbmAnalysisViews.Compare> compare(
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "base_from", required = false) String baseFrom,
      @RequestParam(value = "base_to", required = false) String baseTo,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db,
      HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, COMPARE_RANGE);
    Instant bf = QueryLimits.optionalTime("base_from", baseFrom);
    Instant bt = QueryLimits.optionalTime("base_to", baseTo);
    if (bf == null && bt == null) {
      bf = f.minus(Duration.ofDays(7));
      bt = t.minus(Duration.ofDays(7));
    } else if (bf == null || bt == null) {
      throw new ApiException(ErrorCode.RANGE_INVALID)
          .detail(bf == null ? "base_from" : "base_to", "missing");
    }
    QueryLimits.range(bf, bt, COMPARE_RANGE);
    ArgosPrincipal p = principal();
    DbmFleetScope.Resolved r =
        scope.resolve(p, scope.filter(engine, tag, team, caller, cluster, db));
    DbmAnalysisViews.Compare data = queries.compare(r, f, t, bf, bt, request, p);
    return ResponseEnvelope.builder(data)
        .range(f, t)
        .retentionExceeded(data.activityRetentionExceeded())
        .build();
  }

  /** The plan changes of the databases of a scope. */
  @GetMapping("/api/v1/databases/dbm/fleet/analysis/plan-changes")
  @Operation(
      operationId = "dbm_fleet_plan_changes",
      summary = "Plan change history across databases",
      description =
          "The queries of the visible monitored databases of the scope that began a new plan in"
              + " [from, to) (at most 30 days; plans are kept 30 days) after another plan of the"
              + " same query (looked for up to 7 days before from): the latest change per query,"
              + " latest first, with the plans' cost and row estimates and the calls, rows and"
              + " average latency of the 24 hours before and after the change. At most limit"
              + " (default 200, at most 500) rows (meta.truncated).")
  @ArgosLimits(rangeMax = "30d", rowsMax = DbmAnalysisQueries.MAX_PLAN_CHANGES, timeoutS = 10)
  @ArgosSource({"dbm_plan_sample", "dbm_query_stat_1m", "postgres:dbm_query_text"})
  public ResponseEnvelope<DbmAnalysisViews.PlanChanges> planChanges(
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "limit", required = false) Integer limit,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, PLAN_CHANGE_RANGE);
    int n = QueryLimits.limit("limit", limit, 200, DbmAnalysisQueries.MAX_PLAN_CHANGES);
    ArgosPrincipal p = principal();
    DbmFleetScope.Resolved r =
        scope.resolve(p, scope.filter(engine, tag, team, caller, cluster, db));
    DbmAnalysisViews.PlanChanges data = queries.planChanges(r, f, t, n + 1);
    boolean truncated = data.items().size() > n;
    if (truncated) {
      data =
          new DbmAnalysisViews.PlanChanges(
              List.copyOf(data.items().subList(0, n)), data.databases(), data.scopeTruncated());
    }
    return ResponseEnvelope.builder(data)
        .range(f, t)
        .source(Source.RAW)
        .truncated(truncated)
        .build();
  }

  // --- one database
  // ------------------------------------------------------------------------------------

  /** The recommendations of a database (moved here from {@link DbmController}, C-326). */
  @GetMapping("/api/v1/databases/{entityId}/dbm/recommendations")
  @Operation(
      operationId = "dbm_recommendations_list",
      summary = "Recommendations for a database",
      description =
          "Findings of the last 24 h: long-running queries, high-impact blockers, queries reading"
              + " many rows, queries without a usable index, temporary spills, regressions against"
              + " the 7 days before, unused or duplicate indexes (last index snapshot), the"
              + " optimizer's missing index suggestions (SQL Server, last index snapshot) and"
              + " missing indexes from sequential scans with a selective filter on large tables"
              + " (PostgreSQL plans of the last 24 h and table statistics, detail.source"
              + " seq_scan); for RDS with CloudWatch collection a sustained disk queue"
              + " (disk_queue_depth) and low free storage (low_storage) from the last hour"
              + " (detail.source cloudwatch). Each open finding carries the first_seen and"
              + " last_seen the 5-minute monitor stored (null until it stores it); state=resolved"
              + " lists the stored recommendations no longer found (kept 90 days, resolved_at),"
              + " state=all both (docs/26 section 2.6).")
  @ArgosLimits(rangeMax = "8d", rowsMax = 500, timeoutS = 10)
  @ArgosSource({
    "metric_point",
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "dbm_activity",
    "dbm_plan",
    "postgres:dbm_indexes",
    "postgres:dbm_missing_indexes",
    "postgres:dbm_table_stats",
    "postgres:dbm_query_text",
    "postgres:dbm_recommendations"
  })
  public Envelope<List<DbmViews.Recommendation>> recommendations(
      @PathVariable("entityId") String entityId,
      @Parameter(description = "open (default), resolved or all")
          @RequestParam(value = "state", required = false)
          String state,
      HttpServletRequest request) {
    long entity = database(entityId);
    String st = state(state);
    List<DbmViews.Recommendation> rows =
        queries.detailRecommendations(entity, clock.instant(), request, st);
    boolean truncated = rows.size() > 500;
    return Envelope.of(truncated ? List.copyOf(rows.subList(0, 500)) : rows, truncated);
  }

  /** The snapshot of a range with the most blocked sessions. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/activity/most-blocked")
  @Operation(
      operationId = "dbm_activity_most_blocked",
      summary = "The most blocked snapshot of a range",
      description =
          "The activity snapshot of [from, to) (at most 1 day) with the most blocked sessions, the"
              + " latest of equals (a range without blocking gives its latest snapshot); null when"
              + " the range has none. Snapshots are kept 15 days (data.retention_exceeded).")
  @ArgosLimits(rangeMax = "1d", rowsMax = 1, timeoutS = 10)
  @ArgosSource({"dbm_activity"})
  public ResponseEnvelope<DbmAnalysisViews.MostBlocked> mostBlocked(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, MOST_BLOCKED_RANGE);
    DbmAnalysisViews.MostBlocked data = queries.mostBlocked(entity, f, t);
    return ResponseEnvelope.builder(data)
        .range(f, t)
        .source(Source.RAW)
        .retentionExceeded(data.retentionExceeded())
        .build();
  }

  /** The previous period of the same length for a query list. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/queries/previous")
  @Operation(
      operationId = "dbm_queries_previous",
      summary = "Previous period of a database's queries",
      description =
          "For [from, to) the period of the same length just before it: the database's total"
              + " database time and calls, and for each given signature (at most 200) its calls,"
              + " database time, average latency and rows (a query without statistics there is"
              + " left out). The queries tab derives the change of share and latency from it.")
  @ArgosLimits(rangeMax = "366d", rowsMax = MAX_PREVIOUS_SIGNATURES, timeoutS = 10)
  @ArgosSource({"dbm_query_stat", "dbm_query_stat_1m", "dbm_query_stat_1h"})
  public ResponseEnvelope<DbmAnalysisViews.PreviousPeriod> previous(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @Parameter(description = "Query signatures (16 hexadecimal digits, comma-separated)")
          @RequestParam(value = "signature", required = false)
          List<String> signature,
      HttpServletRequest request) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.SERIES_RANGE_MAX);
    Set<Long> sigs = new LinkedHashSet<>();
    for (String raw : QueryLimits.array("signature", signature, MAX_PREVIOUS_SIGNATURES)) {
      for (String part : raw.split(",", -1)) {
        if (!part.isBlank()) {
          sigs.add(signature("signature", part));
        }
      }
    }
    if (sigs.size() > MAX_PREVIOUS_SIGNATURES) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("signature", "too_many_values");
    }
    DbmAnalysisViews.PreviousPeriod data = queries.previous(entity, f, t, sigs, request);
    return ResponseEnvelope.builder(data).range(data.from(), data.to()).build();
  }

  /** The blocking history of one query. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/queries/{signature}/blocking")
  @Operation(
      operationId = "dbm_query_blocking",
      summary = "Blocking history of a query",
      description =
          "The activity samples of [from, to) (at most 15 days) in which the query waited for"
              + " another session (blocked) or held others waiting (blocking): counts, longest"
              + " wait, the queries on the other side (at most 50) and the samples (latest first,"
              + " at most 200).")
  @ArgosLimits(rangeMax = "15d", rowsMax = 200, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text"})
  public ResponseEnvelope<DbmAnalysisViews.QueryBlocking> queryBlocking(
      @PathVariable("entityId") String entityId,
      @PathVariable("signature") String signature,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to) {
    long entity = database(entityId);
    long sig = signature("signature", signature);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, ACTIVITY_RANGE);
    DbmAnalysisViews.QueryBlocking data = queries.queryBlocking(entity, sig, f, t);
    return ResponseEnvelope.builder(data)
        .range(f, t)
        .source(Source.RAW)
        .truncated(data.episodes().size() >= DbmAnalysisQueries.MAX_EPISODES)
        .retentionExceeded(data.retentionExceeded())
        .build();
  }

  /** The same session around a sample. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/sessions/{sessionId}/around")
  @Operation(
      operationId = "dbm_session_around",
      summary = "A database session around a time",
      description =
          "The session's rows in the activity snapshots of [at - 1 min, at + 1 min] (oldest"
              + " first), and in the snapshot at or before at the sessions it waits for (nearest"
              + " first, up to the root blocker) and the sessions waiting for it (directly or"
              + " not, with the depth). Snapshots are kept 15 days.")
  @ArgosLimits(rangeMax = "2m", rowsMax = 500, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text"})
  public ResponseEnvelope<DbmAnalysisViews.SessionAround> sessionAround(
      @PathVariable("entityId") String entityId,
      @PathVariable("sessionId") String sessionId,
      @RequestParam(value = "at", required = false) String at) {
    long entity = database(entityId);
    if (sessionId == null
        || sessionId.isBlank()
        || sessionId.length() > MAX_SESSION_ID
        || sessionId.chars().anyMatch(Character::isISOControl)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("sessionId", "invalid");
    }
    Instant a = QueryLimits.time("at", at);
    DbmAnalysisViews.SessionAround data = queries.sessionAround(entity, sessionId, a, principal());
    return ResponseEnvelope.builder(data)
        .range(a.minus(DbmAnalysisQueries.AROUND), a.plus(DbmAnalysisQueries.AROUND))
        .source(Source.RAW)
        .retentionExceeded(data.retentionExceeded())
        .build();
  }

  /** The connection pools and JDBC issues of the applications calling a database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/services/jdbc")
  @Operation(
      operationId = "dbm_services_jdbc",
      summary = "Connection pools of the calling applications",
      description =
          "For each application calling the database that the caller may see: its connection"
              + " pools in [from, to) (at most 90 days; the agent's minute rollup: reporting"
              + " instances, average and peak active, average idle, maximum, peak usage, peak"
              + " waiting threads, waits) and its JDBC resource issues (C-310) of the newest 7"
              + " days of the range (data[].issues.from). The agent does not tell which database a"
              + " pool connects to: every pool of the application is listed.")
  @ArgosLimits(rangeMax = "90d", rowsMax = 2_000, timeoutS = 10)
  @ArgosSource({"metric_1m", "xlog", "postgres:dbm_apm_links"})
  public ResponseEnvelope<List<DbmAnalysisViews.CallingJdbc>> servicesJdbc(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, Duration.ofDays(90));
    List<DbmAnalysisViews.CallingJdbc> data = queries.callingJdbc(entity, f, t, principal());
    return ResponseEnvelope.builder(data).range(f, t).build();
  }

  // --- APM to DB
  // ---------------------------------------------------------------------------------------

  /** The database sessions of a running transaction in SQL. */
  @GetMapping("/api/v1/apps/{appId}/active/{txId}/db-sessions")
  @Operation(
      operationId = "active_db_sessions",
      summary = "Database sessions of a running transaction",
      description =
          "For a running transaction in SQL (or fetch): the database it runs on (its JDBC target,"
              + " else the database its statement links to; a database the caller may not see is"
              + " reported as no_database) and the sessions of that database's latest activity"
              + " snapshot (at most 60 s old) whose program or application name is the"
              + " application's name or whose statement is the one linked to the transaction's SQL,"
              + " best match first (at most 20). 404 when the transaction is not running.")
  @ArgosLimits(rowsMax = DbmAnalysisQueries.MAX_MATCHED, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_apm_links", "postgres:dbm_query_text"})
  public Envelope<DbmAnalysisViews.ActiveDbSessions> activeDbSessions(
      @PathVariable("appId") int appId,
      @PathVariable("txId") String txId,
      @Parameter(description = "The instance that runs it (required)", required = true)
          @RequestParam(value = "instance")
          int instance) {
    ArgosPrincipal p = principal();
    apps.check(p, appId);
    if (txId == null || !TX_ID.matcher(txId).matches()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("txId", "invalid_format");
    }
    long id;
    try {
      id = Long.parseUnsignedLong(txId);
    } catch (NumberFormatException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("txId", "invalid_format");
    }
    SessionRegistry registered = sessions.getIfAvailable();
    DictionaryNames dictionary = names.getIfAvailable();
    AgentSession session =
        registered == null
            ? null
            : registered.find(instance).filter(s -> s.appId() == appId).orElse(null);
    if (session == null || dictionary == null) {
      throw new ApiException(ErrorCode.NOT_FOUND).detail("instance", "no_session");
    }
    AgentSession.ActiveSnapshot latest = session.latestSnapshot();
    ActiveTransaction found = null;
    if (latest != null) {
      for (ActiveTransaction t : latest.snapshot().getItemsList()) {
        if (t.getTxId() == id) {
          found = t;
          break;
        }
      }
    }
    if (found == null) {
      throw new ApiException(ErrorCode.NOT_FOUND).detail("txId", "not_active");
    }
    return Envelope.of(queries.activeDbSessions(session, found, dictionary, p));
  }

  // --- helpers
  // ----------------------------------------------------------------------------------------

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  /** A visible DATABASE entity, else 404 (a hidden one is an unknown one, SEC-134). */
  private long database(String entityId) {
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    ArgosPrincipal p = principal();
    EntityRegistry r = registry.getIfAvailable();
    EntityAccess a = access.getIfAvailable();
    Optional<EntityView> entity = r == null ? Optional.empty() : r.find(id);
    if (entity.isEmpty() || entity.get().kind() != EntityKind.DATABASE) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    boolean ok = a == null ? p.hasRole(Role.ADMIN) : a.canSee(p, id);
    if (!ok) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return id;
  }

  private static long signature(String field, @Nullable String value) {
    try {
      return SqlSignatures.parse(value == null ? "" : value.strip());
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid");
    }
  }

  private static String state(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return "open";
    }
    String s = value.strip().toLowerCase(Locale.ROOT);
    if (!STATES.contains(s)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("state", "unsupported_value");
    }
    return s;
  }

  /** A comma-separated list of allowed values (empty: no filter). */
  static Set<String> values(String field, @Nullable String raw, List<String> allowed) {
    Set<String> out = new LinkedHashSet<>();
    if (raw == null || raw.isBlank()) {
      return out;
    }
    String[] parts = raw.split(",", -1);
    if (parts.length > allowed.size()) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail(field, "too_many_values");
    }
    for (String p : parts) {
      String v = p.strip().toLowerCase(Locale.ROOT);
      if (!allowed.contains(v)) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail(field, "unsupported_value");
      }
      out.add(v);
    }
    return out;
  }
}
