/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.api.query.Source;
import io.argos.server.api.query.SourcePlan;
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
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Database Monitoring (docs/14 section 4.27, docs/21 section 8, ADR-0011 C-306): viewer and above;
 * a database the caller may not see answers 404 like {@code GET /databases/{entityId}/monitoring}
 * (stage 1). Statistics read the source plan of the range (raw 15 days, 1-minute and 1-hour
 * rollups); activity, plans, deadlocks and procedures read their raw tables; settings, indexes,
 * texts and links come from PostgreSQL.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class DbmController {

  /** Databases of one summary call at most. */
  static final int MAX_SUMMARY_ENTITIES = 200;

  /** Range of the raw-only reads (activity, procedures). */
  static final Duration RAW_RANGE = Duration.ofDays(15);

  /** Range of the deadlock reads (their retention). */
  static final Duration DEADLOCK_RANGE = Duration.ofDays(30);

  /** Range of the setting history reads. */
  static final Duration HISTORY_RANGE = Duration.ofDays(400);

  /** Range of the sample reads. */
  static final Duration SAMPLE_RANGE = Duration.ofDays(1);

  /** Statement ids of one link call at most. */
  static final int MAX_SQL_IDS = 200;

  private static final Set<String> QUERY_SORTS =
      Set.of("total_time_ms", "calls", "avg_ms", "rows", "errors");

  private static final Set<String> PROCEDURE_SORTS = Set.of("total_time_ms", "calls", "avg_ms");

  private static final QueryLimits.Sort DEFAULT_SORT = new QueryLimits.Sort("total_time_ms", true);

  private final DbmQueries queries;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;
  private final AppAccessPolicy apps;
  private final Clock clock;

  public DbmController(
      DbmQueries queries,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access,
      AppAccessPolicy apps,
      Clock clock) {
    this.queries = queries;
    this.registry = registry;
    this.access = access;
    this.apps = apps;
    this.clock = clock;
  }

  // --- the database list
  // -----------------------------------------------------------------------------

  /** The DBM columns of the database list. */
  @GetMapping("/api/v1/databases/dbm/summary")
  @Operation(
      operationId = "dbm_summary",
      summary = "Database Monitoring columns of the database list",
      description =
          "Per visible DATABASE entity (at most 200; ids the caller may not see are left out): load"
              + " (average active sessions, by wait group, last 6 h of the range at most), average"
              + " latency and calls per second of the range, blocked session ratio, connections"
              + " (latest within 15 min of to), collection status and calling applications.")
  @ArgosLimits(rangeMax = "366d", rowsMax = MAX_SUMMARY_ENTITIES, timeoutS = 10)
  @ArgosSource({
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "dbm_activity",
    "metric_point",
    "postgres:dbm_apm_links"
  })
  public ResponseEnvelope<List<DbmViews.Summary>> summary(
      @Parameter(description = "DATABASE entity ids (unsigned decimals, comma-separated)")
          @RequestParam(value = "entity_ids", required = false)
          List<String> entityIds,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.SERIES_RANGE_MAX);
    List<String> ids = QueryLimits.array("entity_ids", entityIds, MAX_SUMMARY_ENTITIES);
    ArgosPrincipal principal = principal();
    Set<Long> visible = new LinkedHashSet<>();
    for (String id : ids) {
      long e;
      try {
        e = EntityIds.parse(id.strip());
      } catch (IllegalArgumentException ex) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entity_ids", "invalid");
      }
      if (visible(principal, e).isPresent()) {
        visible.add(e);
      }
    }
    SourcePlan plan = queries.plan(f, t, null, request);
    List<DbmViews.Summary> rows =
        queries.summary(new ArrayList<>(visible), plan, plan.from(), plan.to());
    return ResponseEnvelope.builder(rows).plan(plan).counts(rows.size(), rows.size()).build();
  }

  // --- overview and queries
  // ------------------------------------------------------------------------------

  /** The overview series of a database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/overview")
  @Operation(
      operationId = "dbm_overview",
      summary = "Database Monitoring overview series of a database",
      description =
          "Series on the plan's grid: load by wait group and blocked sessions (activity samples,"
              + " raw 15 days), calls, latency, rows and errors (query statistics), connections"
              + " used and maximum (db_connections_* metrics); range totals; stats_truncated when"
              + " the last statistics poll hit the collector's row limit.")
  @ArgosLimits(rangeMax = "366d", rowsMax = 720, timeoutS = 10)
  @ArgosSource({
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "dbm_activity",
    "metric_point",
    "metric_point_1m",
    "metric_point_1h"
  })
  public ResponseEnvelope<DbmViews.Overview> overview(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "step", required = false) String step,
      HttpServletRequest request) {
    long entity = database(entityId);
    SourcePlan plan = statPlan(from, to, step, request);
    return ResponseEnvelope.builder(queries.overview(entity, plan, request)).plan(plan).build();
  }

  /** The top queries of a database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/queries")
  @Operation(
      operationId = "dbm_queries_list",
      summary = "Top queries of a database",
      description =
          "Normalized statements (signature) with the sums of the range, sorted by total_time_ms,"
              + " calls, avg_ms, rows or errors (:asc or :desc), at most 200 rows plus the other"
              + " queries row (signature 0) last. Filters: database, user, search (text substring,"
              + " at most 1,000 matching statements), procedure (module name), group_by none or"
              + " a comma list of at most 3 distinct grouping keys (database, user; the keys the"
              + " statistics hold): one row per query and group with the grouping fields set."
              + " meta.truncated when more rows matched than the limit. The collapsible groups"
              + " themselves are GET .../dbm/query-groups.")
  @ArgosLimits(rangeMax = "366d", rowsMax = DbmQueries.MAX_QUERIES + 1, timeoutS = 10)
  @ArgosSource({
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "postgres:dbm_query_text",
    "postgres:dbm_apm_links"
  })
  public ResponseEnvelope<List<DbmViews.QueryRow>> queries(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "sort", required = false) String sort,
      @RequestParam(value = "limit", required = false) Integer limit,
      @RequestParam(value = "database", required = false) String database,
      @RequestParam(value = "user", required = false) String user,
      @RequestParam(value = "search", required = false) String search,
      @RequestParam(value = "procedure", required = false) String procedure,
      @Parameter(
              description =
                  "none (default) or a comma list of at most 3 distinct keys: database, user")
          @RequestParam(value = "group_by", required = false)
          String groupBy,
      HttpServletRequest request) {
    long entity = database(entityId);
    SourcePlan plan = statPlan(from, to, null, request);
    QueryLimits.Sort s = QueryLimits.sort(sort, QUERY_SORTS, DEFAULT_SORT);
    int n = QueryLimits.limit("limit", limit, 50, DbmQueries.MAX_QUERIES);
    Set<String> g = DbmQueryGroups.groupBy(groupBy, true);
    DbmQueries.Page<DbmViews.QueryRow> page =
        queries.queries(
            entity,
            plan,
            s.field(),
            s.descending(),
            n,
            QueryLimits.text("database", database),
            QueryLimits.text("user", user),
            QueryLimits.text("search", search),
            QueryLimits.text("procedure", procedure),
            g);
    return ResponseEnvelope.builder(page.items()).plan(plan).truncated(page.truncated()).build();
  }

  /** One query of a database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/queries/{signature}")
  @Operation(
      operationId = "dbm_query_get",
      summary = "One query of a database",
      description =
          "The masked text, range totals, series on the plan's grid (share = this query's part of"
              + " the database time), the split by database and user (at most 50), its plans (at"
              + " most 50, with the cost relative to the cheapest) and the application statements"
              + " linked to it that the caller may see. 404 when neither text nor statistics"
              + " exist.")
  @ArgosLimits(rangeMax = "366d", rowsMax = 720, timeoutS = 10)
  @ArgosSource({
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "dbm_plan_sample",
    "dbm_plan",
    "postgres:dbm_query_text",
    "postgres:dbm_apm_links"
  })
  public ResponseEnvelope<DbmViews.QueryDetail> query(
      @PathVariable("entityId") String entityId,
      @PathVariable("signature") String signature,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "step", required = false) String step,
      HttpServletRequest request) {
    long entity = database(entityId);
    long sig = signature("signature", signature);
    SourcePlan plan = statPlan(from, to, step, request);
    DbmViews.QueryDetail detail = queries.query(entity, sig, plan, principal());
    if (detail == null) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return ResponseEnvelope.builder(detail).plan(plan).build();
  }

  /** Sampled sessions of one query. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/queries/{signature}/samples")
  @Operation(
      operationId = "dbm_query_samples",
      summary = "Sampled sessions of one query",
      description =
          "The activity samples that ran the query, newest first, ranges up to 24 h, at most 200.")
  @ArgosLimits(rangeMax = "24h", rowsMax = 200, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text"})
  public ResponseEnvelope<List<DbmViews.Sample>> samples(
      @PathVariable("entityId") String entityId,
      @PathVariable("signature") String signature,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "limit", required = false) Integer limit) {
    long entity = database(entityId);
    long sig = signature("signature", signature);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, SAMPLE_RANGE);
    int n = QueryLimits.limit("limit", limit, 50, 200);
    List<DbmViews.Sample> rows = queries.samples(entity, sig, f, t, n);
    return raw(rows, f, t, rows.size() >= n);
  }

  /** One plan of a database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/plans/{planSignature}")
  @Operation(
      operationId = "dbm_plan_get",
      summary = "One execution plan of a database",
      description =
          "The masked plan document (the engine's format) and its nodes; signature narrows it to"
              + " one query when several share the plan. 404 when the plan is not stored (30"
              + " days).")
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"dbm_plan"})
  public Envelope<DbmViews.Plan> plan(
      @PathVariable("entityId") String entityId,
      @PathVariable("planSignature") String planSignature,
      @RequestParam(value = "signature", required = false) String signature) {
    long entity = database(entityId);
    long ps = signature("planSignature", planSignature);
    Long sig = signature == null || signature.isBlank() ? null : signature("signature", signature);
    DbmViews.Plan plan = queries.planDocument(entity, ps, sig);
    if (plan == null) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return Envelope.of(plan);
  }

  // --- activity
  // ----------------------------------------------------------------------------------------

  /** The latest activity snapshot. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/activity")
  @Operation(
      operationId = "dbm_activity_get",
      summary = "Active sessions of a database",
      description =
          "The latest snapshot at or before at (default now, looked for within 15 min): counts,"
              + " the sampled sessions (at most 1,001) with their query, and the blocking tree from"
              + " the root blockers. snapshot is null when there is none.")
  @ArgosLimits(rangeMax = "15m", rowsMax = DbmQueries.MAX_SNAPSHOT_ROWS, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text", "postgres:dbm_apm_links"})
  public Envelope<DbmViews.Activity> activity(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "at", required = false) String at) {
    long entity = database(entityId);
    Instant a = QueryLimits.optionalTime("at", at);
    Instant when = a == null ? clock.instant() : a.plusMillis(1);
    return Envelope.of(queries.activity(entity, when, principal()));
  }

  /** The activity snapshots of a range. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/activity/snapshots")
  @Operation(
      operationId = "dbm_activity_snapshots",
      summary = "Activity snapshots of a database",
      description = "Snapshot times and counts, oldest first, ranges up to 24 h, at most 1,000.")
  @ArgosLimits(rangeMax = "24h", rowsMax = 1000, timeoutS = 10)
  @ArgosSource({"dbm_activity"})
  public ResponseEnvelope<List<DbmViews.Snapshot>> snapshots(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "limit", required = false) Integer limit) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, SAMPLE_RANGE);
    int n = QueryLimits.limit("limit", limit, 1000, 1000);
    List<DbmViews.Snapshot> rows = queries.snapshots(entity, f, t, n);
    return raw(rows, f, t, rows.size() >= n);
  }

  /** Blocking of a range. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/blocking")
  @Operation(
      operationId = "dbm_blocking_get",
      summary = "Lock blocking of a database",
      description =
          "Blocked sessions and the longest blocking per bucket, the root blockers (at most 50)"
              + " and the queries that waited for locks (at most 50), ranges up to 15 days"
              + " (activity samples).")
  @ArgosLimits(rangeMax = "15d", rowsMax = 720, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text"})
  public ResponseEnvelope<DbmViews.Blocking> blocking(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "step", required = false) String step,
      HttpServletRequest request) {
    long entity = database(entityId);
    SourcePlan plan = activityPlan(from, to, step, request);
    return activityEnvelope(queries.blocking(entity, plan, plan.from(), plan.to()), plan);
  }

  /** Wait load of a range. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/waits")
  @Operation(
      operationId = "dbm_waits_get",
      summary = "Wait load of a database",
      description =
          "Average active sessions by wait group (series and range), the top wait events and the"
              + " top queries by load (at most 50 each), ranges up to 15 days.")
  @ArgosLimits(rangeMax = "15d", rowsMax = 720, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text"})
  public ResponseEnvelope<DbmViews.Waits> waits(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "step", required = false) String step,
      HttpServletRequest request) {
    long entity = database(entityId);
    SourcePlan plan = activityPlan(from, to, step, request);
    return activityEnvelope(queries.waits(entity, plan, plan.from(), plan.to()), plan);
  }

  // --- settings, deadlocks, recommendations, services, procedures
  // -------------------------------------

  /** The server settings. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/settings")
  @Operation(
      operationId = "dbm_settings_list",
      summary = "Server settings of a database",
      description =
          "The last settings snapshot (at most 5,000; secret values as ****), changed=true for the"
              + " ones that differ from the default.")
  @ArgosLimits(rowsMax = 5000, timeoutS = 10)
  @ArgosSource({"postgres:dbm_settings"})
  public Envelope<List<DbmViews.Setting>> settings(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "changed", required = false) Boolean changed) {
    long entity = database(entityId);
    return Envelope.of(queries.settings(entity, Boolean.TRUE.equals(changed)));
  }

  /** The setting changes of a range. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/settings/history")
  @Operation(
      operationId = "dbm_settings_history",
      summary = "Server setting changes of a database",
      description = "Changes seen between snapshots, newest first, ranges up to 400 days.")
  @ArgosLimits(rangeMax = "400d", rowsMax = 1000, timeoutS = 10)
  @ArgosSource({"postgres:dbm_settings_history"})
  public ResponseEnvelope<List<DbmViews.SettingChange>> settingsHistory(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "limit", required = false) Integer limit) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, HISTORY_RANGE);
    int n = QueryLimits.limit("limit", limit, 200, 1000);
    List<DbmViews.SettingChange> rows = queries.history(entity, f, t, n);
    return raw(rows, f, t, rows.size() >= n);
  }

  /** The deadlocks of a range. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/deadlocks")
  @Operation(
      operationId = "dbm_deadlocks_list",
      summary = "Deadlocks of a database",
      description =
          "Deadlocks with their participants (masked), newest first, ranges up to 30 days, at most"
              + " 200.")
  @ArgosLimits(rangeMax = "30d", rowsMax = 200, timeoutS = 10)
  @ArgosSource({"dbm_deadlock", "postgres:dbm_query_text"})
  public ResponseEnvelope<List<DbmViews.Deadlock>> deadlocks(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "limit", required = false) Integer limit) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, DEADLOCK_RANGE);
    int n = QueryLimits.limit("limit", limit, 50, 200);
    List<DbmViews.Deadlock> rows = queries.deadlocks(entity, f, t, n, null);
    return raw(rows, f, t, rows.size() >= n);
  }

  /** One deadlock. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/deadlocks/{deadlockId}")
  @Operation(
      operationId = "dbm_deadlock_get",
      summary = "One deadlock of a database",
      description =
          "The deadlock with its masked report (cut at 64 KiB) and, for SQL Server, the wait-for"
              + " graph read from it (victims, survivors, processes, lock resources with owners"
              + " and waiters, waiter-resource-owner edges; at most 32 processes, 64 resources"
              + " and 256 edges; null when the report is cut or unreadable). 404 after 30 days.")
  @ArgosLimits(rangeMax = "30d", rowsMax = 1, timeoutS = 10)
  @ArgosSource({"dbm_deadlock", "postgres:dbm_query_text"})
  public Envelope<DbmViews.Deadlock> deadlock(
      @PathVariable("entityId") String entityId, @PathVariable("deadlockId") String deadlockId) {
    long entity = database(entityId);
    if (deadlockId == null || deadlockId.isEmpty() || deadlockId.length() > 256) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("deadlockId", "invalid");
    }
    Instant now = clock.instant();
    List<DbmViews.Deadlock> rows =
        queries.deadlocks(
            entity,
            now.minus(DEADLOCK_RANGE).minus(Duration.ofDays(1)),
            now.plus(Duration.ofDays(1)),
            1,
            deadlockId);
    if (rows.isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return Envelope.of(rows.get(0));
  }

  /** The recommendations of a database. */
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
              + " (detail.source cloudwatch).")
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
    "postgres:dbm_query_text"
  })
  public Envelope<List<DbmViews.Recommendation>> recommendations(
      @PathVariable("entityId") String entityId, HttpServletRequest request) {
    long entity = database(entityId);
    List<DbmViews.Recommendation> rows = queries.recommendations(entity, clock.instant(), request);
    boolean truncated = rows.size() > 500;
    return Envelope.of(truncated ? List.copyOf(rows.subList(0, 500)) : rows, truncated);
  }

  /** Events listed per request at most. */
  static final int MAX_EVENTS = 500;

  /** How far back events are kept and listed (V041). */
  static final Duration EVENT_RANGE = Duration.ofDays(90);

  /** The cluster of a database: members, their roles and the role changes. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/cluster")
  @Operation(
      operationId = "dbm_cluster",
      summary = "Cluster members and replication roles of a database",
      description =
          "The cluster entity of the database (itself when it is a cluster entity, the one it is a"
              + " member of otherwise; null when in none), the members the caller may see (the"
              + " database itself when in no cluster, at most 64) with the replication role the"
              + " metrics item last read (primary, replica, writer, reader, mixed) and when it last"
              + " changed, and the role changes of the members of the last 30 days (failovers,"
              + " newest first, at most 50).")
  @ArgosLimits(rangeMax = "30d", rowsMax = 64, timeoutS = 10)
  @ArgosSource({"postgres:dbm_roles", "postgres:dbm_events", "postgres:entity_relations"})
  public Envelope<DbmViews.Cluster> cluster(@PathVariable("entityId") String entityId) {
    long entity = database(entityId);
    ArgosPrincipal principal = principal();
    return Envelope.of(
        queries.cluster(entity, clock.instant(), id -> visible(principal, id).isPresent()));
  }

  /** The Database Monitoring events of a database and its cluster. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/events")
  @Operation(
      operationId = "dbm_events_list",
      summary = "Role changes, plan cost changes and RDS events of a database",
      description =
          "Events of the database and of the members of its cluster the caller may see, newest"
              + " first: role_change (from_role, to_role: a failover or a promoted replica) and"
              + " plan_cost_change (signature with its masked text, the new plan_signature, the"
              + " previous_plan_signature = the cheapest known plan, cost, previous_cost,"
              + " cost_ratio, database) and aws_event (an RDS event of the instance or its cluster"
              + " read from AWS: category, message). type filters to one kind. Ranges up to 90"
              + " days (the"
              + " retention), at most 500.")
  @ArgosLimits(rangeMax = "90d", rowsMax = MAX_EVENTS, timeoutS = 10)
  @ArgosSource({"postgres:dbm_events", "postgres:dbm_query_text", "postgres:entity_relations"})
  public Envelope<List<DbmViews.Event>> events(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "type", required = false) String type,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "limit", required = false) Integer limit) {
    long entity = database(entityId);
    if (type != null
        && !type.equals("role_change")
        && !type.equals("plan_cost_change")
        && !type.equals("aws_event")) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("type", "invalid");
    }
    Instant t = to == null ? clock.instant() : QueryLimits.time("to", to);
    Instant f = from == null ? t.minus(Duration.ofDays(7)) : QueryLimits.time("from", from);
    QueryLimits.range(f, t, EVENT_RANGE);
    int n = QueryLimits.limit("limit", limit, 100, MAX_EVENTS);
    ArgosPrincipal principal = principal();
    List<DbmViews.Event> rows =
        queries.events(entity, type, f, t, n + 1, id -> visible(principal, id).isPresent());
    boolean truncated = rows.size() > n;
    return Envelope.of(truncated ? List.copyOf(rows.subList(0, n)) : rows, truncated);
  }

  // The applications calling a database (GET .../dbm/services) are served by
  // DbmExploreController with their APM side (DbmCallingServices).

  /** The stored procedures of a database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/procedures")
  @Operation(
      operationId = "dbm_procedures_list",
      summary = "Stored procedures of a database",
      description =
          "SQL Server modules with the sums of the range, sorted by total_time_ms, calls or avg_ms,"
              + " ranges up to 15 days, at most 200.")
  @ArgosLimits(rangeMax = "15d", rowsMax = 200, timeoutS = 10)
  @ArgosSource({"dbm_procedure_stat"})
  public ResponseEnvelope<List<DbmViews.Procedure>> procedures(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "sort", required = false) String sort,
      @RequestParam(value = "limit", required = false) Integer limit) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, RAW_RANGE);
    QueryLimits.Sort s = QueryLimits.sort(sort, PROCEDURE_SORTS, DEFAULT_SORT);
    int n = QueryLimits.limit("limit", limit, 50, 200);
    DbmQueries.Page<DbmViews.Procedure> page =
        queries.procedures(entity, f, t, s.field(), s.descending(), n);
    return raw(page.items(), f, t, page.truncated());
  }

  // --- APM links
  // ----------------------------------------------------------------------------------------

  /** The database queries of application statements. */
  @GetMapping("/api/v1/apps/{appId}/sql/dbm-links")
  @Operation(
      operationId = "dbm_links_list",
      summary = "Database queries of application SQL statements",
      description =
          "For the application's statement ids (sql_id, at most 200), the monitored databases"
              + " (entity_id) and query signatures they link to: the link to the Database"
              + " Monitoring query page. Databases the caller may not see are left out.")
  @ArgosLimits(rowsMax = 1000, timeoutS = 10)
  @ArgosSource({"postgres:dbm_apm_links"})
  public Envelope<List<DbmViews.SqlLink>> links(
      @PathVariable("appId") int appId,
      @Parameter(description = "Statement ids (unsigned decimals, comma-separated)")
          @RequestParam(value = "sql_ids", required = false)
          List<String> sqlIds) {
    ArgosPrincipal principal = principal();
    apps.check(principal, appId);
    List<String> values = QueryLimits.array("sql_ids", sqlIds, MAX_SQL_IDS);
    List<Long> ids = new ArrayList<>(values.size());
    for (String v : values) {
      try {
        ids.add(SqlSignatures.parse(v.strip()));
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("sql_ids", "invalid");
      }
    }
    if (ids.isEmpty()) {
      return Envelope.of(List.of());
    }
    List<DbmViews.SqlLink> out = new ArrayList<>();
    Map<Long, Boolean> seen = new HashMap<>();
    for (DbmViews.SqlLink l : queries.links(appId, ids)) {
      long e = Long.parseUnsignedLong(l.entityId());
      if (seen.computeIfAbsent(e, x -> visible(principal, x).isPresent())) {
        out.add(l);
      }
    }
    return Envelope.of(out);
  }

  // --- helpers
  // -----------------------------------------------------------------------------------------

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  /** The DATABASE entity of a path, 404 when it does not exist or the caller may not see it. */
  private long database(String entityId) {
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    if (visible(principal(), id).isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return id;
  }

  private Optional<EntityView> visible(ArgosPrincipal principal, long id) {
    EntityRegistry r = registry.getIfAvailable();
    EntityAccess a = access.getIfAvailable();
    Optional<EntityView> entity = r == null ? Optional.empty() : r.find(id);
    if (entity.isEmpty() || entity.get().kind() != EntityKind.DATABASE) {
      return Optional.empty();
    }
    boolean ok = a == null ? principal.hasRole(Role.ADMIN) : a.canSee(principal, id);
    return ok ? entity : Optional.empty();
  }

  private static long signature(String field, String value) {
    try {
      return SqlSignatures.parse(value == null ? "" : value.strip());
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid");
    }
  }

  private SourcePlan statPlan(
      String from, String to, @Nullable String step, HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.SERIES_RANGE_MAX);
    return queries.plan(f, t, step, request);
  }

  private SourcePlan activityPlan(
      String from, String to, @Nullable String step, HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, RAW_RANGE);
    return queries.activityPlan(f, t, step, request);
  }

  private static <T> ResponseEnvelope<T> activityEnvelope(T data, SourcePlan plan) {
    return ResponseEnvelope.builder(data)
        .range(plan.from(), plan.to())
        .source(Source.RAW)
        .truncated(false)
        .retentionExceeded(plan.retentionExceeded())
        .build();
  }

  private static <T> ResponseEnvelope<List<T>> raw(
      List<T> rows, Instant from, Instant to, boolean truncated) {
    return ResponseEnvelope.builder(rows)
        .range(from, to)
        .source(Source.RAW)
        .truncated(truncated)
        .counts(rows.size(), rows.size())
        .build();
  }
}
