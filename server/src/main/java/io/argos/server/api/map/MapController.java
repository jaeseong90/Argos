/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import io.argos.server.api.apps.AppScope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.VisibleApps;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The application map (14 §4.8, 15 §9.15, F-U11): one application with its callers, callees,
 * databases and outgoing call hosts, and every application of an environment.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class MapController {

  private static final String SHAPE =
      " Nodes are applications (status, transactions, TPS, p95, error rate), databases (JDBC"
          + " targets with their SQL time) and outgoing call hosts that are not instrumented"
          + " applications; edges carry calls, calls per minute, average and p95 time, error rate,"
          + " timeout rate (outgoing calls) and the share of the caller's transaction time."
          + " Application to database and host edges come from the complete SQL and outgoing call"
          + " statistics of [from, to) (sql_stat_*, ext_stat_*, basis client; p95 estimated from"
          + " the buckets, C-14). Application to application edges come from the parent/child"
          + " relation of distributed traces in the raw xlog rows of data.trace_window (the last"
          + " hour of the range at most; basis trace), or, when the caller's outgoing call host is"
          + " an instance of the callee (instance name host:port, instance host and port, or the"
          + " application name in the same environment), from that host's statistics (basis"
          + " client, which wins for the pair). At most 200 nodes: the centre, then the largest"
          + " volume; meta.truncated and data.nodes_total when more exist. meta.source follows the"
          + " source rule of 14 §3 (at most 1 year). 64-bit ids (db_id, host_id) are unsigned"
          + " decimal strings.";

  private final MapService service;
  private final AppScope scope;

  public MapController(MapService service, AppScope scope) {
    this.service = service;
    this.scope = scope;
  }

  /** One application's map (14 §4.8). */
  @GetMapping("/api/v1/apps/{appId}/map")
  @Operation(
      operationId = "app_map_get",
      summary = "Application map of one application",
      description =
          "The application with the applications that call it and that it calls within depth"
              + " hops (1, the default, or 2; both directions), and the databases and hosts of"
              + " the applications within depth - 1 hops, in the application's environment."
              + SHAPE)
  @ArgosLimits(rangeMax = "1y", rowsMax = MapService.MAX_NODES, timeoutS = 10)
  @ArgosSource({
    "xlog",
    "app_stat_1m",
    "app_stat_1h",
    "sql_stat_raw",
    "sql_stat_1m",
    "sql_stat_1h",
    "ext_stat_raw",
    "ext_stat_1m",
    "ext_stat_1h",
    "postgres:apps",
    "postgres:instances",
    "postgres:dictionary"
  })
  public ResponseEnvelope<MapViews.AppMap> appMap(
      @PathVariable("appId") int appId,
      @RequestParam("from") String from,
      @RequestParam("to") String to,
      @Parameter(description = "HTTP (default), BATCH, MESSAGE or ALL")
          @RequestParam(value = "kind", required = false)
          String kind,
      @Parameter(description = "Hops from the application: 1 (default) or 2")
          @RequestParam(value = "depth", required = false)
          Integer depth,
      HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.TxKind k = QueryLimits.kind(kind);
    int d = depth(depth);
    MapService.Answer a = service.appMap(scope.app(appId), d, f, t, k, request);
    return envelope(a, scope.visibility());
  }

  /** The map of an environment (14 §4.8). */
  @GetMapping("/api/v1/map")
  @Operation(
      operationId = "map_get",
      summary = "Application map of an environment",
      description =
          "Every application of env (every environment without it), the databases and hosts"
              + " they call and the calls between them."
              + SHAPE)
  @ArgosLimits(rangeMax = "1y", rowsMax = MapService.MAX_NODES, timeoutS = 10)
  @ArgosSource({
    "xlog",
    "app_stat_1m",
    "app_stat_1h",
    "sql_stat_raw",
    "sql_stat_1m",
    "sql_stat_1h",
    "ext_stat_raw",
    "ext_stat_1m",
    "ext_stat_1h",
    "postgres:apps",
    "postgres:instances",
    "postgres:dictionary"
  })
  public ResponseEnvelope<MapViews.AppMap> envMap(
      @Parameter(description = "Environment (every environment when absent)")
          @RequestParam(value = "env", required = false)
          String env,
      @RequestParam("from") String from,
      @RequestParam("to") String to,
      @Parameter(description = "HTTP (default), BATCH, MESSAGE or ALL")
          @RequestParam(value = "kind", required = false)
          String kind,
      HttpServletRequest request) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.TxKind k = QueryLimits.kind(kind);
    String e = env == null || env.isBlank() ? null : QueryLimits.text("env", env);
    return envelope(service.envMap(e, f, t, k, request), scope.visibility());
  }

  /**
   * The answer as the user may see it: hidden applications become one {@code restricted} node
   * (ADR-0010 C-276, {@link MapRedaction}).
   */
  private static ResponseEnvelope<MapViews.AppMap> envelope(
      MapService.Answer a, VisibleApps visible) {
    return ResponseEnvelope.builder(MapRedaction.redact(a.map(), visible))
        .plan(a.plan())
        .truncated(a.truncated())
        .retentionExceeded(a.retentionExceeded())
        .build();
  }

  /** The {@code depth} parameter: 1 (default) or 2; anything else is 400. */
  static int depth(Integer value) {
    if (value == null) {
      return 1;
    }
    if (value != 1 && value != 2) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "depth must be 1 or 2")
          .detail("depth", "unsupported_value");
    }
    return value;
  }
}
