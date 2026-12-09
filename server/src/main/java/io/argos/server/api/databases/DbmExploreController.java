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
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The exploration reads of Database Monitoring (docs/14 section 4.27, docs/21 sections 1 and 8,
 * ADR-0011 C-306): the top queries grouped into collapsible sets ({@code query-groups}, Datadog
 * Query Metrics "group by") and the sample explorer ({@code samples}, Datadog Query Samples:
 * facets, top list, duration percentiles, timeseries). Viewer and above; a database the caller may
 * not see answers 404 like every other DBM read.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class DbmExploreController {

  private static final Set<String> QUERY_SORTS =
      Set.of("total_time_ms", "calls", "avg_ms", "rows", "errors");

  private static final QueryLimits.Sort DEFAULT_SORT = new QueryLimits.Sort("total_time_ms", true);

  private final DbmQueries queries;
  private final DbmQueryGroups groups;
  private final DbmSampleExplorer explorer;
  private final DbmCallingServices callers;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;

  public DbmExploreController(
      DbmQueries queries,
      DbmQueryGroups groups,
      DbmSampleExplorer explorer,
      DbmCallingServices callers,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access) {
    this.queries = queries;
    this.groups = groups;
    this.explorer = explorer;
    this.callers = callers;
    this.registry = registry;
    this.access = access;
  }

  /** The top queries of a database in groups. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/query-groups")
  @Operation(
      operationId = "dbm_query_groups_list",
      summary = "Top queries of a database in groups",
      description =
          "The groups of the range by group_by (a comma list of at most 3 distinct keys: database,"
              + " user; the keys the statistics hold), sorted by total_time_ms, calls, avg_ms, rows"
              + " or errors (:asc or :desc), at most 50 groups (limit) plus the other-queries group"
              + " last (other: the queries outside a poll's top 200). Each group: its key values,"
              + " sums, share of the database time, number of distinct queries and its top queries"
              + " (per_group, at most 20, same sort, same row shape as dbm/queries); more when the"
              + " group has more queries. Filters as dbm/queries (database, user, search,"
              + " procedure); a group's full list is dbm/queries with its key values as filters."
              + " meta.truncated when more groups matched than the limit.")
  @ArgosLimits(rangeMax = "366d", rowsMax = DbmQueryGroups.MAX_GROUPS + 1, timeoutS = 10)
  @ArgosSource({
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "postgres:dbm_query_text",
    "postgres:dbm_apm_links"
  })
  public ResponseEnvelope<List<DbmQueryGroups.QueryGroup>> queryGroups(
      @PathVariable("entityId") String entityId,
      @Parameter(description = "Comma list of at most 3 distinct keys: database, user")
          @RequestParam(value = "group_by", required = false)
          String groupBy,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "sort", required = false) String sort,
      @Parameter(description = "Groups, 1 to 50 (default 20)")
          @RequestParam(value = "limit", required = false)
          Integer limit,
      @Parameter(description = "Top queries per group, 1 to 20 (default 5)")
          @RequestParam(value = "per_group", required = false)
          Integer perGroup,
      @RequestParam(value = "database", required = false) String database,
      @RequestParam(value = "user", required = false) String user,
      @RequestParam(value = "search", required = false) String search,
      @RequestParam(value = "procedure", required = false) String procedure,
      HttpServletRequest request) {
    long entity = database(entityId);
    Set<String> keys = DbmQueryGroups.groupBy(groupBy, false);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.SERIES_RANGE_MAX);
    SourcePlan plan = queries.plan(f, t, null, request);
    QueryLimits.Sort s = QueryLimits.sort(sort, QUERY_SORTS, DEFAULT_SORT);
    int n = QueryLimits.limit("limit", limit, 20, DbmQueryGroups.MAX_GROUPS);
    int per = QueryLimits.limit("per_group", perGroup, 5, DbmQueryGroups.MAX_PER_GROUP);
    DbmQueries.Page<DbmQueryGroups.QueryGroup> page =
        groups.groups(
            entity,
            plan,
            keys,
            s.field(),
            s.descending(),
            n,
            per,
            QueryLimits.text("database", database),
            QueryLimits.text("user", user),
            QueryLimits.text("search", search),
            QueryLimits.text("procedure", procedure));
    return ResponseEnvelope.builder(page.items()).plan(plan).truncated(page.truncated()).build();
  }

  /** The sample explorer of a database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/samples")
  @Operation(
      operationId = "dbm_samples_explore",
      summary = "Sample explorer of a database",
      description =
          "The activity samples of the range (up to 24 h) matching the filters wait_group (none,"
              + " cpu, io, lock, commit_log, network, other), state (active, idle_in_transaction,"
              + " idle, other), user, database, application, client (the address as stored) and"
              + " signature: the samples (latest first, or sort=elapsed for the longest running"
              + " statement first, at most 200), their total, the statement elapsed time"
              + " percentiles p50, p75, p90, p99 with max and average (milliseconds the statement"
              + " had run when sampled), the facets (the 20 most frequent values of wait_group,"
              + " state, user, database, application, client and signature with counts), the top"
              + " list of one dimension (top=..., top_by count, avg_elapsed or max_elapsed, at"
              + " most 50 values) and the counts per bucket (at most 120) and wait group.")
  @ArgosLimits(rangeMax = "24h", rowsMax = 200, timeoutS = 10)
  @ArgosSource({"dbm_activity", "postgres:dbm_query_text", "postgres:dbm_apm_links"})
  public ResponseEnvelope<DbmSampleExplorer.Explorer> samples(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "wait_group", required = false) String waitGroup,
      @RequestParam(value = "state", required = false) String state,
      @RequestParam(value = "user", required = false) String user,
      @RequestParam(value = "database", required = false) String database,
      @RequestParam(value = "application", required = false) String application,
      @RequestParam(value = "client", required = false) String client,
      @RequestParam(value = "signature", required = false) String signature,
      @Parameter(
              description =
                  "Top list dimension: wait_group, state, user, database, application, client or"
                      + " signature (none by default)")
          @RequestParam(value = "top", required = false)
          String top,
      @Parameter(description = "count (default), avg_elapsed or max_elapsed")
          @RequestParam(value = "top_by", required = false)
          String topBy,
      @Parameter(description = "Top list values, 1 to 50 (default 10)")
          @RequestParam(value = "top_limit", required = false)
          Integer topLimit,
      @Parameter(description = "ts (default: latest first) or elapsed (longest running first)")
          @RequestParam(value = "sort", required = false)
          String sort,
      @RequestParam(value = "limit", required = false) Integer limit) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, DbmController.SAMPLE_RANGE);
    DbmSampleExplorer.Filter filter =
        filter(waitGroup, state, user, database, application, client, signature);
    String dimension = choice("top", top, DbmSampleExplorer.DIMENSIONS, null);
    String by = choice("top_by", topBy, DbmSampleExplorer.TOP_BY, "count");
    int topN = QueryLimits.limit("top_limit", topLimit, 10, DbmSampleExplorer.MAX_TOP);
    String order = choice("sort", sort, DbmSampleExplorer.SORTS, "ts");
    int n = QueryLimits.limit("limit", limit, 50, 200);
    DbmSampleExplorer.Explorer data =
        explorer.explore(entity, f, t, filter, dimension, by, topN, order, n, principal());
    return ResponseEnvelope.builder(data)
        .range(f, t)
        .source(Source.RAW)
        .truncated(data.total() > data.samples().size())
        .counts(data.samples().size(), data.total())
        .build();
  }

  /** The applications calling a database. */
  @GetMapping("/api/v1/databases/{entityId}/dbm/services")
  @Operation(
      operationId = "dbm_services_list",
      summary = "Applications calling a database",
      description =
          "Applications the caller may see whose SQL statements link to queries of the database"
              + " (with the number of linked queries and their database-side calls of the range,"
              + " also per second), and applications whose services use the database per the"
              + " agent's db_target without a linked statement (relation_only); busiest first."
              + " For the 50 busiest: the application's transactions per second (every kind),"
              + " error rate and average time over the range from the APM statistics, and its"
              + " latest deploy marker in the range; null when unknown.")
  @ArgosLimits(rangeMax = "366d", rowsMax = 5000, timeoutS = 10)
  @ArgosSource({
    "dbm_query_stat",
    "dbm_query_stat_1m",
    "dbm_query_stat_1h",
    "xlog",
    "app_stat_1m",
    "app_stat_1h",
    "postgres:dbm_apm_links",
    "postgres:entity_relations",
    "postgres:events"
  })
  public ResponseEnvelope<List<DbmViews.CallingService>> services(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      HttpServletRequest request) {
    long entity = database(entityId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.SERIES_RANGE_MAX);
    SourcePlan plan = queries.plan(f, t, null, request);
    List<DbmViews.CallingService> list =
        callers.enrich(queries.services(entity, plan, principal()), plan, request);
    return ResponseEnvelope.builder(list).plan(plan).build();
  }

  /** The filter of a sample explorer request (400 on a value outside its list). */
  static DbmSampleExplorer.Filter filter(
      @Nullable String waitGroup,
      @Nullable String state,
      @Nullable String user,
      @Nullable String database,
      @Nullable String application,
      @Nullable String client,
      @Nullable String signature) {
    String wg = choice("wait_group", waitGroup, DbmSampleExplorer.WAIT_GROUPS, "");
    String st = choice("state", state, DbmSampleExplorer.STATES, "");
    Long sig = null;
    if (signature != null && !signature.isBlank()) {
      try {
        sig = SqlSignatures.parse(signature.strip());
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("signature", "invalid");
      }
    }
    return new DbmSampleExplorer.Filter(
        wg,
        st,
        empty(QueryLimits.text("user", user)),
        empty(QueryLimits.text("database", database)),
        empty(QueryLimits.text("application", application)),
        empty(QueryLimits.text("client", client)),
        sig);
  }

  /** A value of a closed list, the default when absent; 400 {@code filter_invalid} otherwise. */
  static @Nullable String choice(
      String field,
      @Nullable String value,
      Collection<String> allowed,
      @Nullable String defaultValue) {
    if (value == null || value.isBlank()) {
      return defaultValue;
    }
    String v = value.strip();
    if (!allowed.contains(v)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail(field, "unsupported_value");
    }
    return v;
  }

  private static String empty(@Nullable String v) {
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
    ArgosPrincipal principal = principal();
    EntityRegistry r = registry.getIfAvailable();
    EntityAccess a = access.getIfAvailable();
    Optional<EntityView> entity = r == null ? Optional.empty() : r.find(id);
    if (entity.isEmpty() || entity.get().kind() != EntityKind.DATABASE) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    boolean ok = a == null ? principal.hasRole(Role.ADMIN) : a.canSee(principal, id);
    if (!ok) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return id;
  }
}
