/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.api;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.session.EmailChangeService;
import io.argos.server.auth.teams.TeamDirectory;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * What every signed-in user reads of the teams and of its own account (ADR-0010 C-284 (3), (4)):
 * {@code GET /teams} for the team filters and "My teams", {@code GET|PUT /account/email}.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class TeamsController {

  private final TeamDirectory directory;
  private final EmailChangeService emails;

  public TeamsController(TeamDirectory directory, EmailChangeService emails) {
    this.directory = directory;
    this.emails = emails;
  }

  /** Every team by name, with the caller's membership. */
  @GetMapping("/api/v1/teams")
  @Operation(
      operationId = "teams_list",
      summary = "Teams for filters",
      description =
          "Every team (at most 200) by name: its member count, whether the caller belongs to it"
              + " (mine) and the applications of its services that the caller may see (app_ids,"
              + " groups resolved now). The team=<id>|mine parameter of the overview, the"
              + " application list, the alert history of every application and the report list"
              + " narrows those lists to the team's applications.")
  public Envelope<List<TeamDtos.TeamView>> teams() {
    return Envelope.of(directory.list(principal()).stream().map(TeamDtos.TeamView::of).toList());
  }

  /** The caller's e-mail address. */
  @GetMapping("/api/v1/account/email")
  @Operation(
      operationId = "account_email_get",
      summary = "My e-mail address",
      description = "The caller's e-mail address, or null (ADR-0010 C-284 (4)).")
  public Envelope<TeamDtos.AccountEmailView> email() {
    return Envelope.of(new TeamDtos.AccountEmailView(emails.current(principal())));
  }

  /** Sets or clears the caller's e-mail address after confirming the current password. */
  @PutMapping("/api/v1/account/email")
  @ArgosAudit({AuditEvent.USER_EMAIL_CHANGED, AuditEvent.ACCOUNT_LOCKED})
  @Operation(
      operationId = "account_email_update",
      summary = "Change my e-mail address",
      description =
          "current is the caller's password (422 password_policy, detail current incorrect, counted"
              + " towards the lockout like a failed login; 423 account_locked). An absent or empty"
              + " email clears the address; otherwise at most 254 characters of the form"
              + " local@domain (400 invalid_request, email invalid). No session ends.")
  public Envelope<TeamDtos.AccountEmailView> changeEmail(
      @RequestBody(required = false) TeamDtos.AccountEmailRequest body,
      HttpServletRequest request) {
    TeamDtos.AccountEmailRequest r =
        body == null ? new TeamDtos.AccountEmailRequest(null, null) : body;
    return Envelope.of(
        new TeamDtos.AccountEmailView(emails.change(principal(), r.current(), r.email(), request)));
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
