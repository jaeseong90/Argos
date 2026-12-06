/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.slos;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.slo.SloMath;
import io.argos.server.slo.SloRequests;
import io.argos.server.slo.SloService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Service level objectives: {@code /api/v1/slos} (ADR-0010 C-285 (9); 14 §4.21, 15 §9.19). Viewers
 * read; operators create, change and delete SLOs and create their burn-rate alert rules (16 §7.10).
 * An SLO belongs to its application: an application the caller may not see answers 404 {@code
 * not_found} for its SLOs and the {@code app} filter, and lists leave them out (AppAccessPolicy, 16
 * §7.11, C-276). Changes are audited ({@code SLO_CREATED}, {@code SLO_CHANGED}, {@code
 * SLO_DELETED}; the rules made or deleted here {@code RULE_CREATED}, {@code RULE_DELETED}).
 */
@RestController
@RequestMapping("/api/v1/slos")
public class SlosController {

  private final SloService slos;
  private final AppAccessPolicy access;
  private final Clock clock;

  public SlosController(SloService slos, AppAccessPolicy access, Clock clock) {
    this.slos = slos;
    this.access = access;
    this.clock = clock;
  }

  /** The SLOs the caller may see, worst status first. */
  @GetMapping
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "slos_list",
      summary = "SLOs",
      description =
          "The SLOs of the applications the caller may see with their status (computed every"
              + " minute from the minute and hour rollups), exhausted first, then at risk, healthy"
              + " and no data. app: one application's (404 for an application the caller may not"
              + " see); team: a team id of GET /teams or mine, keeps the SLOs owned by the team(s)"
              + " or of their services (ADR-0010 C-284 (3)); state: one status. At most 500"
              + " (meta.truncated).")
  @ArgosLimits(rowsMax = SloService.MAX_SLOS, timeoutS = 10)
  @ArgosSource({
    "postgres:slos",
    "app_stat_1m",
    "app_stat_1h",
    "service_stat_1m",
    "service_stat_1h"
  })
  public Envelope<List<SloDtos.Slo>> list(
      @Parameter(description = "Only this application's SLOs")
          @RequestParam(value = "app", required = false)
          @Nullable Integer app,
      @Parameter(
              description =
                  "Team filter (ADR-0010 C-284 (3)): a team id of GET /teams or mine; SLOs owned by"
                      + " the team(s) or of their services")
          @RequestParam(value = "team", required = false)
          @Nullable String team,
      @Parameter(schema = @Schema(allowableValues = {"healthy", "at_risk", "exhausted", "no_data"}))
          @RequestParam(value = "state", required = false)
          @Nullable String state) {
    ArgosPrincipal p = principal();
    if (app != null) {
      access.check(p, app);
    }
    SloService.Listing listing = slos.list(p, app, team, state(state));
    Instant now = clock.instant();
    return Envelope.of(
        listing.rows().stream().map(v -> SloDtos.Slo.of(v, now)).toList(), listing.truncated());
  }

  /** Creates an SLO. */
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.SLO_CREATED)
  @Operation(
      operationId = "slos_create",
      summary = "Create an SLO",
      description =
          "HTTP requests of an application or one of its services (batch jobs excluded). 400"
              + " invalid_request with one detail per invalid field (unknown fields included),"
              + " limit_exceeded (detail slos: too_many above 500, too_many_for_app above 50 per"
              + " application); 404 for an application the caller may not see; 409 already_exists"
              + " for a name the application's SLOs have (ignoring case).")
  public Envelope<SloDtos.Slo> create(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = SloDtos.Request.class)))
          @RequestBody(required = false)
          @Nullable JsonNode body,
      HttpServletRequest request) {
    ArgosPrincipal p = principal();
    SloRequests.Draft draft = SloRequests.parse(body);
    access.check(p, draft.appId());
    return Envelope.of(SloDtos.Slo.of(slos.create(p, draft, request), clock.instant()));
  }

  /** One SLO with its alert rules. */
  @GetMapping("/{sloId}")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "slos_get",
      summary = "One SLO",
      description =
          "The SLO with its status, its alert rules (target type slo) and, for a latency SLI, the"
              + " Apdex T in force now. 404 when it does not exist or its application is hidden.")
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"postgres:slos", "postgres:alert_rules", "app_stat_1m", "service_stat_1m"})
  public Envelope<SloDtos.Detail> get(@PathVariable("sloId") String sloId) {
    return Envelope.of(SloDtos.Detail.of(slos.get(principal(), id(sloId)), clock.instant()));
  }

  /** The hourly charts of the SLO window. */
  @GetMapping("/{sloId}/series")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "slos_series",
      summary = "SLO charts",
      description =
          "One point per hour of the SLO window (7, 28 or 30 days and the current hour): requests,"
              + " bad requests, the hour's SLI and the budget left after the hour (cumulated from"
              + " the window start over the bad requests the whole window allows). Read from the"
              + " hour rollup, the current hour from the minute rollup.")
  @ArgosLimits(rangeMax = "30d", rowsMax = SloService.MAX_SERIES_POINTS, timeoutS = 10)
  @ArgosSource({"app_stat_1h", "app_stat_1m", "service_stat_1h", "service_stat_1m"})
  public Envelope<SloDtos.Series> series(@PathVariable("sloId") String sloId) {
    return Envelope.of(SloDtos.Series.of(slos.series(principal(), id(sloId))));
  }

  /** Replaces an SLO. */
  @PutMapping("/{sloId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.SLO_CHANGED)
  @Operation(
      operationId = "slos_update",
      summary = "Replace an SLO",
      description =
          "The whole SLO; the application cannot change (400 app_id: immutable). Validation as"
              + " for create; 400 target_percent: rule_threshold_above_max_burn_rate when a"
              + " burn-rate alert rule of the SLO would exceed the new maximum burn rate.")
  public Envelope<SloDtos.Slo> update(
      @PathVariable("sloId") String sloId,
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = SloDtos.Request.class)))
          @RequestBody(required = false)
          @Nullable JsonNode body,
      HttpServletRequest request) {
    long id = id(sloId);
    SloRequests.Draft draft = SloRequests.parse(body);
    return Envelope.of(
        SloDtos.Slo.of(slos.update(principal(), id, draft, request), clock.instant()));
  }

  /** Deletes an SLO and its alert rules. */
  @DeleteMapping("/{sloId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit({AuditEvent.SLO_DELETED, AuditEvent.RULE_DELETED})
  @Operation(
      operationId = "slos_delete",
      summary = "Delete an SLO",
      description =
          "Deletes the SLO and its alert rules (soft, as DELETE /alerts/rules/{ruleId}: their"
              + " active alerts resolve, their events stay readable).")
  public void delete(@PathVariable("sloId") String sloId, HttpServletRequest request) {
    slos.delete(principal(), id(sloId), request);
  }

  /** Creates the fast and slow burn-rate alert rules of an SLO. */
  @PostMapping("/{sloId}/alert-rules")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.RULE_CREATED)
  @Operation(
      operationId = "slos_alert_rules_create",
      summary = "Create the burn-rate alert rules of an SLO",
      description =
          "Two rules through the rules API (validation, history, engine reload): fast (metric"
              + " slo_burn_rate, window 1h with its 5-minute short window, critical above 14.4) and"
              + " slow (window 6h with 30 minutes, warn above 6), no channels (add them to the rules"
              + " or route by notification policies and team settings). A rule is skipped when the"
              + " SLO has a burn-rate rule of that window (exists) or the threshold exceeds the"
              + " maximum burn rate 1 / (1 - target) (threshold_above_max_burn_rate).")
  public Envelope<SloDtos.RuleCreation> createAlertRules(
      @PathVariable("sloId") String sloId, HttpServletRequest request) {
    return Envelope.of(
        SloDtos.RuleCreation.of(slos.createAlertRules(principal(), id(sloId), request)));
  }

  private static SloMath.@Nullable State state(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    for (SloMath.State s : SloMath.State.values()) {
      if (s.wire().equals(value.strip().toLowerCase(Locale.ROOT))) {
        return s;
      }
    }
    throw new ApiException(ErrorCode.FILTER_INVALID).detail("state", "unsupported_value");
  }

  /** An SLO id; anything but a positive decimal cannot name one (404). */
  static long id(String text) {
    if (text == null || !text.matches("[0-9]{1,18}")) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    long id = Long.parseLong(text);
    if (id <= 0) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return id;
  }

  static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
