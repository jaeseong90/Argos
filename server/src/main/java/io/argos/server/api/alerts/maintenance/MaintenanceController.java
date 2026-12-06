/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.maintenance;

import io.argos.server.alert.maintenance.MaintenanceService;
import io.argos.server.alert.maintenance.MaintenanceWindow;
import io.argos.server.api.Envelope;
import io.argos.server.api.alerts.AlertAccess;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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

/**
 * Maintenance windows (ADR-0010 C-285 (2), 14 §4.13): {@code /api/v1/alerts/maintenance*}. Viewers
 * read the windows they may see; operators create, change, end and delete them when they may see
 * every application in scope ({@code all_apps} needs the {@code all} scope). While a window covers
 * an alert, the engine keeps evaluating and recording it and holds only its notifications.
 */
@RestController
@RequestMapping("/api/v1/alerts/maintenance")
public class MaintenanceController {

  private static final Set<String> STATUSES = Set.of("active", "upcoming", "recurring", "past");

  private final MaintenanceService service;
  private final AlertAccess access;
  private final AuditService audit;

  public MaintenanceController(MaintenanceService service, AlertAccess access, AuditService audit) {
    this.service = service;
    this.access = access;
    this.audit = audit;
  }

  /** The windows. */
  @GetMapping
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_maintenance_list",
      summary = "Maintenance windows",
      description =
          "Every maintenance window the user may see (a listed user: windows whose applications"
              + " in scope are all visible, never an all_apps window), with its status (active,"
              + " upcoming, recurring, past), the running, next and last occurrence. status"
              + " filters. Past windows are kept 30 days. At most 200 windows exist.")
  @ArgosLimits(rowsMax = MaintenanceService.MAX_WINDOWS)
  @ArgosSource({"postgres:maintenance_windows"})
  public Envelope<List<MaintenanceDtos.Window>> list(
      @Parameter(description = "active, upcoming, recurring or past")
          @RequestParam(value = "status", required = false)
          String status) {
    String filter = status == null || status.isBlank() ? null : status.strip();
    if (filter != null && !STATUSES.contains(filter)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("status", "unsupported_value");
    }
    Instant now = service.now();
    List<MaintenanceDtos.Window> out =
        service.list().stream()
            .filter(w -> access.visibleWindow(w, resolved(w)))
            .map(w -> MaintenanceDtos.Window.of(w, now, service.zone()))
            .filter(w -> filter == null || filter.equals(w.status()))
            .toList();
    return Envelope.of(out);
  }

  /** One window. */
  @GetMapping("/{windowId}")
  @RequiresRole(Role.VIEWER)
  @Operation(operationId = "alerts_maintenance_get", summary = "A maintenance window")
  @ArgosLimits(rowsMax = 1)
  @ArgosSource({"postgres:maintenance_windows"})
  public Envelope<MaintenanceDtos.Window> get(@PathVariable("windowId") String windowId) {
    MaintenanceWindow w = visible(id(windowId));
    return Envelope.of(MaintenanceDtos.Window.of(w, service.now(), service.zone()));
  }

  /** Creates a window. */
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.MAINTENANCE_CREATED)
  @Operation(
      operationId = "alerts_maintenance_create",
      summary = "Create a maintenance window",
      description =
          "name 1 to 100 characters, reason at most 512; scope: at least one of all_apps"
              + " ('all' scope only, else 403), app_ids, app_groups, team_ids, each list at most"
              + " 50, plus optional envs, instance_ids, rule_ids; schedule once (starts_at, ends_at:"
              + " at most 30 days, ending in the future) or weekly (days, start_time HH:mm in the"
              + " server's display time zone, duration_minutes 5 to 1,440, optional until). 404 when"
              + " an application in scope is not visible; 400 limit_exceeded beyond 200 windows.")
  public Envelope<MaintenanceDtos.Window> create(
      @RequestBody(required = false) MaintenanceDtos.WindowRequest body,
      HttpServletRequest request) {
    MaintenanceService.Command c = command(body);
    ArgosPrincipal p = principal();
    checkScope(c);
    MaintenanceWindow w = service.create(c, p.userId());
    audit.record(
        AuditEvent.MAINTENANCE_CREATED,
        Actor.user(p, request),
        target(w),
        AuditResult.success(),
        null,
        auditMap(w));
    return Envelope.of(MaintenanceDtos.Window.of(w, service.now(), service.zone()));
  }

  /** Changes a window. */
  @PutMapping("/{windowId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.MAINTENANCE_CHANGED)
  @Operation(
      operationId = "alerts_maintenance_update",
      summary = "Change a maintenance window",
      description =
          "The fields of POST. version (optional) is the version the caller saw: 409"
              + " invalid_state when it moved. A changed schedule forgets an early end.")
  public Envelope<MaintenanceDtos.Window> update(
      @PathVariable("windowId") String windowId,
      @RequestBody(required = false) MaintenanceDtos.WindowRequest body,
      HttpServletRequest request) {
    UUID id = id(windowId);
    MaintenanceWindow before = visible(id);
    MaintenanceService.Command c = command(body);
    ArgosPrincipal p = principal();
    checkScope(c);
    MaintenanceWindow after = service.update(id, c, body.version(), p.userId());
    audit.record(
        AuditEvent.MAINTENANCE_CHANGED,
        Actor.user(p, request),
        target(after),
        AuditResult.success(),
        auditMap(before),
        auditMap(after));
    return Envelope.of(MaintenanceDtos.Window.of(after, service.now(), service.zone()));
  }

  /** Ends an active window now. */
  @PostMapping("/{windowId}/end")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.MAINTENANCE_CHANGED)
  @Operation(
      operationId = "alerts_maintenance_end",
      summary = "End a maintenance window now",
      description =
          "A one-off window ends now; a weekly window skips the rest of its running occurrence."
              + " The alerts still firing and not acknowledged get one 'still firing after"
              + " maintenance' notice at the next evaluation. 409 invalid_state when the window is"
              + " not active.")
  public Envelope<MaintenanceDtos.Window> end(
      @PathVariable("windowId") String windowId, HttpServletRequest request) {
    UUID id = id(windowId);
    MaintenanceWindow before = visible(id);
    ArgosPrincipal p = principal();
    MaintenanceWindow after = service.endNow(id, p.userId());
    Map<String, Object> a = auditMap(after);
    a.put("ended_early_at", String.valueOf(after.endedEarlyAt()));
    audit.record(
        AuditEvent.MAINTENANCE_CHANGED,
        Actor.user(p, request),
        target(after),
        AuditResult.success(),
        auditMap(before),
        a);
    return Envelope.of(MaintenanceDtos.Window.of(after, service.now(), service.zone()));
  }

  /** Deletes a window. */
  @DeleteMapping("/{windowId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.MAINTENANCE_DELETED)
  @Operation(
      operationId = "alerts_maintenance_delete",
      summary = "Delete a maintenance window",
      description =
          "An active window ends with its deletion (the alerts still firing get the 'still"
              + " firing after maintenance' notice). 404 for an unknown or hidden window.")
  public void delete(@PathVariable("windowId") String windowId, HttpServletRequest request) {
    UUID id = id(windowId);
    visible(id);
    MaintenanceWindow w = service.delete(id);
    audit.record(
        AuditEvent.MAINTENANCE_DELETED,
        Actor.user(principal(), request),
        target(w),
        AuditResult.success(),
        auditMap(w),
        null);
  }

  private MaintenanceWindow visible(UUID id) {
    MaintenanceWindow w = service.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    if (!access.visibleWindow(w, resolved(w))) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return w;
  }

  private Set<Integer> resolved(MaintenanceWindow w) {
    return w.scope().allApps() ? Set.of() : service.resolvedApps(w);
  }

  private void checkScope(MaintenanceService.Command c) {
    MaintenanceWindow.Scope scope =
        new MaintenanceWindow.Scope(
            c.allApps(), c.appIds(), c.appGroups(), List.of(), List.of(), c.instanceIds(), null);
    // Teams resolve to their services: the caller must see every one of them.
    MaintenanceWindow probe =
        new MaintenanceWindow(
            UUID.randomUUID(),
            "probe",
            null,
            MaintenanceWindow.Origin.MAINTENANCE,
            new MaintenanceWindow.Scope(
                c.allApps(),
                c.appIds(),
                c.appGroups(),
                uuids(c.teamIds()),
                List.of(),
                List.of(),
                List.of()),
            MaintenanceWindow.Schedule.once(Instant.EPOCH, Instant.EPOCH.plusSeconds(1)),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            1);
    access.checkWindowScope(scope, c.allApps() ? Set.of() : service.resolvedApps(probe));
    for (UUID rule : uuids(c.ruleIds())) {
      access.checkWindowScope(
          new MaintenanceWindow.Scope(
              false, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(rule)),
          Set.of());
    }
  }

  private static List<UUID> uuids(List<String> in) {
    if (in == null) {
      return List.of();
    }
    return in.stream()
        .map(
            s -> {
              try {
                return UUID.fromString(s == null ? "" : s.strip());
              } catch (IllegalArgumentException e) {
                return null;
              }
            })
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  private static MaintenanceService.Command command(MaintenanceDtos.WindowRequest body) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail("name", "required");
    }
    MaintenanceDtos.ScopeRequest s =
        body.scope() == null
            ? new MaintenanceDtos.ScopeRequest(null, null, null, null, null, null, null)
            : body.scope();
    MaintenanceDtos.ScheduleRequest t = body.schedule();
    if (t == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The maintenance window is invalid")
          .detail("schedule", "required");
    }
    return new MaintenanceService.Command(
        body.name(),
        body.reason(),
        Boolean.TRUE.equals(s.allApps()),
        s.appIds(),
        s.appGroups(),
        s.teamIds(),
        s.envs(),
        s.instanceIds(),
        s.ruleIds(),
        t.kind(),
        t.startsAt() == null ? null : QueryLimits.time("schedule.starts_at", t.startsAt()),
        t.endsAt() == null ? null : QueryLimits.time("schedule.ends_at", t.endsAt()),
        t.days(),
        t.startTime(),
        t.durationMinutes(),
        t.until());
  }

  private static Target target(MaintenanceWindow w) {
    return new Target("maintenance_window", w.id().toString(), w.name());
  }

  /** The audited fields: ids, flags and times (never the reason, only its length). */
  private static Map<String, Object> auditMap(MaintenanceWindow w) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("origin", w.origin().wire());
    m.put("all_apps", w.scope().allApps());
    m.put("app_ids", w.scope().appIds());
    m.put("app_groups_count", w.scope().appGroups().size());
    m.put("team_ids", w.scope().teamIds().stream().map(UUID::toString).toList());
    m.put("envs_count", w.scope().envs().size());
    m.put("instance_ids", w.scope().instanceIds());
    m.put("rule_ids", w.scope().ruleIds().stream().map(UUID::toString).toList());
    m.put("kind", w.schedule().kind().wire());
    if (w.schedule().kind() == MaintenanceWindow.Kind.ONCE) {
      m.put("starts_at", String.valueOf(w.schedule().startsAt()));
      m.put("ends_at", String.valueOf(w.schedule().endsAt()));
    } else {
      m.put("weekdays", w.schedule().weekdayMask());
      m.put("start_time", String.valueOf(w.schedule().startTime()));
      m.put("duration_minutes", w.schedule().durationMinutes());
      m.put("until", String.valueOf(w.schedule().until()));
    }
    m.put("reason_chars", w.reason() == null ? 0 : w.reason().length());
    return m;
  }

  private static UUID id(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "windowId");
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
