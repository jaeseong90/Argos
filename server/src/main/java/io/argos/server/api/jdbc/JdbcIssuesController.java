/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.jdbc;

import io.argos.server.api.apps.AppScope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.api.query.Source;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * JDBC resource issues (14 §4.8 {@code GET /apps/{appId}/jdbc-issues}, 15 §9.6, ADR-0011 C-310):
 * connections and statements not closed, a missing commit, an excessive fetch and connections held
 * past {@code jdbc.leak.held-threshold-ms}.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class JdbcIssuesController {

  /** The sampling rule of the groups (14 §4.8 {@code meta.sampled}). */
  static final String SAMPLE_RULE =
      "groups: JDBC_ISSUE steps of profiled transactions (profile_step); totals and the"
          + " transactions of kind and service groups: every transaction (xlog.jdbc_issues)";

  private final JdbcIssuesService issues;
  private final AppScope scope;

  public JdbcIssuesController(JdbcIssuesService issues, AppScope scope) {
    this.issues = issues;
    this.scope = scope;
  }

  /** The JDBC resource issues of a range. */
  @GetMapping("/api/v1/apps/{appId}/jdbc-issues")
  @Operation(
      operationId = "jdbc_issues_get",
      summary = "JDBC resource issues",
      description =
          "Range at most 7 days. totals: transactions per issue kind (every transaction,"
              + " xlog.jdbc_issues; the kind filter narrows the groups only). groups: the"
              + " JDBC_ISSUE steps of the profiled transactions (a sample: meta.sampling.applied"
              + " true), grouped by group_by kind (default), sql (statement for statement, result"
              + " set and fetch issues, pool for connection issues, with the JDBC target), pool or"
              + " service; transactions counts every transaction for kind and service groups and"
              + " the profiled ones otherwise; max_held_ms for connection issues, max_rows (open"
              + " statements, fetched rows) for the others; the example is the group's newest"
              + " transaction and has_stack says whether its step carries the acquisition stack."
              + " held_long_now: connections held past the threshold right now (the latest"
              + " jdbc_connections_held_long sample of the last minute per instance and pool)."
              + " outside_tx: connections held outside a transaction (agent events"
              + " jdbc_leak_suspected, newest first, at most 100). kind: comma list of"
              + " connection_not_closed, statement_not_closed, resultset_not_closed,"
              + " commit_missing, fetch_excess, connection_held_long. limit at most 200 (default"
              + " 100). meta.retention_exceeded when from is before the profile retention. No bind"
              + " value, SQL text beyond the normalized statement or stack text (SEC-128).")
  @ArgosLimits(rangeMax = "7d", rowsMax = JdbcIssuesService.MAX_GROUPS, timeoutS = 10)
  @ArgosSource({"profile_step", "xlog", "metric", "postgres:dictionary", "postgres:events"})
  public ResponseEnvelope<JdbcIssuesView> jdbcIssues(
      @PathVariable("appId") int appId,
      @Parameter(description = "Range start, ISO-8601 UTC") @RequestParam("from") String from,
      @Parameter(description = "Range end (exclusive)") @RequestParam("to") String to,
      @Parameter(description = "Issue kinds, comma list (all when absent)")
          @RequestParam(value = "kind", required = false)
          String kind,
      @Parameter(description = "Instances, repeatable, at most 100")
          @RequestParam(value = "instance", required = false)
          List<Integer> instance,
      @Parameter(description = "kind (default), sql, pool or service")
          @RequestParam(value = "group_by", required = false)
          String groupBy,
      @Parameter(description = "Most groups, 1 to 200 (default 100)")
          @RequestParam(value = "limit", required = false)
          Integer limit) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, JdbcIssuesService.RANGE_MAX);
    String by = groupBy == null ? "kind" : groupBy.strip().toLowerCase(Locale.ROOT);
    if (!JdbcIssuesService.GROUP_BY.contains(by)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("group_by", "unsupported_value");
    }
    List<Integer> kinds = kinds(kind);
    List<Integer> instances = QueryLimits.array("instance", instance, QueryLimits.MAX_ARRAY_VALUES);
    for (Integer i : instances) {
      if (i == null || i < 0) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("instance", "invalid_value");
      }
    }
    int rows =
        QueryLimits.limit(
            "limit", limit, JdbcIssuesService.DEFAULT_GROUPS, JdbcIssuesService.MAX_GROUPS);
    int app = scope.app(appId).id();
    JdbcIssuesService.Answer a = issues.read(app, f, t, kinds, instances, by, rows);
    return ResponseEnvelope.builder(a.view())
        .range(f, t)
        .source(Source.RAW)
        .truncated(a.truncated())
        .retentionExceeded(a.retentionExceeded())
        .sampling(true, SAMPLE_RULE)
        .build();
  }

  /** The kind numbers of a comma list (empty for none). */
  static List<Integer> kinds(String value) {
    List<Integer> out = new ArrayList<>();
    if (value == null || value.isBlank()) {
      return out;
    }
    for (String part : value.split(",", -1)) {
      int k = JdbcIssueKinds.kind(part);
      if (k == 0) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("kind", "unsupported_value");
      }
      if (!out.contains(k)) {
        out.add(k);
      }
    }
    return out;
  }
}
