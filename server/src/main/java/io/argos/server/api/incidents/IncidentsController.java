/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.incidents;

import io.argos.server.api.Envelope;
import io.argos.server.api.databases.DbmIncidentTimeline;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.incident.IncidentRules;
import io.argos.server.incident.IncidentService;
import io.argos.server.incident.IncidentTimeline;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Incidents: {@code /api/v1/incidents*} (14 §4.22, ADR-0010 C-285 (8)). Viewers read, operators
 * declare, change, write notes and link alerts, administrators delete (16 §7.10). An incident is
 * visible to a user who may see at least one of its applications; one without an application to
 * users of the {@code all} scope; anything else answers 404 {@code not_found} (C-276).
 */
@RestController
@RequestMapping("/api/v1/incidents")
public class IncidentsController {

  private static final Set<String> STATUSES = Set.of("active", "stable", "resolved", "open");

  /** The media type of the postmortem download. */
  static final MediaType MARKDOWN = new MediaType("text", "markdown", StandardCharsets.UTF_8);

  private final IncidentService service;
  private final AppAccessPolicy access;
  private final ObjectProvider<DbmIncidentTimeline> databases;

  public IncidentsController(
      IncidentService service,
      AppAccessPolicy access,
      ObjectProvider<DbmIncidentTimeline> databases) {
    this.service = service;
    this.access = access;
    this.databases = databases;
  }

  // --- list
  // ---------------------------------------------------------------------------------------

  /** The incidents the caller may see. */
  @GetMapping
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_list",
      summary = "Incidents",
      description =
          "The incidents the caller may see (one of their applications visible; incidents without"
              + " an application for the all scope only), newest start first. status is a comma"
              + " list of active, stable, resolved and open (active and stable). Pages of limit"
              + " (default 50, at most 200) continue with cursor = meta.next_cursor.")
  @ArgosLimits(rowsMax = IncidentService.MAX_PAGE, timeoutS = 10)
  @ArgosSource({"postgres:incidents", "postgres:incident_apps"})
  public ResponseEnvelope<List<IncidentDtos.Summary>> list(
      @Parameter(description = "Comma list of active, stable, resolved, open")
          @RequestParam(value = "status", required = false)
          String status,
      @Parameter(description = "SEV1, SEV2, SEV3 or SEV4")
          @RequestParam(value = "severity", required = false)
          String severity,
      @Parameter(description = "Application id: incidents that link it")
          @RequestParam(value = "app", required = false)
          Integer app,
      @Parameter(
              description =
                  "Team filter (ADR-0010 C-284 (3)): a team id of GET /teams or mine; keeps the"
                      + " incidents of the team's applications the caller may see")
          @RequestParam(value = "team", required = false)
          String team,
      @Parameter(description = "Incidents started at or after (ISO-8601)")
          @RequestParam(value = "from", required = false)
          String from,
      @Parameter(description = "Incidents started before (ISO-8601)")
          @RequestParam(value = "to", required = false)
          String to,
      @Parameter(description = "Incidents that link this alert event")
          @RequestParam(value = "alert_event", required = false)
          String alertEvent,
      @RequestParam(value = "cursor", required = false) String cursor,
      @Parameter(description = "Rows of a page, at most 200 (default 50)")
          @RequestParam(value = "limit", required = false)
          Integer limit) {
    ArgosPrincipal p = principal();
    if (app != null) {
      access.check(p, app);
    }
    Set<String> statuses = statuses(status);
    String sev = severity == null || severity.isBlank() ? null : filterSeverity(severity);
    Instant f = QueryLimits.optionalTime("from", from);
    Instant t = QueryLimits.optionalTime("to", to);
    UUID event =
        alertEvent == null || alertEvent.isBlank() ? null : uuid(alertEvent.strip(), "alert_event");
    int n =
        QueryLimits.limit("limit", limit, IncidentService.DEFAULT_PAGE, IncidentService.MAX_PAGE);
    IncidentService.Page page =
        service.list(
            p,
            new IncidentService.ListQuery(
                statuses, sev, app, blankToNull(team), f, t, event, cursor, n));
    return ResponseEnvelope.builder(page.items().stream().map(IncidentDtos.Summary::of).toList())
        .truncated(page.nextCursor() != null)
        .nextCursor(page.nextCursor())
        .build();
  }

  /** The list header numbers. */
  @GetMapping("/stats")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_stats_get",
      summary = "Incident statistics",
      description =
          "Of the incidents the caller may see (with the team filter): incidents per severity"
              + " started in the last 30 and 90 days, the mean time from start to resolution of the"
              + " resolved ones, and the active and stable incidents now.")
  @ArgosLimits(rangeMax = "90d", rowsMax = 4, timeoutS = 10)
  @ArgosSource({"postgres:incidents", "postgres:incident_apps"})
  public Envelope<IncidentDtos.StatsView> stats(
      @Parameter(description = "Team filter (ADR-0010 C-284 (3)): a team id or mine")
          @RequestParam(value = "team", required = false)
          String team) {
    return Envelope.of(IncidentDtos.StatsView.of(service.stats(principal(), blankToNull(team))));
  }

  /** The open incidents the caller may see (the shell count). */
  @GetMapping("/open-count")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_open_count_get",
      summary = "Open incident count",
      description =
          "The active and stable incidents the caller may see now (the count of the top bar; no"
              + " team filter, so that a filtered view never hides an outage).")
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"postgres:incidents", "postgres:incident_apps"})
  public Envelope<IncidentDtos.OpenCount> openCount() {
    int[] c = service.openCounts(principal());
    return Envelope.of(new IncidentDtos.OpenCount(c[0], c[1]));
  }

  /** The users who may lead an incident. */
  @GetMapping("/commanders")
  @RequiresRole(Role.OPERATOR)
  @Operation(
      operationId = "incidents_commanders_list",
      summary = "Incident commanders",
      description =
          "Enabled operators and administrators by name (at most 2,000): who may lead an"
              + " incident. A commander must also see one of the incident's applications.")
  @ArgosLimits(rowsMax = IncidentService.MAX_COMMANDERS, timeoutS = 10)
  @ArgosSource({"postgres:users"})
  public Envelope<List<IncidentDtos.Commander>> commanders() {
    var users = service.commanders();
    return Envelope.of(
        users.stream().map(IncidentDtos.Commander::of).toList(),
        users.size() >= IncidentService.MAX_COMMANDERS);
  }

  // --- one incident
  // -------------------------------------------------------------------------------

  /** Declares an incident. */
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.INCIDENT_DECLARED)
  @Operation(
      operationId = "incidents_create",
      summary = "Declare an incident",
      description =
          "title 1 to 200 characters, severity SEV1 to SEV4, at most 20 applications the caller may"
              + " see (404 not_found otherwise; none needs the all scope: 403 forbidden), commander"
              + " (default the caller: an enabled operator or administrator who sees one of the"
              + " applications), at most 10 channels to notify. With alert_event_id the alert is"
              + " linked and title, severity (critical SEV2, warn SEV3), application and start"
              + " default from it. The declaration is notified to the channels and to the teams"
              + " owning the applications. 400 limit_exceeded (incidents: too_many_open) at 100"
              + " open incidents.")
  public Envelope<IncidentDtos.Detail> create(
      @RequestBody(required = false) IncidentDtos.DeclareRequest body, HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The incident is invalid")
          .detail("title", "required");
    }
    ArgosPrincipal p = principal();
    IncidentService.Declaration d =
        new IncidentService.Declaration(
            body.title(),
            body.severity(),
            body.appIds(),
            body.commanderId() == null || body.commanderId().isBlank()
                ? null
                : uuid(body.commanderId().strip(), "commander_id"),
            QueryLimits.optionalTime("started_at", body.startedAt()),
            body.impact(),
            QueryLimits.optionalTime("customer_impact_start", body.customerImpactStart()),
            QueryLimits.optionalTime("customer_impact_end", body.customerImpactEnd()),
            uuids(body.channelIds(), "channel_ids"),
            body.alertEventId() == null || body.alertEventId().isBlank()
                ? null
                : uuid(body.alertEventId().strip(), "alert_event_id"));
    return Envelope.of(IncidentDtos.Detail.of(service.declare(p, Actor.user(p, request), d)));
  }

  /** One incident. */
  @GetMapping("/{incidentId}")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_get",
      summary = "One incident",
      description = "With its texts. 404 not_found when it does not exist or is not visible.")
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"postgres:incidents", "postgres:incident_apps", "postgres:incident_channels"})
  public Envelope<IncidentDtos.Detail> get(@PathVariable("incidentId") String incidentId) {
    return Envelope.of(IncidentDtos.Detail.of(service.get(principal(), id(incidentId))));
  }

  /** Changes an incident. */
  @PatchMapping("/{incidentId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.INCIDENT_UPDATED)
  @Operation(
      operationId = "incidents_update",
      summary = "Change an incident",
      description =
          "Absent fields keep their values; an empty string clears an optional text or time."
              + " status: active and stable go to each other and to resolved; resolved goes back"
              + " to active within 7 days (409 invalid_state status: reopen_window_passed, resolved"
              + " to stable status: not_allowed, a concurrent change status: conflict). app_ids"
              + " replaces the applications the caller may see (the hidden ones stay). Status and"
              + " severity changes are notified like the declaration.")
  public Envelope<IncidentDtos.Detail> update(
      @PathVariable("incidentId") String incidentId,
      @RequestBody(required = false) IncidentDtos.UpdateRequest body,
      HttpServletRequest request) {
    UUID id = id(incidentId);
    ArgosPrincipal p = principal();
    IncidentDtos.UpdateRequest b =
        body == null
            ? new IncidentDtos.UpdateRequest(
                null, null, null, null, null, null, null, null, null, null, null, null, null)
            : body;
    boolean clearStart = b.customerImpactStart() != null && b.customerImpactStart().isBlank();
    boolean clearEnd = b.customerImpactEnd() != null && b.customerImpactEnd().isBlank();
    IncidentService.Update u =
        new IncidentService.Update(
            b.title(),
            b.severity(),
            b.status(),
            b.commanderId() == null || b.commanderId().isBlank()
                ? null
                : uuid(b.commanderId().strip(), "commander_id"),
            QueryLimits.optionalTime("started_at", b.startedAt()),
            b.impact(),
            clearStart
                ? null
                : QueryLimits.optionalTime("customer_impact_start", b.customerImpactStart()),
            clearStart,
            clearEnd
                ? null
                : QueryLimits.optionalTime("customer_impact_end", b.customerImpactEnd()),
            clearEnd,
            b.summary(),
            b.rootCause(),
            b.postmortem(),
            b.appIds(),
            b.channelIds() == null ? null : uuids(b.channelIds(), "channel_ids"));
    return Envelope.of(IncidentDtos.Detail.of(service.update(p, Actor.user(p, request), id, u)));
  }

  /** Deletes an incident. */
  @DeleteMapping("/{incidentId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.ADMIN)
  @ArgosAudit(AuditEvent.INCIDENT_DELETED)
  @Operation(
      operationId = "incidents_delete",
      summary = "Delete an incident",
      description = "Administrators only; its notes and links go with it.")
  public void delete(@PathVariable("incidentId") String incidentId, HttpServletRequest request) {
    ArgosPrincipal p = principal();
    service.delete(p, Actor.user(p, request), id(incidentId));
  }

  // --- timeline and notes
  // -------------------------------------------------------------------------

  /** The merged timeline. */
  @GetMapping("/{incidentId}/timeline")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_timeline_get",
      summary = "Incident timeline",
      description =
          "In time order: notes and the incident's own changes, with, read-only, the transitions"
              + " of its linked alerts, the events of its applications and of the server, the"
              + " commands sent to their instances (type, actor and status only, never a result)"
              + " and the evidence captured at a critical firing, in [start - 30 min, resolution"
              + " (or now) + 10 min] (meta.range_from, range_to), as far as the caller may see the"
              + " applications; type database: the changes of the databases the applications"
              + " call and the linked alerts name, as far as the caller may see them (at most 20):"
              + " role_change, plan_cost_change, aws_event, setting_change, deadlock and the alert"
              + " transitions of database metric groups (kind alert), with the database's name as"
              + " title (docs/26 section 2.4). At most 5,000 entries (meta.truncated).")
  @ArgosLimits(rangeMax = "31d", rowsMax = 5_000, timeoutS = 10)
  @ArgosSource({
    "postgres:incident_timeline",
    "postgres:alert_events",
    "postgres:events",
    "postgres:commands",
    "postgres:alert_event_captures",
    "postgres:dbm_events",
    "postgres:dbm_settings_history",
    "dbm_deadlock"
  })
  public ResponseEnvelope<List<IncidentDtos.TimelineEntry>> timeline(
      @PathVariable("incidentId") String incidentId) {
    ArgosPrincipal p = principal();
    UUID id = id(incidentId);
    IncidentService.TimelineView t = service.timeline(p, id);
    List<IncidentTimeline.Entry> entries = t.entries();
    boolean truncated = t.truncated();
    DbmIncidentTimeline db = databases.getIfAvailable();
    if (db != null) {
      List<Integer> apps = new ArrayList<>();
      service.get(p, id).apps().forEach(a -> apps.add(a.id()));
      DbmIncidentTimeline.Result rows =
          db.rows(p, id, apps, t.window().from(), t.window().to(), entries);
      if (!rows.rows().isEmpty()) {
        List<IncidentTimeline.Entry> merged = new ArrayList<>(entries);
        merged.addAll(rows.rows());
        merged.sort(
            Comparator.comparing(IncidentTimeline.Entry::ts)
                .thenComparingInt(e -> IncidentTimeline.TYPES.indexOf(e.type()))
                .thenComparing(IncidentTimeline.Entry::id));
        if (merged.size() > IncidentTimeline.MAX_ENTRIES) {
          merged = List.copyOf(merged.subList(0, IncidentTimeline.MAX_ENTRIES));
          truncated = true;
        }
        entries = merged;
      }
      truncated |= rows.truncated();
    }
    List<IncidentDtos.TimelineEntry> out = new ArrayList<>(entries.size());
    entries.forEach(e -> out.add(IncidentDtos.TimelineEntry.of(e, t.appNames())));
    return ResponseEnvelope.builder(out)
        .range(t.window().from(), t.window().to())
        .truncated(truncated)
        .build();
  }

  /** Adds a note. */
  @PostMapping("/{incidentId}/notes")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.INCIDENT_UPDATED)
  @Operation(
      operationId = "incidents_notes_create",
      summary = "Add an incident note",
      description =
          "text 1 to 4,000 characters (plain text); ts defaults to now and may go back to 24 hours"
              + " before the incident's start. 400 limit_exceeded (notes: too_many) at 1,000"
              + " notes.")
  public Envelope<IncidentDtos.TimelineEntry> addNote(
      @PathVariable("incidentId") String incidentId,
      @RequestBody(required = false) IncidentDtos.NoteRequest body,
      HttpServletRequest request) {
    UUID id = id(incidentId);
    ArgosPrincipal p = principal();
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The note is invalid")
          .detail("text", "required");
    }
    var row =
        service.addNote(
            p, Actor.user(p, request), id, body.text(), QueryLimits.optionalTime("ts", body.ts()));
    IncidentDtos.TimelineEntry entry = IncidentDtos.TimelineEntry.note(row);
    return Envelope.of(entry);
  }

  /** Deletes a note. */
  @DeleteMapping("/{incidentId}/notes/{noteId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.INCIDENT_UPDATED)
  @Operation(
      operationId = "incidents_notes_delete",
      summary = "Delete an incident note",
      description = "Its author or an administrator (403 not_owner otherwise).")
  public void deleteNote(
      @PathVariable("incidentId") String incidentId,
      @PathVariable("noteId") String noteId,
      HttpServletRequest request) {
    UUID id = id(incidentId);
    UUID note = uuid(noteId, "noteId");
    ArgosPrincipal p = principal();
    service.deleteNote(p, Actor.user(p, request), id, note);
  }

  // --- linked alerts
  // ------------------------------------------------------------------------------

  /** The linked alerts. */
  @GetMapping("/{incidentId}/alerts")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_alerts_list",
      summary = "Linked alerts",
      description =
          "The alerts linked to the incident that the caller may see, oldest first (at most 500),"
              + " with the state of their last transition. auto: linked by the server.")
  @ArgosLimits(rowsMax = IncidentRules.MAX_ALERTS, timeoutS = 10)
  @ArgosSource({"postgres:incident_alerts", "postgres:alert_events", "postgres:alert_rules"})
  public Envelope<List<IncidentDtos.LinkedAlert>> alerts(
      @PathVariable("incidentId") String incidentId) {
    return Envelope.of(
        service.alerts(principal(), id(incidentId)).stream()
            .map(IncidentDtos.LinkedAlert::of)
            .toList());
  }

  /** Links an alert. */
  @PostMapping("/{incidentId}/alerts")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.INCIDENT_UPDATED)
  @Operation(
      operationId = "incidents_alerts_attach",
      summary = "Link an alert",
      description =
          "event_id of the alert history (404 when the caller may not see it); linking an alert"
              + " twice changes nothing. 400 limit_exceeded (alerts: too_many) at 500.")
  public void attach(
      @PathVariable("incidentId") String incidentId,
      @RequestBody(required = false) IncidentDtos.AttachRequest body,
      HttpServletRequest request) {
    UUID id = id(incidentId);
    if (body == null || body.eventId() == null || body.eventId().isBlank()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The alert is required")
          .detail("event_id", "required");
    }
    ArgosPrincipal p = principal();
    service.attach(p, Actor.user(p, request), id, uuid(body.eventId().strip(), "event_id"));
  }

  /** Unlinks an alert. */
  @DeleteMapping("/{incidentId}/alerts/{eventId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.INCIDENT_UPDATED)
  @Operation(operationId = "incidents_alerts_detach", summary = "Unlink an alert")
  public void detach(
      @PathVariable("incidentId") String incidentId,
      @PathVariable("eventId") String eventId,
      HttpServletRequest request) {
    UUID id = id(incidentId);
    UUID event = uuid(eventId, "eventId");
    ArgosPrincipal p = principal();
    service.detach(p, Actor.user(p, request), id, event);
  }

  // --- what changed and postmortem
  // ----------------------------------------------------------------

  /** What changed in the hour before the start. */
  @GetMapping("/{incidentId}/changes")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_changes_list",
      summary = "What changed before an incident",
      description =
          "Concrete changes of the 60 minutes before the incident's start, nearest first:"
              + " deployments, configuration changes, kill switches, agent restarts, instances"
              + " that went DOWN, emergency retention drops and disk alerts of its applications"
              + " the caller may see (server disk alerts for the all scope). Symptoms such as"
              + " response time or errors are never listed. At most 200.")
  @ArgosLimits(rangeMax = "1h", rowsMax = 200, timeoutS = 10)
  @ArgosSource({"postgres:events", "postgres:alert_events", "postgres:alert_rules"})
  public ResponseEnvelope<List<IncidentDtos.ChangeView>> changes(
      @PathVariable("incidentId") String incidentId) {
    IncidentService.ChangesView c = service.changes(principal(), id(incidentId));
    List<IncidentDtos.ChangeView> out = new ArrayList<>();
    c.changes().forEach(x -> out.add(IncidentDtos.ChangeView.of(x, c.appNames())));
    return ResponseEnvelope.builder(out)
        .range(c.window().from(), c.window().to())
        .truncated(c.truncated())
        .build();
  }

  /** The postmortem draft for the editor. */
  @GetMapping("/{incidentId}/postmortem/draft")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_postmortem_draft_get",
      summary = "Postmortem draft",
      description =
          "A draft from the incident's fields, a summary of its timeline, its linked alerts and"
              + " the changes before it (plain text with Markdown headings), for the editor. It"
              + " holds operator text, server sentences and names only, never collected text.")
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"postgres:incidents", "postgres:incident_timeline", "postgres:alert_events"})
  public Envelope<IncidentDtos.Draft> postmortemDraft(
      @PathVariable("incidentId") String incidentId) {
    return Envelope.of(
        new IncidentDtos.Draft(service.postmortemDraft(principal(), id(incidentId))));
  }

  /** The Markdown document of the incident. */
  @GetMapping("/{incidentId}/postmortem.md")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "incidents_postmortem_download",
      summary = "Download the postmortem",
      description =
          "The incident as a Markdown document (text/markdown, Content-Disposition attachment"
              + " INC-<n>-postmortem.md, Cache-Control no-store): fields, texts, the postmortem (or"
              + " its draft), timeline summary, linked alerts and changes. Angle brackets are"
              + " escaped.",
      responses =
          @ApiResponse(
              responseCode = "200",
              description = "The Markdown document",
              content = @Content(mediaType = "text/markdown", schema = @Schema(type = "string"))))
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"postgres:incidents", "postgres:incident_timeline", "postgres:alert_events"})
  public void postmortemDownload(
      @PathVariable("incidentId") String incidentId, HttpServletResponse response)
      throws IOException {
    ArgosPrincipal p = principal();
    UUID id = id(incidentId);
    byte[] markdown = service.postmortemMarkdown(p, id).getBytes(StandardCharsets.UTF_8);
    String file = service.name(p, id) + "-postmortem.md";
    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType(MARKDOWN.toString());
    response.setHeader(
        HttpHeaders.CONTENT_DISPOSITION,
        ContentDisposition.attachment().filename(file, StandardCharsets.UTF_8).build().toString());
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.setContentLength(markdown.length);
    response.getOutputStream().write(markdown);
  }

  // --- helpers
  // ------------------------------------------------------------------------------------

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  private static UUID id(String text) {
    return uuid(text, "incidentId");
  }

  private static UUID uuid(String text, String field) {
    return ObjectAccessPolicy.requireUuidV4(text, field);
  }

  private static @Nullable List<UUID> uuids(@Nullable List<String> values, String field) {
    if (values == null) {
      return null;
    }
    if (values.size() > 100) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail(field, "too_many");
    }
    List<UUID> out = new ArrayList<>();
    for (String v : values) {
      if (v == null || v.isBlank()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid_value");
      }
      out.add(uuid(v.strip(), field));
    }
    return out;
  }

  private static Set<String> statuses(@Nullable String value) {
    Set<String> out = new LinkedHashSet<>();
    if (value == null || value.isBlank()) {
      return out;
    }
    for (String s : value.split(",", -1)) {
      String v = s.strip().toLowerCase(Locale.ROOT);
      if (!STATUSES.contains(v)) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("status", "unsupported_value");
      }
      out.add(v);
    }
    return out;
  }

  private static String filterSeverity(String value) {
    try {
      return IncidentRules.Severity.parse("severity", value).name();
    } catch (ApiException e) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("severity", "unsupported_value");
    }
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }
}
