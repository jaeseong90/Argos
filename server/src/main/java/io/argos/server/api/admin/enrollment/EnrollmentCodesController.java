/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.enrollment;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.config.ArgosProperties;
import io.argos.server.enrollment.EnrollmentService;
import io.argos.server.enrollment.InstallCommands;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository.StoredCode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Enrollment codes of the one-command installation (docs/27 section 3.3.14, ADR-0011 C-346,
 * SEC-147), administrators only: create (the code and the commands that carry it are in the 201
 * response once), list, the latest uses of a code and revoke. Every {@code /api/**} response is
 * {@code Cache-Control: no-store}.
 */
@RestController
@RequiresRole(Role.ADMIN)
public class EnrollmentCodesController {

  private final EnrollmentService service;
  private final ArgosProperties properties;
  private final Clock clock;

  public EnrollmentCodesController(
      EnrollmentService service, ArgosProperties properties, Clock clock) {
    this.service = service;
    this.properties = properties;
    this.clock = clock;
  }

  /** Creates a code; the code is in this response once. */
  @PostMapping("/api/v1/admin/enrollment-codes")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit({AuditEvent.ENROLLMENT_CODE_CREATED, AuditEvent.TOKEN_ISSUED})
  @Operation(
      operationId = "enrollment_codes_create",
      summary = "Create an enrollment code",
      description =
          "Creates a short-lived enrollment code for the one-command installation (kind host:"
              + " a new host token per installed host, with the code's teams and default"
              + " profile; kind java: one agent token of the application issued now, counted"
              + " towards its 5 active tokens). The code and the commands are in this response"
              + " once. 409 secret_unavailable: a java code needs the master key; 409"
              + " token_limit: the application has 5 active agent tokens; 409 invalid_state: 100"
              + " codes are active.")
  public Envelope<EnrollmentDtos.Created> create(
      @RequestBody(required = false) EnrollmentDtos.@Nullable CreateRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "kind is required")
          .detail("kind", "required");
    }
    String url = InstallCommands.url(body.apiUrl(), !properties.collector().tls().enabled());
    if (url == null) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST,
              "api_url is https://host[:port][/path] (http only when the collector runs without"
                  + " TLS)")
          .detail("api_url", body.apiUrl() == null ? "required" : "invalid");
    }
    String user = body.runAsUser() == null || body.runAsUser().isBlank() ? null : body.runAsUser();
    if (user != null && (!InstallCommands.validUser(user) || !"java".equals(body.kind()))) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST,
              "run_as_user is the user that runs the application of a java code (not root)")
          .detail("run_as_user", "invalid");
    }
    List<UUID> teams = new ArrayList<>();
    if (body.teams() != null) {
      for (String t : body.teams()) {
        teams.add(ObjectAccessPolicy.requireUuidV4(t, "teams"));
      }
    }
    UUID profile =
        body.profileId() == null || body.profileId().isBlank()
            ? null
            : ObjectAccessPolicy.requireUuidV4(body.profileId(), "profile_id");
    EnrollmentService.Created created =
        service.create(
            actor(request),
            new EnrollmentService.CreateCommand(
                body.kind(),
                body.name(),
                body.teams() == null ? null : teams,
                profile,
                body.appId(),
                body.env(),
                body.maxUses(),
                body.expiresInHours()));
    String kind = created.stored().kind();
    return Envelope.of(
        new EnrollmentDtos.Created(
            EnrollmentDtos.CodeView.of(created.stored(), clock.instant()),
            created.code(),
            InstallCommands.command(kind, url, created.code(), user, false),
            InstallCommands.command(kind, url, created.code(), user, true)));
  }

  /** The codes, newest first. */
  @GetMapping("/api/v1/admin/enrollment-codes")
  @Operation(
      operationId = "enrollment_codes_list",
      summary = "List enrollment codes",
      description = "Codes newest first (at most 500), never the code itself.")
  public Envelope<List<EnrollmentDtos.CodeView>> list(
      @Parameter(description = "host or java; both when absent")
          @RequestParam(value = "kind", required = false)
          @Nullable String kind) {
    Instant now = clock.instant();
    List<StoredCode> codes = service.list(kind);
    return Envelope.of(
        codes.stream().map(c -> EnrollmentDtos.CodeView.of(c, now)).toList(),
        codes.size() >= EnrollmentService.MAX_LISTED);
  }

  /** The latest uses of a code. */
  @GetMapping("/api/v1/admin/enrollment-codes/{codeId}/uses")
  @Operation(
      operationId = "enrollment_code_uses_list",
      summary = "List the uses of an enrollment code",
      description = "The latest 200 exchanges of the code, newest first.")
  public Envelope<List<EnrollmentDtos.UseView>> uses(@PathVariable("codeId") String codeId) {
    UUID id = ObjectAccessPolicy.requireUuidV4(codeId, "codeId");
    var uses = service.uses(id);
    return Envelope.of(
        uses.stream().map(EnrollmentDtos.UseView::of).toList(),
        uses.size() >= EnrollmentService.MAX_USES_LISTED);
  }

  /** Revokes a code; the tokens it issued stay valid (revoke them in the token lists). */
  @DeleteMapping("/api/v1/admin/enrollment-codes/{codeId}")
  @ArgosAudit(AuditEvent.ENROLLMENT_CODE_REVOKED)
  @Operation(
      operationId = "enrollment_codes_revoke",
      summary = "Revoke an enrollment code",
      description =
          "Revokes the code: later exchanges are refused. Tokens it issued stay valid. Revoking a"
              + " revoked code changes nothing.")
  public Envelope<EnrollmentDtos.CodeView> revoke(
      @PathVariable("codeId") String codeId, HttpServletRequest request) {
    UUID id = ObjectAccessPolicy.requireUuidV4(codeId, "codeId");
    return Envelope.of(
        EnrollmentDtos.CodeView.of(service.revoke(actor(request), id), clock.instant()));
  }

  private static Actor actor(HttpServletRequest request) {
    ArgosPrincipal principal =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    return Actor.user(principal, request);
  }
}
