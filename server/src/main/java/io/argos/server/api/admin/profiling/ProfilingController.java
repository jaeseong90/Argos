/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.profiling;

import io.argos.server.admin.profiling.ProfilingService;
import io.argos.server.api.Envelope;
import io.argos.server.api.apps.AppScope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.storage.postgres.profiling.ProfilingRepository.SessionRow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The dynamic method profiling API (F-A18, ADR-0010 C-279 (6), 14 §4.10): start a session on an
 * instance, stop it early, read an instance's sessions, one session and its method summary.
 * Starting and stopping change the instance's bytecode: administrators only; reading is for
 * operators and administrators of the instance's application (C-276).
 */
@RestController
public class ProfilingController {

  /** Sessions listed by default. */
  static final int DEFAULT_LIST = 20;

  private final ProfilingService profiling;
  private final AppScope scope;
  private final Clock clock;

  public ProfilingController(ProfilingService profiling, AppScope scope, Clock clock) {
    this.profiling = profiling;
    this.scope = scope;
    this.clock = clock;
  }

  /** Starts a session. */
  @PostMapping("/api/v1/instances/{instanceId}/profiling-sessions")
  @RequiresRole(Role.ADMIN)
  @ResponseStatus(HttpStatus.ACCEPTED)
  @ArgosAudit({AuditEvent.CUSTOM_METHOD_CHANGED})
  @Operation(
      operationId = "profiling_create",
      summary = "Start a profiling session on an instance",
      description =
          "Pushes temporary custom method rules (methods: 1 to 50 items <class glob>#<method"
              + " glob>, no suffix; JDK, javax, jakarta, agent and ByteBuddy classes are 400"
              + " forbidden_pattern) with a TTL (ttl_minutes 1 to 30, default 10) to the instance's"
              + " agent; the agent reverts them by itself when the TTL ends, also without the"
              + " server. The session is starting until the agent answers (active, or failed with"
              + " reject_code). 409 instance_offline without a live session, 409 invalid_state"
              + " with details.instance_id profiling_not_allowed when the agent's remote-config"
              + ".allow does not name instrumentation.profiling.*, profiling_running while"
              + " another session of the instance runs. Audited CUSTOM_METHOD_CHANGED.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:profiling_sessions", "memory:sessions"})
  public Envelope<ProfilingDtos.SessionView> create(
      @PathVariable("instanceId") int instanceId,
      @RequestBody ProfilingDtos.StartRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("methods", "required");
    }
    ArgosPrincipal principal = principal();
    scope.checkInstance(instanceId);
    SessionRow row =
        profiling.start(
            principal,
            Actor.user(principal, request),
            instanceId,
            body.methods(),
            body.ttlMinutes());
    return Envelope.of(ProfilingDtos.SessionView.of(row, clock.instant()));
  }

  /** The sessions of an instance. */
  @GetMapping("/api/v1/instances/{instanceId}/profiling-sessions")
  @RequiresRole(Role.OPERATOR)
  @Operation(
      operationId = "profiling_list",
      summary = "Profiling sessions of an instance",
      description = "The newest sessions of the instance (limit default 20, at most 50).")
  @ArgosLimits(rowsMax = ProfilingService.MAX_LIST, timeoutS = 10)
  @ArgosSource({"postgres:profiling_sessions"})
  public Envelope<List<ProfilingDtos.SessionView>> list(
      @PathVariable("instanceId") int instanceId,
      @Parameter(description = "Rows, at most 50 (default 20)")
          @RequestParam(value = "limit", required = false)
          Integer limit) {
    int n = limit == null ? DEFAULT_LIST : limit;
    if (n < 1 || n > ProfilingService.MAX_LIST) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("limit", "out_of_range");
    }
    scope.checkInstance(instanceId);
    var now = clock.instant();
    return Envelope.of(
        profiling.list(instanceId, n).stream()
            .map(r -> ProfilingDtos.SessionView.of(r, now))
            .toList());
  }

  /** One session. */
  @GetMapping("/api/v1/profiling-sessions/{sessionId}")
  @RequiresRole(Role.OPERATOR)
  @Operation(
      operationId = "profiling_get",
      summary = "A profiling session",
      description = "The session with its state and remaining time (404 when it does not exist).")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:profiling_sessions"})
  public Envelope<ProfilingDtos.SessionView> get(@PathVariable("sessionId") String sessionId) {
    SessionRow row = profiling.find(ObjectAccessPolicy.requireUuidV4(sessionId, "sessionId"));
    scope.checkInstance(row.instanceId());
    return Envelope.of(ProfilingDtos.SessionView.of(row, clock.instant()));
  }

  /** Stops a session early. */
  @PostMapping("/api/v1/profiling-sessions/{sessionId}/stop")
  @RequiresRole(Role.ADMIN)
  @ArgosAudit({AuditEvent.CUSTOM_METHOD_CHANGED})
  @Operation(
      operationId = "profiling_stop",
      summary = "Stop a profiling session early",
      description =
          "Pushes the removal of the session's rules (stopping, then stopped when the agent"
              + " applied it; otherwise the TTL still ends it). 409 invalid_state when the session"
              + " is not active, 409 instance_offline without a live session. Audited"
              + " CUSTOM_METHOD_CHANGED.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:profiling_sessions", "memory:sessions"})
  public Envelope<ProfilingDtos.SessionView> stop(
      @PathVariable("sessionId") String sessionId, HttpServletRequest request) {
    ArgosPrincipal principal = principal();
    UUID id = ObjectAccessPolicy.requireUuidV4(sessionId, "sessionId");
    scope.checkInstance(profiling.find(id).instanceId());
    SessionRow row = profiling.stop(principal, Actor.user(principal, request), id);
    return Envelope.of(ProfilingDtos.SessionView.of(row, clock.instant()));
  }

  /** A session's method summary. */
  @GetMapping("/api/v1/profiling-sessions/{sessionId}/summary")
  @RequiresRole(Role.OPERATOR)
  @Operation(
      operationId = "profiling_summary",
      summary = "The method summary of a profiling session",
      description =
          "Per method of the METHOD steps of the instance's profiled transactions that started in"
              + " the session window (start to end, or now): calls, total, average and largest"
              + " time, transactions, the transaction of the slowest step. Profiled transactions"
              + " only (a sample); at most 200 methods, the most total time first. A session that"
              + " never started has no window and no methods.")
  @ArgosLimits(rowsMax = ProfilingService.MAX_SUMMARY_ROWS, timeoutS = 30)
  @ArgosSource({"postgres:profiling_sessions", "profile_step", "postgres:dictionary"})
  public Envelope<ProfilingDtos.SummaryView> summary(@PathVariable("sessionId") String sessionId) {
    UUID id = ObjectAccessPolicy.requireUuidV4(sessionId, "sessionId");
    scope.checkInstance(profiling.find(id).instanceId());
    return Envelope.of(ProfilingDtos.SummaryView.of(profiling.summary(id), clock.instant()));
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
