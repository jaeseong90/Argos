/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts;

import static io.argos.server.api.alerts.AlertRulesController.actor;
import static io.argos.server.api.alerts.AlertRulesController.blankToNull;
import static io.argos.server.api.alerts.AlertRulesController.id;
import static io.argos.server.api.alerts.AlertRulesController.principal;

import io.argos.server.alert.AlertStatusService;
import io.argos.server.alert.MuteService;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.VisibleApps;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.storage.postgres.alert.capture.AlertCaptureRepository;
import io.argos.server.storage.postgres.alert.rule.AlertQueryRepository.EventFilter;
import io.argos.server.storage.postgres.alert.rule.MuteRepository.MuteRow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Alert events, acknowledgements, mutes and statistics: {@code /api/v1/alerts/events*}, {@code
 * /api/v1/alerts/mutes*} and {@code /api/v1/alerts/stats} (14 §4.13, F-S17, F-S26, F-S27). Viewers
 * read the history and the statistics; operators acknowledge and manage mutes (14 §7.1; the mute
 * list is the operators' as 14 §4.13 names it).
 */
@RestController
@RequestMapping("/api/v1/alerts")
public class AlertEventsController {

  /** UTF-8 bytes of a note or reason at most (14 §7.2 사유 1KB). */
  static final int MAX_TEXT_BYTES = 1024;

  /** Characters of a note or reason at most ({@code VARCHAR(512)} columns). */
  static final int MAX_TEXT_CHARS = 512;

  private static final Set<String> STATES =
      Set.of("OK", "PENDING", "FIRING", "ACKED", "RESOLVED", "NO_DATA");
  private static final Set<String> SEVERITIES = Set.of("warn", "critical");

  /** Items of one bulk request at most (ADR-0010 C-285 (4)). */
  static final int MAX_BULK = 100;

  /** The acknowledgement expiries a request may ask for, in hours (C-285 (4)). */
  static final Set<Integer> ACK_HOURS = Set.of(1, 4, 8, 24);

  private final AlertStatusService status;
  private final AlertEngine engine;
  private final MuteService mutes;
  private final AuditService audit;
  private final AlertAccess alertAccess;
  private final TeamDirectory teams;
  private final AlertCaptureRepository captures;

  public AlertEventsController(
      AlertStatusService status,
      AlertEngine engine,
      MuteService mutes,
      AuditService audit,
      AlertAccess alertAccess,
      TeamDirectory teams,
      AlertCaptureRepository captures) {
    this.teams = teams;
    this.captures = captures;
    this.status = status;
    this.engine = engine;
    this.mutes = mutes;
    this.audit = audit;
    this.alertAccess = alertAccess;
  }

  /** The event history. */
  @GetMapping("/events")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_events_list",
      summary = "Alert events",
      description =
          "The state transitions of [from, to) (at most 366 days, the 365-day retention), newest"
              + " first, with the delivery of each event per channel (F-S27; last_error_code is an"
              + " error code, never a response body). delivery=failed keeps the events with a"
              + " failed delivery. Pages of limit (default 100, at most 500) continue with"
              + " cursor = meta.next_cursor. Every application's active alerts are GET"
              + " /overview/alerts. A user who does not see every application also gets the"
              + " events of no application that are linked to an incident of no application of"
              + " one of their teams (ADR-0011 C-339 (8)).")
  @ArgosLimits(rangeMax = "366d", rowsMax = AlertStatusService.MAX_EVENTS_PAGE, timeoutS = 10)
  @ArgosSource({
    "postgres:alert_events",
    "postgres:alert_rules",
    "postgres:notification_deliveries",
    "postgres:incident_alerts"
  })
  public ResponseEnvelope<List<AlertEventDtos.Event>> events(
      @RequestParam("from") String from,
      @RequestParam("to") String to,
      @Parameter(description = "Application id") @RequestParam(value = "app", required = false)
          Integer app,
      @RequestParam(value = "env", required = false) String env,
      @Parameter(description = "warn or critical")
          @RequestParam(value = "severity", required = false)
          String severity,
      @Parameter(description = "OK, PENDING, FIRING, ACKED, RESOLVED or NO_DATA")
          @RequestParam(value = "state", required = false)
          String state,
      @Parameter(description = "Rule id") @RequestParam(value = "rule", required = false)
          String rule,
      @Parameter(description = "failed: only events with a failed delivery")
          @RequestParam(value = "delivery", required = false)
          String delivery,
      @RequestParam(value = "cursor", required = false) String cursor,
      @Parameter(description = "Rows of a page, at most 500 (default 100)")
          @RequestParam(value = "limit", required = false)
          Integer limit,
      @Parameter(
              description =
                  "Team filter (ADR-0010 C-284 (3)): a team id of GET /teams or mine (the caller's"
                      + " teams); keeps the team's applications that the caller may see")
          @RequestParam(value = "team", required = false)
          String team) {
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, AlertStatusService.MAX_EVENTS_RANGE);
    int n =
        QueryLimits.limit(
            "limit",
            limit,
            AlertStatusService.DEFAULT_EVENTS_PAGE,
            AlertStatusService.MAX_EVENTS_PAGE);
    boolean failed = false;
    if (delivery != null && !delivery.isBlank()) {
      if (!"failed".equals(delivery.strip().toLowerCase(Locale.ROOT))) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("delivery", "unsupported_value");
      }
      failed = true;
    }
    UUID ruleId = rule == null || rule.isBlank() ? null : id(rule.strip(), "rule");
    if (app != null) {
      alertAccess.checkApp(app);
    }
    VisibleApps visible = alertAccess.visibility();
    VisibleApps listed = teams.visibility(team);
    EventFilter filter =
        new EventFilter(
            f,
            t,
            app,
            blankToNull(QueryLimits.text("env", env)),
            severity(severity),
            state(state, STATES),
            ruleId,
            failed,
            listed.all() ? null : listed.ids(),
            listed.all() ? null : alertAccess.incidentTeams(team));
    AlertStatusService.EventPage page =
        status.events(filter, QueryLimits.text("cursor", cursor), n);
    List<AlertEventDtos.Event> out = new ArrayList<>(page.events().size());
    Map<UUID, Boolean> rulesSeen = new HashMap<>();
    for (var e : page.events()) {
      boolean showInhibitor =
          visible.all()
              || e.inhibitedByRuleId() == null
              || rulesSeen.computeIfAbsent(e.inhibitedByRuleId(), alertAccess::visibleRule);
      out.add(
          AlertEventDtos.Event.of(
              e,
              page.deliveries().getOrDefault(e.id(), List.of()),
              status.deeplink(e),
              showInhibitor));
    }
    return ResponseEnvelope.builder(out)
        .range(f, t)
        .truncated(page.nextCursor() != null)
        .nextCursor(page.nextCursor())
        .build();
  }

  /** Acknowledges a firing alert. */
  @PostMapping("/events/{eventId}/ack")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.RULE_ACKED)
  @Operation(
      operationId = "alerts_events_ack",
      summary = "Acknowledge a firing alert",
      description =
          "eventId is the FIRING event of the current firing (event_id of the active alert). The"
              + " alert becomes ACKED: renotifications and escalations stop, the RESOLVED"
              + " notification is still sent (F-S26). expires_in_hours (1, 4, 8 or 24; absent:"
              + " never, ADR-0010 C-285 (4)): when the acknowledgement expires and the alert"
              + " still fires it becomes FIRING again with an ACK expired notice. 409"
              + " invalid_state when the alert is not FIRING (already acknowledged or resolved),"
              + " 404 for an unknown event or one the user may not see; an alert of no"
              + " application linked to an incident of no application of one of the user's teams"
              + " counts as seen (ADR-0011 C-339 (8)). note at most 1 KB.")
  public Envelope<AlertEventDtos.Acked> ack(
      @PathVariable("eventId") String eventId,
      @RequestBody(required = false) AlertEventDtos.AckRequest body,
      HttpServletRequest request) {
    UUID id = id(eventId, "eventId");
    String note = body == null ? null : text("note", body.note());
    Instant expiresAt = expiry(body == null ? null : body.expiresInHours());
    ArgosPrincipal p = principal();
    alertAccess.checkActiveEvent(id);
    AlertEngine.AckResult r;
    try {
      r = engine.ack(id, p.userId(), p.username(), note, expiresAt);
    } catch (IllegalStateException e) {
      throw new ApiException(ErrorCode.STARTING);
    }
    switch (r) {
      case NOT_FOUND -> throw new ApiException(ErrorCode.NOT_FOUND);
      case NOT_FIRING ->
          throw new ApiException(ErrorCode.INVALID_STATE, "The alert is not firing")
              .detail("state", "not_firing");
      default -> {}
    }
    ActiveAlert acked =
        status.active().stream().filter(a -> id.equals(a.eventId())).findFirst().orElse(null);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("state", "ACKED");
    after.put("note_chars", note == null ? 0 : note.length());
    if (expiresAt != null) {
      after.put("expires_at", expiresAt.toString());
    }
    audit.record(
        AuditEvent.RULE_ACKED,
        actor(request),
        new Target("alert_event", id.toString(), acked == null ? null : acked.ruleName()),
        AuditResult.success(),
        null,
        after);
    Instant ackedAt = acked != null && acked.ackedAt() != null ? acked.ackedAt() : status.now();
    return Envelope.of(
        new AlertEventDtos.Acked(
            id.toString(),
            "ACKED",
            p.username(),
            AlertViews.millis(ackedAt),
            note,
            AlertViews.millis(expiresAt)));
  }

  /** Takes an acknowledgement back. */
  @PostMapping("/events/{eventId}/unack")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.RULE_UNACKED)
  @Operation(
      operationId = "alerts_events_unack",
      summary = "Take an acknowledgement back",
      description =
          "ADR-0010 C-285 (4): the ACKED alert of eventId (the FIRING event of the current"
              + " firing) becomes FIRING again; renotifications and the escalation clock start"
              + " again from now. No notification is sent. 409 invalid_state when the alert is"
              + " not ACKED, 404 for an unknown or hidden event.")
  public Envelope<AlertEventDtos.Unacked> unack(
      @PathVariable("eventId") String eventId, HttpServletRequest request) {
    UUID id = id(eventId, "eventId");
    alertAccess.checkActiveEvent(id);
    AlertEngine.UnackResult r;
    try {
      r = engine.unack(id);
    } catch (IllegalStateException e) {
      throw new ApiException(ErrorCode.STARTING);
    }
    switch (r) {
      case NOT_FOUND -> throw new ApiException(ErrorCode.NOT_FOUND);
      case NOT_ACKED ->
          throw new ApiException(ErrorCode.INVALID_STATE, "The alert is not acknowledged")
              .detail("state", "not_acked");
      default -> {}
    }
    ActiveAlert a =
        status.active().stream().filter(x -> id.equals(x.eventId())).findFirst().orElse(null);
    audit.record(
        AuditEvent.RULE_UNACKED,
        actor(request),
        new Target("alert_event", id.toString(), a == null ? null : a.ruleName()),
        AuditResult.success(),
        Map.of("state", "ACKED"),
        Map.of("state", "FIRING"));
    return Envelope.of(new AlertEventDtos.Unacked(id.toString(), "FIRING"));
  }

  /** Acknowledges up to 100 active alerts. */
  @PostMapping("/events/bulk-ack")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.RULE_ACKED)
  @Operation(
      operationId = "alerts_events_bulk_ack",
      summary = "Acknowledge several alerts",
      description =
          "ADR-0010 C-285 (4): 1 to 100 event ids of the active list, each acknowledged as POST"
              + " /alerts/events/{eventId}/ack would (one RULE_ACKED per acknowledged alert). The"
              + " answer has one result per id in request order: acked, not_found (unknown or an"
              + " application the user may not see) or not_firing. 400 for more than 100 ids.")
  public Envelope<AlertEventDtos.BulkResult> bulkAck(
      @RequestBody(required = false) AlertEventDtos.BulkAckRequest body,
      HttpServletRequest request) {
    List<UUID> ids = bulkIds(body == null ? null : body.eventIds());
    String note = text("note", body.note());
    Instant expiresAt = expiry(body.expiresInHours());
    ArgosPrincipal p = principal();
    List<AlertEventDtos.BulkItemResult> out = new ArrayList<>();
    for (UUID id : ids) {
      String result;
      try {
        alertAccess.checkActiveEvent(id);
        AlertEngine.AckResult r = engine.ack(id, p.userId(), p.username(), note, expiresAt);
        result =
            switch (r) {
              case ACKED -> "acked";
              case NOT_FOUND -> "not_found";
              case NOT_FIRING -> "not_firing";
            };
      } catch (ApiException e) {
        result = "not_found";
      } catch (IllegalStateException e) {
        throw new ApiException(ErrorCode.STARTING);
      }
      if ("acked".equals(result)) {
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("state", "ACKED");
        after.put("note_chars", note == null ? 0 : note.length());
        after.put("bulk", true);
        if (expiresAt != null) {
          after.put("expires_at", expiresAt.toString());
        }
        audit.record(
            AuditEvent.RULE_ACKED,
            actor(request),
            new Target("alert_event", id.toString(), null),
            AuditResult.success(),
            null,
            after);
      }
      out.add(new AlertEventDtos.BulkItemResult(id.toString(), result, null));
    }
    return Envelope.of(new AlertEventDtos.BulkResult(out));
  }

  /** Mutes up to 100 active alerts. */
  @PostMapping("/events/bulk-mute")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.MUTE_CREATED)
  @Operation(
      operationId = "alerts_events_bulk_mute",
      summary = "Mute several alerts",
      description =
          "ADR-0010 C-285 (4): 1 to 100 event ids of the active list; each gets a one-off mute"
              + " of its rule, application, environment and instance from from (absent: now) to to"
              + " (at most 30 days), as the quick mute of an alert row. Evaluation goes on; only"
              + " the notifications are held (C-285 (2)). The answer has one result per id in"
              + " request order: muted (with mute_id), duplicate (same target as an earlier id),"
              + " not_found (unknown or hidden) or limit_exceeded (200 maintenance windows).")
  public Envelope<AlertEventDtos.BulkResult> bulkMute(
      @RequestBody(required = false) AlertEventDtos.BulkMuteRequest body,
      HttpServletRequest request) {
    List<UUID> ids = bulkIds(body == null ? null : body.eventIds());
    Instant to = QueryLimits.time("to", body.to());
    Instant from =
        body.from() == null || body.from().isBlank()
            ? status.now()
            : QueryLimits.time("from", body.from());
    String reason = text("reason", body.reason());
    ArgosPrincipal p = principal();
    Map<UUID, ActiveAlert> active = new HashMap<>();
    for (ActiveAlert a : status.active()) {
      if (a.eventId() != null) {
        active.put(a.eventId(), a);
      }
    }
    Map<String, String> seen = new HashMap<>();
    List<AlertEventDtos.BulkItemResult> out = new ArrayList<>();
    for (UUID id : ids) {
      ActiveAlert a = active.get(id);
      if (a == null || !alertAccess.visible(a.appId())) {
        out.add(new AlertEventDtos.BulkItemResult(id.toString(), "not_found", null));
        continue;
      }
      Integer instance =
          "instance".equals(a.targetType()) && a.targetId() != null
              ? Integer.valueOf(a.targetId())
              : null;
      String target = a.ruleId() + "|" + a.appId() + "|" + a.env() + "|" + instance;
      if (seen.containsKey(target)) {
        out.add(new AlertEventDtos.BulkItemResult(id.toString(), "duplicate", seen.get(target)));
        continue;
      }
      MuteRow m;
      try {
        m = mutes.create(a.appId(), a.env(), instance, a.ruleId(), from, to, reason, p.userId());
      } catch (ApiException e) {
        if (e.errorCode() == ErrorCode.LIMIT_EXCEEDED) {
          out.add(new AlertEventDtos.BulkItemResult(id.toString(), "limit_exceeded", null));
          continue;
        }
        throw e;
      }
      seen.put(target, m.id().toString());
      recordMuteCreated(request, m, reason);
      out.add(new AlertEventDtos.BulkItemResult(id.toString(), "muted", m.id().toString()));
    }
    return Envelope.of(new AlertEventDtos.BulkResult(out));
  }

  /** The automatic evidence of an alert episode. */
  @GetMapping("/events/{eventId}/captures")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_events_captures",
      summary = "Automatic evidence of an alert",
      description =
          "ADR-0010 C-285 (6): the thread dumps and heap histograms the server requested (actor"
              + " system) when the alert of eventId (its FIRING event) became critical, or why it"
              + " did not (skip_reason). A command's result is GET /commands/{commandId}/result"
              + " (operators; a heap histogram for administrators). 404 for an unknown or hidden"
              + " event. Kept 30 days, as command results.")
  @ArgosLimits(rowsMax = AlertCaptureRepository.MAX_PER_EVENT)
  @ArgosSource({"postgres:alert_event_captures", "postgres:commands"})
  public Envelope<List<AlertEventDtos.Capture>> captures(@PathVariable("eventId") String eventId) {
    UUID id = id(eventId, "eventId");
    var rows = captures.byEvent(id);
    if (rows.isEmpty()) {
      if (!alertAccess.seesAll() && !alertAccess.visibleEvent(id)) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
      return Envelope.of(List.of());
    }
    if (!alertAccess.visible(rows.get(0).appId()) && !alertAccess.visibleEvent(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return Envelope.of(
        rows.stream()
            .map(
                r ->
                    new AlertEventDtos.Capture(
                        r.id().toString(),
                        r.kind(),
                        r.instanceId(),
                        r.instanceName(),
                        r.commandId() == null ? null : r.commandId().toString(),
                        r.commandStatus(),
                        r.skipReason(),
                        AlertViews.millis(r.createdAt())))
            .toList());
  }

  /** The ids of a bulk request: 1 to 100 UUIDs, each once (in request order). */
  static List<UUID> bulkIds(List<String> in) {
    if (in == null || in.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("event_ids", "required");
    }
    if (in.size() > MAX_BULK) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 100 alerts per request")
          .detail("event_ids", "too_many");
    }
    List<UUID> out = new ArrayList<>();
    for (String s : in) {
      UUID id = id(s == null ? "" : s.strip(), "event_ids");
      if (!out.contains(id)) {
        out.add(id);
      }
    }
    return out;
  }

  /** The expiry of {@code hours} from now (1, 4, 8 or 24), or null. */
  Instant expiry(Integer hours) {
    if (hours == null) {
      return null;
    }
    if (!ACK_HOURS.contains(hours)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "expires_in_hours is 1, 4, 8 or 24")
          .detail("expires_in_hours", "unsupported_value");
    }
    return status.now().plus(java.time.Duration.ofHours(hours));
  }

  /** The mutes that have not ended. */
  @GetMapping("/mutes")
  @RequiresRole(Role.OPERATOR)
  @Operation(
      operationId = "alerts_mutes_list",
      summary = "Alert mutes",
      description = "The one-off mutes that have not ended, by start, at most 1,000.")
  @ArgosLimits(rowsMax = 1_000)
  @ArgosSource({"postgres:maintenance_windows"})
  public Envelope<List<AlertEventDtos.Mute>> mutesList() {
    List<MuteRow> rows = mutes.current();
    return Envelope.of(
        rows.stream().filter(alertAccess::visibleMute).map(AlertEventDtos.Mute::of).toList(),
        rows.size() >= 1_000);
  }

  /** Creates a mute. */
  @PostMapping("/mutes")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.MUTE_CREATED)
  @Operation(
      operationId = "alerts_mutes_create",
      summary = "Create an alert mute",
      description =
          "The notifications of every rule matching the target (every target field optional:"
              + " absent matches any) are held between from and to; evaluation and history go on"
              + " and an alert still firing at the end gets one 'still firing after maintenance'"
              + " notice (ADR-0010 C-285 (2): a mute is a one-off maintenance window of origin"
              + " mute). At most 30 days, ending in the future (400 invalid_request otherwise);"
              + " reason at most 1 KB; 400 limit_exceeded beyond 200 maintenance windows.")
  public Envelope<AlertEventDtos.Mute> mutesCreate(
      @RequestBody(required = false) AlertEventDtos.MuteRequest body, HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("from", "required");
    }
    Instant from = QueryLimits.time("from", body.from());
    Instant to = QueryLimits.time("to", body.to());
    AlertEventDtos.MuteTargetRequest target = body.target();
    Integer app = target == null ? null : target.app();
    String env = target == null ? null : blankToNull(QueryLimits.text("target.env", target.env()));
    Integer instance = target == null ? null : target.instance();
    UUID rule =
        target == null || target.rule() == null || target.rule().isBlank()
            ? null
            : id(target.rule().strip(), "target.rule");
    if (env != null && env.length() > 32) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("target.env", "too_long");
    }
    String reason = text("reason", body.reason());
    alertAccess.checkMuteTarget(app, instance, rule);
    MuteRow m = mutes.create(app, env, instance, rule, from, to, reason, principal().userId());
    recordMuteCreated(request, m, reason);
    return Envelope.of(AlertEventDtos.Mute.of(m));
  }

  private void recordMuteCreated(HttpServletRequest request, MuteRow m, String reason) {
    Integer app = m.appId();
    String env = m.env();
    Integer instance = m.instanceId();
    UUID rule = m.ruleId();
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("from", m.startsAt().toString());
    after.put("to", m.endsAt().toString());
    if (app != null) {
      after.put("app_id", app);
    }
    if (env != null) {
      after.put("env", env);
    }
    if (instance != null) {
      after.put("instance_id", instance);
    }
    if (rule != null) {
      after.put("rule_id", rule.toString());
    }
    after.put("reason_chars", reason == null ? 0 : reason.length());
    audit.record(
        AuditEvent.MUTE_CREATED,
        actor(request),
        new Target("mute", m.id().toString(), null),
        AuditResult.success(),
        null,
        after);
  }

  /** Deletes a mute. */
  @DeleteMapping("/mutes/{muteId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.MUTE_DELETED)
  @Operation(operationId = "alerts_mutes_delete", summary = "Delete an alert mute")
  public void mutesDelete(@PathVariable("muteId") String muteId, HttpServletRequest request) {
    UUID id = id(muteId, "muteId");
    if (!alertAccess.seesAll()
        && mutes.current().stream()
            .noneMatch(m -> m.id().equals(id) && alertAccess.visibleMute(m))) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    mutes.delete(id);
    audit.record(
        AuditEvent.MUTE_DELETED,
        actor(request),
        new Target("mute", id.toString(), null),
        AuditResult.success());
  }

  /** The statistics per rule. */
  @GetMapping("/stats")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_stats_get",
      summary = "Alert statistics per rule",
      description =
          "Per rule over the last days (7 or 30): firings (FIRING transitions from a state that"
              + " was not firing), the average firing duration of the resolved alerts, the average"
              + " time from the firing to the acknowledgement and to the resolution, most firings"
              + " first, at most 1,000 rules (finding noisy rules).")
  @ArgosLimits(rangeMax = "30d", rowsMax = 1_000, timeoutS = 10)
  @ArgosSource({"postgres:alert_events", "postgres:alert_rules"})
  public Envelope<List<AlertEventDtos.RuleStats>> stats(
      @Parameter(description = "7 (default) or 30") @RequestParam(value = "days", required = false)
          Integer days,
      @Parameter(description = "Application id") @RequestParam(value = "app", required = false)
          Integer app) {
    int d = days == null ? 7 : days;
    if (d != 7 && d != 30) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "days is 7 or 30")
          .detail("days", "unsupported_value");
    }
    if (app != null) {
      alertAccess.checkApp(app);
    }
    VisibleApps visible = alertAccess.visibility();
    var rows = status.stats(d, app, visible.all() ? null : visible.ids());
    return Envelope.of(
        rows.stream().map(AlertEventDtos.RuleStats::of).toList(), rows.size() >= 1_000);
  }

  /** A severity filter value, or null. */
  static String severity(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String v = value.strip().toLowerCase(Locale.ROOT);
    if (!SEVERITIES.contains(v)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("severity", "unsupported_value");
    }
    return v;
  }

  /** A state filter value, or null. */
  static String state(String value, Set<String> allowed) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String v = value.strip().toUpperCase(Locale.ROOT);
    if (!allowed.contains(v)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("state", "unsupported_value");
    }
    return v;
  }

  /** A note or reason: at most 1 KB and 512 characters; blank is none. */
  static String text(String field, String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    if (value.length() > MAX_TEXT_CHARS
        || value.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "The text is longer than allowed")
          .detail(field, "too_long");
    }
    return value;
  }
}
