/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.apps;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.catalog.CatalogRepository.AppRecord;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Applications and instances (14 §4.3, GET; the mutations are {@link AppsAdminController}, WO-26,
 * ADR-0010 C-153). Instance states come from the instance state machine (12 §4.2, WO-22).
 */
@RestController
@RequiresRole(Role.VIEWER)
public class AppsController {

  private static final Set<String> STATES = Set.of("UP", "DOWN", "STALE", "WARN", "BUSY");

  private static final String STATE_NOTE =
      " Instance state (12 §4.2, ADR-0011 C-320): UP while heartbeats arrive; STALE (shown as"
          + " 'Suspected down') at once when the session stream ends without the agent's shutdown"
          + " message, or after 12 s without a heartbeat and without busy evidence; BUSY after 12 s"
          + " without a heartbeat while a long GC pause, a full heap after GC, a high GC time"
          + " share, a stalled watch tick or a heap dump or GC command shows the JVM is paused;"
          + " DOWN 15 s after the stream end, after 20 s without a heartbeat (60 s while BUSY),"
          + " 5 minutes after the agent's shutdown message without a reconnect, or 60 s after a"
          + " server start without a reconnect; WARN while up with a clock offset of 1 s or more,"
          + " drops in the last 5 minutes, the lowest accepted agent version, a disabled module,"
          + " the kill switch on, a configuration hash that differs from the application's"
          + " majority, a leaked-context count in the last 5 minutes or 5 suspected-down or busy"
          + " periods within 10 minutes. state_cause names the cause of STALE, BUSY and DOWN."
          + " Worst first: DOWN > STALE > BUSY > WARN > UP; instances_up counts the instances in UP"
          + " or WARN.";

  private final AppsService apps;
  private final AppScope scope;
  private final TeamDirectory teams;

  public AppsController(AppsService apps, AppScope scope, TeamDirectory teams) {
    this.apps = apps;
    this.scope = scope;
    this.teams = teams;
  }

  /** The applications (14 §4.3). */
  @GetMapping("/api/v1/apps")
  @Operation(
      operationId = "apps_list",
      summary = "Applications",
      description =
          "At most 500 applications by name (meta.truncated when there are more). q is a"
              + " case-insensitive substring of the name (at most 1 KB)."
              + STATE_NOTE)
  @ArgosLimits(rowsMax = AppsService.MAX_APPS)
  @ArgosSource({"postgres:apps", "postgres:instances", "postgres:agent_tokens", "memory:sessions"})
  public ResponseEnvelope<List<AppViews.App>> list(
      @RequestParam(value = "env", required = false) String env,
      @RequestParam(value = "group", required = false) String group,
      @RequestParam(value = "q", required = false) String q,
      @Parameter(
              description =
                  "Team filter (ADR-0010 C-284 (3)): a team id of GET /teams or mine (the caller's teams); keeps the team's applications that the caller may see")
          @RequestParam(value = "team", required = false)
          String team) {
    List<AppRecord> rows = apps.apps(env, group, q, teams.visibility(team));
    boolean truncated = rows.size() > AppsService.MAX_APPS;
    List<AppViews.App> out =
        apps.views(rows.subList(0, Math.min(rows.size(), AppsService.MAX_APPS)));
    return ResponseEnvelope.builder(out).truncated(truncated).build();
  }

  /** One application (14 §4.3). */
  @GetMapping("/api/v1/apps/{appId}")
  @Operation(
      operationId = "apps_get",
      summary = "An application with its settings summary",
      description =
          "404 not_found for an unknown application. kinds lists the transaction kinds recorded"
              + " in the last 7 days (service_stat_1h; null when ClickHouse cannot answer)."
              + STATE_NOTE)
  @ArgosLimits(timeoutS = CatalogRepository.STATEMENT_TIMEOUT_S)
  @ArgosSource({
    "postgres:apps",
    "postgres:instances",
    "postgres:agent_tokens",
    "memory:sessions",
    "service_stat_1h"
  })
  public ResponseEnvelope<AppViews.App> get(@PathVariable("appId") int appId) {
    return ResponseEnvelope.of(apps.appDetail(scope.app(appId)));
  }

  /** The instances of an application (14 §4.3). */
  @GetMapping("/api/v1/apps/{appId}/instances")
  @Operation(
      operationId = "instances_list",
      summary = "The instances of an application",
      description =
          "At most 1,000 instances by name; archived ones only with archived=true. state filters"
              + " by UP, DOWN, STALE, WARN or BUSY. drops_24h is the agent's argos_agent_dropped_total"
              + " increase of the last 24 h (null when the agent reported no such series or"
              + " ClickHouse cannot answer); modules_disabled lists the modules the agent"
              + " reported disabled since it started (null for an instance the server has not"
              + " seen since it started)."
              + STATE_NOTE)
  @ArgosLimits(rowsMax = AppsService.MAX_INSTANCES, timeoutS = 10)
  @ArgosSource({"postgres:instances", "memory:sessions", "metric", "metric_1m"})
  public ResponseEnvelope<List<AppViews.Instance>> instances(
      @PathVariable("appId") int appId,
      @Parameter(description = "UP, DOWN, STALE, WARN or BUSY")
          @RequestParam(value = "state", required = false)
          String state,
      @RequestParam(value = "archived", required = false, defaultValue = "false")
          boolean archived) {
    String wanted =
        state == null || state.isBlank() ? null : state.strip().toUpperCase(Locale.ROOT);
    if (wanted != null && !STATES.contains(wanted)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("state", "unsupported_value");
    }
    AppRecord app = scope.app(appId);
    List<AppViews.Instance> rows = apps.instances(app, archived, wanted);
    boolean truncated = rows.size() > AppsService.MAX_INSTANCES;
    return ResponseEnvelope.builder(rows.stream().limit(AppsService.MAX_INSTANCES).toList())
        .truncated(truncated)
        .build();
  }

  /** One instance (14 §4.3). */
  @GetMapping("/api/v1/instances/{instanceId}")
  @Operation(
      operationId = "instances_get",
      summary = "An instance with all its metadata",
      description = "404 not_found for an unknown instance." + STATE_NOTE)
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:instances", "memory:sessions", "metric", "metric_1m"})
  public ResponseEnvelope<AppViews.Instance> instance(@PathVariable("instanceId") int instanceId) {
    AppScope.Scoped s = scope.instance(instanceId);
    return ResponseEnvelope.of(apps.instance(s.app(), s.instance()));
  }
}
