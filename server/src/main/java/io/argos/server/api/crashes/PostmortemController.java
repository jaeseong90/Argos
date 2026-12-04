/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.crashes;

import io.argos.server.api.Envelope;
import io.argos.server.api.apps.AppScope;
import io.argos.server.api.crashes.PostmortemDtos.CrashDetailView;
import io.argos.server.api.crashes.PostmortemDtos.CrashView;
import io.argos.server.api.crashes.PostmortemDtos.GcEventsView;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.crash.CrashReportService;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.crash.CrashReportRepository.CrashRow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The JVM post-mortem data of an instance (14 §4.10, F-A38, ADR-0010 C-282 (1), (2)): its GC events
 * and its crash reports (viewers of the instance's application, C-276), and one crash report's body
 * (operators and above; audited {@code SENSITIVE_VIEW} type {@code crash_report}).
 */
@RestController
public class PostmortemController {

  /** GC events returned by default. */
  static final int DEFAULT_EVENTS = 500;

  private final GcEventsService gcEvents;
  private final CrashReportService crashes;
  private final AppScope scope;
  private final AuditService audit;

  public PostmortemController(
      GcEventsService gcEvents, CrashReportService crashes, AppScope scope, AuditService audit) {
    this.gcEvents = gcEvents;
    this.crashes = crashes;
    this.scope = scope;
    this.audit = audit;
  }

  /** The GC events of an instance. */
  @GetMapping("/api/v1/instances/{instanceId}/gc-events")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "gc_events_list",
      summary = "GC events of an instance",
      description =
          "The garbage collections that started in [from, to) (at most 7 days), newest first:"
              + " start, duration, collector with its gc and gc_type labels (D-25), pause, major,"
              + " cause, heap used before and after, bytes reclaimed and at most 4 heap pools."
              + " min_ms keeps the events of at least that duration (default 0); limit default"
              + " 500, at most 2,000 (meta.truncated when the range has more). summary holds the"
              + " totals of the whole range. The agent sends at most 120 events an instance and"
              + " minute, the longest and the major ones first (argos_agent_gc_events_dropped_total"
              + " counts the rest).")
  @ArgosLimits(rangeMax = "7d", rowsMax = GcEventsService.MAX_EVENTS, timeoutS = 10)
  @ArgosSource({"gc_events"})
  public ResponseEnvelope<GcEventsView> gcEvents(
      @PathVariable("instanceId") int instanceId,
      @RequestParam("from") String from,
      @RequestParam("to") String to,
      @Parameter(description = "Shortest duration in ms, 0 to 3,600,000 (default 0)")
          @RequestParam(value = "min_ms", required = false)
          Long minMs,
      @Parameter(description = "Rows, 1 to 2,000 (default 500)")
          @RequestParam(value = "limit", required = false)
          Integer limit) {
    // The instance's application first (ADR-0010 C-276): a hidden one is 404 before validation.
    AppScope.Scoped s = scope.instance(instanceId);
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, GcEventsService.MAX_RANGE);
    long min = minMs == null ? 0 : minMs;
    if (min < 0 || min > 3_600_000L) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("min_ms", "out_of_range");
    }
    int n = QueryLimits.limit("limit", limit, DEFAULT_EVENTS, GcEventsService.MAX_EVENTS);
    GcEventsService.Answer a = gcEvents.events(s.app().id(), s.instance().id(), f, t, min, n);
    return ResponseEnvelope.builder(new GcEventsView(a.summary(), a.events()))
        .truncated(a.truncated())
        .build();
  }

  /** The crash reports of an instance. */
  @GetMapping("/api/v1/instances/{instanceId}/crashes")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "crashes_list",
      summary = "JVM crash reports of an instance",
      description =
          "The JVM fatal error logs (hs_err_pid*.log) of earlier processes that the instance's"
              + " agent found and reported, newest crash first, at most 100 (kept 90 days): crash"
              + " time, file name, size and modification time, pid and the first error line. The"
              + " body needs the operator role (crashes/{crashId}).")
  @ArgosLimits(rowsMax = CrashReportService.MAX_LIST, timeoutS = 10)
  @ArgosSource({"postgres:crash_reports"})
  public Envelope<List<CrashView>> crashes(@PathVariable("instanceId") int instanceId) {
    AppScope.Scoped s = scope.instance(instanceId);
    return Envelope.of(crashes.list(s.instance().id()).stream().map(CrashView::of).toList());
  }

  /** One crash report with its body. */
  @GetMapping("/api/v1/instances/{instanceId}/crashes/{crashId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit({AuditEvent.SENSITIVE_VIEW})
  @Operation(
      operationId = "crash_get",
      summary = "One JVM crash report with its body",
      description =
          "The report and its stored sections as text: summary header, crashing thread with its"
              + " native and Java frames, VM arguments and java_command (secrets masked by the"
              + " agent), heap summary and system summary. Registers, memory, environment"
              + " variables and libraries are never collected. Decrypted on read (409"
              + " secret_unavailable when the key that encrypted it is not loaded); audited"
              + " SENSITIVE_VIEW type crash_report.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:crash_reports"})
  public Envelope<CrashDetailView> crash(
      @PathVariable("instanceId") int instanceId,
      @PathVariable("crashId") long crashId,
      HttpServletRequest request) {
    AppScope.Scoped s = scope.instance(instanceId);
    CrashRow row =
        crashes
            .find(s.instance().id(), crashId)
            .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    String body;
    try {
      body = crashes.body(row.id());
    } catch (SecretUnavailableException e) {
      throw new ApiException(ErrorCode.SECRET_UNAVAILABLE);
    }
    ArgosPrincipal principal =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("type", "crash_report");
    after.put("crash_id", row.id());
    after.put("instance_id", row.instanceId());
    audit.record(
        AuditEvent.SENSITIVE_VIEW,
        Actor.user(principal, request),
        new Target("crash_report", Long.toString(row.id()), row.fileName()),
        AuditResult.success(),
        null,
        after);
    return Envelope.of(new CrashDetailView(CrashView.of(row), body));
  }
}
