/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.audience;

import io.argos.server.alert.audience.TeamNotificationService;
import io.argos.server.api.Envelope;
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
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * A team's notification settings: {@code GET|PUT /api/v1/admin/teams/{teamId}/notifications}
 * (ADR-0010 C-284 (5); 14 §4.14), administrators only.
 */
@RestController
@RequiresRole(Role.ADMIN)
public class TeamNotificationsController {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final TeamNotificationService service;

  public TeamNotificationsController(TeamNotificationService service) {
    this.service = service;
  }

  /** The notification settings of a team. */
  @GetMapping("/api/v1/admin/teams/{teamId}/notifications")
  @Operation(
      operationId = "admin_teams_notifications_get",
      summary = "Team notification settings",
      description =
          "How the team is notified (ADR-0010 C-284 (5)): its alert channels, member e-mail (each"
              + " member with an address gets an e-mail), the lowest severity and whether"
              + " resolved notices are sent. The alerts of the team's services reach it by these"
              + " settings, and a notification policy may name the team. members_with_email and"
              + " smtp_configured tell whether member e-mail can reach anyone. 404 for an unknown"
              + " team.")
  @ArgosLimits(rowsMax = TeamNotificationService.MAX_CHANNELS)
  @ArgosSource({
    "postgres:team_notification_settings",
    "postgres:team_notification_channels",
    "postgres:team_members"
  })
  public Envelope<AudienceDtos.TeamNotifications> get(@PathVariable("teamId") String teamId) {
    return Envelope.of(AudienceDtos.TeamNotifications.of(service.get(id(teamId))));
  }

  /** Changes the notification settings of a team. */
  @PutMapping("/api/v1/admin/teams/{teamId}/notifications")
  @ArgosAudit(AuditEvent.TEAM_NOTIFICATION_CHANGED)
  @Operation(
      operationId = "admin_teams_notifications_update",
      summary = "Change team notification settings",
      description =
          "A field that is absent keeps its value. 400 invalid_request with one detail per field:"
              + " channels too_many (more than 10), invalid_channel_id or channel_not_found,"
              + " min_severity invalid, escalation[i].<field> (ADR-0010 C-285 (3)). 404 for an"
              + " unknown team. Records"
              + " TEAM_NOTIFICATION_CHANGED with before and after when something changed.")
  public Envelope<AudienceDtos.TeamNotifications> update(
      @PathVariable("teamId") String teamId,
      @RequestBody(required = false) AudienceDtos.TeamNotificationsRequest body,
      HttpServletRequest request) {
    UUID id = id(teamId);
    ArgosPrincipal principal = principal();
    AudienceDtos.TeamNotificationsRequest r =
        body == null
            ? new AudienceDtos.TeamNotificationsRequest(null, null, null, null, null)
            : body;
    return Envelope.of(
        AudienceDtos.TeamNotifications.of(
            service.update(
                id,
                new TeamNotificationService.Command(
                    r.channels(),
                    r.memberEmail(),
                    r.minSeverity(),
                    r.includeResolved(),
                    r.escalation() == null ? null : JSON.valueToTree(r.escalation())),
                Actor.user(principal, request),
                principal.userId())));
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  /** A UUIDv4 in canonical form (16 §7.11). */
  private static UUID id(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "teamId");
  }
}
