/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.api.query.Source;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.storage.postgres.dbm.DbmFleetRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Database Monitoring area reads that span several databases (docs/26 sections 2.1 and 2.5,
 * docs/14 section 4.27, ADR-0011 C-326) and the plan changes of one database (docs/26 section 2.2):
 * viewer and above. Every fleet read takes the scope filter of {@link DbmFleetScope} ({@code
 * engine}, {@code tag}, {@code team}, {@code caller}, {@code cluster}, {@code db}) and reads only
 * the monitored databases the caller may see, at most 500: a database the caller may not see is in
 * no row, count, rank or total (SEC-134).
 */
@RestController
@RequiresRole(Role.VIEWER)
public class DbmFleetController {

  /** Range of the live screen's past point (the activity snapshots' retention). */
  static final Duration LIVE_RANGE = Duration.ofDays(15);

  /** Range of the plan change reads (the plan samples' retention). */
  static final Duration PLAN_RANGE = Duration.ofDays(30);

  private static final Set<String> QUERY_SORTS =
      Set.of("total_time_ms", "calls", "avg_ms", "rows", "errors");

  private static final Set<String> GROUP_KEYS = Set.of("engine", "db", "database", "user");

  private static final QueryLimits.Sort DEFAULT_SORT = new QueryLimits.Sort("total_time_ms", true);

  private final DbmFleetScope scope;
  private final DbmFleetQueries fleet;
  private final DbmQueries queries;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;
  private final DbmFleetSamples samples;

  public DbmFleetController(
      DbmFleetScope scope,
      DbmFleetQueries fleet,
      DbmQueries queries,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access,
      DbmFleetSamples samples) {
    this.scope = scope;
    this.fleet = fleet;
    this.queries = queries;
    this.samples = samples;
    this.registry = registry;
    this.access = access;
  }

  /** The status band and the recent change band of the area's overview. */
  @GetMapping("/api/v1/databases/dbm/fleet/status")
  @Operation(
      operationId = "dbm_fleet_status",
      summary = "Status and recent changes of the monitored databases",
      description =
          "Of the monitored databases in scope the caller may see (at most 500): the number per"
              + " status (critical and warning: the highest severity of their firing alerts;"
              + " without one, collection_failed when collection stopped, warning when it is"
              + " reduced, else ok), the unmonitored databases in scope, the longest blocking now"
              + " (newest point within 60 s) and the changes of the last 24 hours: role changes,"
              + " plan cost changes, setting changes, deadlocks the engines counted, cloud events.")
  @ArgosLimits(rowsMax = DbmFleetScope.MAX_DATABASES, timeoutS = 10)
  @ArgosSource({
    "metric_point",
    "postgres:alert_states",
    "postgres:dbm_events",
    "postgres:dbm_settings_history"
  })
  public ResponseEnvelope<DbmFleetViews.Status> status(
      @Parameter(description = "Engines: postgresql, mysql, sqlserver, oracle, other (≤ 5)")
          @RequestParam(value = "engine", required = false)
          String engine,
      @Parameter(description = "Tag filters key:value (≤ 10, an empty value: any)")
          @RequestParam(value = "tag", required = false)
          List<String> tag,
      @Parameter(description = "A team id or mine") @RequestParam(value = "team", required = false)
          String team,
      @Parameter(description = "An application id: the databases it calls")
          @RequestParam(value = "caller", required = false)
          Integer caller,
      @Parameter(description = "A cluster entity: the cluster and its members")
          @RequestParam(value = "cluster", required = false)
          String cluster,
      @Parameter(description = "DATABASE entity ids (≤ 500)")
          @RequestParam(value = "db", required = false)
          List<String> db) {
    DbmFleetScope.Resolved r =
        scope.resolve(principal(), scope.filter(engine, tag, team, caller, cluster, db));
    DbmFleetViews.Status status = fleet.status(r);
    return ResponseEnvelope.builder(status)
        .truncated(r.truncated())
        .counts(status.monitored(), status.monitored())
        .build();
  }

  /** The load of the most loaded databases. */
  @GetMapping("/api/v1/databases/dbm/fleet/load")
  @Operation(
      operationId = "dbm_fleet_load",
      summary = "Load of the most loaded databases",
      description =
          "The 10 monitored databases in scope with the highest average load (average active"
              + " sessions, db_active_sessions) over the range, their load per bucket with their"
              + " alert intervals (firing or acknowledged alerts of their metric groups), and the"
              + " load of those 10 summed per wait group.")
  @ArgosLimits(rangeMax = "366d", rowsMax = 720, timeoutS = 10)
  @ArgosSource({"metric_point", "metric_point_1m", "metric_point_1h", "postgres:alert_events"})
  public ResponseEnvelope<DbmFleetViews.Load> load(
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "step", required = false) String step,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db,
      HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.SERIES_RANGE_MAX);
    DbmFleetScope.Resolved r =
        scope.resolve(principal(), scope.filter(engine, tag, team, caller, cluster, db));
    SourcePlan plan = fleet.metricPlan(f, t, step, request);
    DbmFleetViews.Load load = fleet.load(r, plan);
    return ResponseEnvelope.builder(load)
        .plan(plan)
        .truncated(r.truncated())
        .counts(load.databases().size(), load.ranked())
        .build();
  }

  /** The live sessions of every database. */
  @GetMapping("/api/v1/databases/dbm/fleet/live")
  @Operation(
      operationId = "dbm_fleet_live",
      summary = "Live sessions of the monitored databases",
      description =
          "Per monitored database in scope its newest activity snapshot at or before at (now"
              + " when absent; none when older than 60 s): active sessions by statement elapsed"
              + " time (thresholds, default the operator's argos.ui.active-thresholds-ms), sessions"
              + " waiting on a lock, the longest statement and wait, idle in transaction; and"
              + " across them the root blockers (at most 100), the longest running statements and"
              + " the oldest idle transactions (at most 50 each). Sorted by lock waits, then the"
              + " last bucket, then active sessions.")
  @ArgosLimits(rangeMax = "15d", rowsMax = DbmFleetScope.MAX_DATABASES, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text"})
  public ResponseEnvelope<DbmFleetViews.Live> live(
      @Parameter(description = "The point in time (ISO-8601 UTC); absent: now")
          @RequestParam(value = "at", required = false)
          String at,
      @Parameter(
              description = "Three ascending elapsed thresholds in milliseconds, comma-separated")
          @RequestParam(value = "thresholds", required = false)
          String thresholds,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db) {
    Instant now = fleet.now();
    Instant when = QueryLimits.optionalTime("at", at);
    if (when == null || when.isAfter(now)) {
      when = now;
    }
    if (when.isBefore(now.minus(LIVE_RANGE))) {
      throw new ApiException(ErrorCode.RANGE_INVALID, "Snapshots are kept 15 days")
          .detail("at", "too_old");
    }
    List<Integer> buckets = fleet.bucketThresholds(thresholds);
    DbmFleetScope.Resolved r =
        scope.resolve(principal(), scope.filter(engine, tag, team, caller, cluster, db));
    DbmFleetViews.Live live = fleet.live(r, when, buckets);
    return ResponseEnvelope.builder(live)
        .range(when.minus(DbmFleetQueries.NOW_WINDOW), when)
        .truncated(r.truncated())
        .counts(live.databases().size(), live.databases().size())
        .build();
  }

  /** The queries of every database. */
  @GetMapping("/api/v1/databases/dbm/fleet/queries")
  @Operation(
      operationId = "dbm_fleet_queries",
      summary = "Top queries across the monitored databases",
      description =
          "The query statistics of the monitored databases in scope over the range (the source"
              + " plan of the DB query list: raw, 1-minute, 1-hour), per signature (split=db: per"
              + " signature and database), filtered by logical database, user, signature or text;"
              + " at most limit rows (≤ 200) and an other-queries row. group (≤ 3 of engine, db,"
              + " database, user) answers groups instead: at most 50 by total time, 5 queries each.")
  @ArgosLimits(rangeMax = "366d", rowsMax = DbmFleetQueries.MAX_QUERY_ROWS + 1, timeoutS = 15)
  @ArgosSource({
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "postgres:dbm_query_text"
  })
  public ResponseEnvelope<DbmFleetViews.Queries> queries(
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @Parameter(description = "total_time_ms, calls, avg_ms, rows or errors, :asc or :desc")
          @RequestParam(value = "sort", required = false)
          String sort,
      @RequestParam(value = "limit", required = false) Integer limit,
      @Parameter(description = "Logical database (exact)")
          @RequestParam(value = "database", required = false)
          String database,
      @Parameter(description = "User (exact)") @RequestParam(value = "user", required = false)
          String user,
      @Parameter(description = "One query signature") @RequestParam(value = "sig", required = false)
          String sig,
      @Parameter(description = "Text contained in the statement")
          @RequestParam(value = "q", required = false)
          String q,
      @Parameter(description = "db: one row per signature and database")
          @RequestParam(value = "split", required = false)
          String split,
      @Parameter(description = "Up to three of engine, db, database, user, comma-separated")
          @RequestParam(value = "group", required = false)
          String group,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db,
      HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.SERIES_RANGE_MAX);
    QueryLimits.Sort s = QueryLimits.sort(sort, QUERY_SORTS, DEFAULT_SORT);
    int n =
        QueryLimits.limit(
            "limit", limit, DbmFleetQueries.MAX_QUERY_ROWS / 2, DbmFleetQueries.MAX_QUERY_ROWS);
    if (split != null && !split.isBlank() && !"db".equals(split.strip())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("split", "unsupported_value");
    }
    List<String> keys = new ArrayList<>();
    if (group != null && !group.isBlank()) {
      for (String k : group.split(",", -1)) {
        String key = k.strip().toLowerCase(Locale.ROOT);
        if (!GROUP_KEYS.contains(key) || keys.contains(key)) {
          throw new ApiException(ErrorCode.INVALID_REQUEST).detail("group", "invalid");
        }
        keys.add(key);
      }
      if (keys.size() > 3) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 3 group keys")
            .detail("group", "too_many_values");
      }
    }
    String text = QueryLimits.text("q", q);
    Long signature = sig == null || sig.isBlank() ? null : DbmFleetQueries.signature("sig", sig);
    DbmFleetScope.Resolved r =
        scope.resolve(principal(), scope.filter(engine, tag, team, caller, cluster, db));
    SourcePlan plan = queries.plan(f, t, null, request);
    DbmFleetViews.Queries out =
        fleet.queries(
            r,
            plan,
            new DbmFleetQueries.QueryFilter(
                s.field(),
                s.descending(),
                n,
                nullToEmpty(QueryLimits.text("database", database)),
                nullToEmpty(QueryLimits.text("user", user)),
                signature,
                text,
                split != null && !split.isBlank(),
                keys));
    int shown = keys.isEmpty() ? out.rows().size() : out.groups().size();
    return ResponseEnvelope.builder(out)
        .plan(plan)
        .truncated(r.truncated() || (keys.isEmpty() && out.signatures() > n))
        .counts(shown, keys.isEmpty() ? Math.max(shown, out.signatures()) : shown)
        .build();
  }

  /** The activity samples of every database (the queries screen's samples view). */
  @GetMapping("/api/v1/databases/dbm/fleet/samples")
  @Operation(
      operationId = "dbm_fleet_samples",
      summary = "Activity samples across the monitored databases",
      description =
          "The activity samples of the monitored databases in scope over the range (up to 24 h)"
              + " matching the filters of the sample explorer of one database (wait_group, state,"
              + " user, database, application, client, signature): the samples (latest first, or"
              + " sort=elapsed for the longest running statement first, at most 200) with their"
              + " database, their total and the databases they came from, the statement elapsed"
              + " time percentiles p50, p75, p90, p99 with max and average, and the facets (the 20"
              + " most frequent values of db, wait_group, state, user, database, application,"
              + " client and signature with counts). docs/26 section 2.1.3, ADR-0011 C-326.")
  @ArgosLimits(rangeMax = "24h", rowsMax = DbmFleetSamples.MAX_ROWS, timeoutS = 15)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text"})
  public ResponseEnvelope<DbmFleetSamples.Samples> samples(
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "wait_group", required = false) String waitGroup,
      @RequestParam(value = "state", required = false) String state,
      @RequestParam(value = "user", required = false) String user,
      @RequestParam(value = "database", required = false) String database,
      @RequestParam(value = "application", required = false) String application,
      @RequestParam(value = "client", required = false) String client,
      @RequestParam(value = "signature", required = false) String signature,
      @Parameter(description = "ts (default: latest first) or elapsed (longest running first)")
          @RequestParam(value = "sort", required = false)
          String sort,
      @RequestParam(value = "limit", required = false) Integer limit,
      @RequestParam(value = "engine", required = false) String engine,
      @RequestParam(value = "tag", required = false) List<String> tag,
      @RequestParam(value = "team", required = false) String team,
      @RequestParam(value = "caller", required = false) Integer caller,
      @RequestParam(value = "cluster", required = false) String cluster,
      @RequestParam(value = "db", required = false) List<String> db) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, DbmController.SAMPLE_RANGE);
    DbmSampleExplorer.Filter filter =
        DbmExploreController.filter(
            waitGroup, state, user, database, application, client, signature);
    String order = DbmExploreController.choice("sort", sort, DbmSampleExplorer.SORTS, "ts");
    int n = QueryLimits.limit("limit", limit, 50, DbmFleetSamples.MAX_ROWS);
    DbmFleetScope.Resolved r =
        scope.resolve(principal(), scope.filter(engine, tag, team, caller, cluster, db));
    DbmFleetSamples.Samples data =
        samples.samples(r, f, t, filter, order == null ? "ts" : order, n);
    return ResponseEnvelope.builder(data)
        .range(f, t)
        .source(Source.RAW)
        .truncated(r.truncated() || data.total() > data.samples().size())
        .counts(data.samples().size(), data.total())
        .build();
  }

  /** The plan changes of one database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/plan-changes")
  @Operation(
      operationId = "dbm_plan_changes",
      summary = "Queries of a database whose plan changed",
      description =
          "The queries whose newest plan was first seen in the range after another plan (plan"
              + " samples, 30 days), newest change first, at most 100: the plan before and after"
              + " with their cost, the average latency in the window before and after the change"
              + " (as long as the range, at most 24 h each side) and the plan cost change event.")
  @ArgosLimits(rangeMax = "30d", rowsMax = DbmFleetQueries.MAX_PLAN_CHANGES, timeoutS = 10)
  @ArgosSource({
    "dbm_plan_sample",
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "postgres:dbm_query_text",
    "postgres:dbm_events"
  })
  public ResponseEnvelope<List<DbmFleetViews.PlanChange>> planChanges(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      HttpServletRequest request) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, PLAN_RANGE);
    List<DbmFleetViews.PlanChange> rows = fleet.planChanges(entity, f, t, request);
    return ResponseEnvelope.builder(rows).range(f, t).counts(rows.size(), rows.size()).build();
  }

  /** The alert intervals of one database (the overview tab's alert band). */
  @GetMapping("/api/v1/databases/{entityId}/dbm/alert-bands")
  @Operation(
      operationId = "dbm_alert_bands",
      summary = "Alert intervals of a database",
      description =
          "The intervals of the range in which an alert rule fired on the database (FIRING or"
              + " ACKED, by severity), oldest first; an interval still firing has no end when the"
              + " range reaches now and ends at the range's end otherwise (docs/26 section 2.2,"
              + " ADR-0011 C-326).")
  @ArgosLimits(rangeMax = "366d", rowsMax = DbmFleetRepository.MAX_ALERT_EVENTS, timeoutS = 10)
  @ArgosSource({"postgres:alert_events", "postgres:alert_states"})
  public ResponseEnvelope<List<DbmFleetViews.AlertBand>> alertBands(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.SERIES_RANGE_MAX);
    List<DbmFleetViews.AlertBand> rows =
        fleet.alertBands(List.of(entity), f, t).getOrDefault(entity, List.of());
    return ResponseEnvelope.builder(rows).range(f, t).counts(rows.size(), rows.size()).build();
  }

  private static String nullToEmpty(@Nullable String v) {
    return v == null ? "" : v;
  }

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
}
