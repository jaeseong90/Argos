/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.api;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.teams.TeamAdministration;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Team administration: {@code /api/v1/admin/teams*} (ADR-0010 C-284 (1), (2); 14 §4.14),
 * administrators only. Identifiers in paths are UUIDv4 (16 §7.11).
 */
@RestController
@RequestMapping("/api/v1/admin/teams")
@RequiresRole(Role.ADMIN)
public class AdminTeamsController {

  private final TeamAdministration teams;

  public AdminTeamsController(TeamAdministration teams) {
    this.teams = teams;
  }

  /** Every team by name. */
  @GetMapping
  @Operation(
      operationId = "admin_teams_list",
      summary = "Teams",
      description = "Every team (at most 200) by name with its member and service counts.")
  public Envelope<List<TeamDtos.AdminTeamView>> list() {
    return Envelope.of(teams.list().stream().map(TeamDtos.AdminTeamView::of).toList());
  }

  /** Creates a team without members or services. */
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.TEAM_CREATED)
  @Operation(
      operationId = "admin_teams_create",
      summary = "Create a team",
      description =
          "A team without members or services. 400 limit_exceeded beyond 200 teams (detail"
              + " teams too_many), 409 already_exists for a name taken ignoring case.")
  public Envelope<TeamDtos.AdminTeamDetailView> create(
      @RequestBody(required = false) TeamDtos.CreateTeamRequest body, HttpServletRequest request) {
    TeamDtos.CreateTeamRequest r = body == null ? new TeamDtos.CreateTeamRequest(null, null) : body;
    return Envelope.of(
        TeamDtos.AdminTeamDetailView.of(
            teams.create(r.name(), r.description(), principal(), request)));
  }

  /** One team with its members and services. */
  @GetMapping("/{teamId}")
  @Operation(
      operationId = "admin_teams_get",
      summary = "A team",
      description = "The team, its members by name and its services (applications and groups).")
  public Envelope<TeamDtos.AdminTeamDetailView> get(@PathVariable("teamId") String teamId) {
    return Envelope.of(TeamDtos.AdminTeamDetailView.of(teams.detail(id(teamId))));
  }

  /** Renames a team or changes its description. */
  @PatchMapping("/{teamId}")
  @ArgosAudit(AuditEvent.TEAM_UPDATED)
  @Operation(
      operationId = "admin_teams_update",
      summary = "Change a team",
      description = "Absent fields stay; an empty description clears it. 409 already_exists.")
  public Envelope<TeamDtos.AdminTeamDetailView> patch(
      @PathVariable("teamId") String teamId,
      @RequestBody(required = false) TeamDtos.PatchTeamRequest body,
      HttpServletRequest request) {
    UUID id = id(teamId);
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The request changes nothing");
    }
    return Envelope.of(
        TeamDtos.AdminTeamDetailView.of(
            teams.patch(id, body.name(), body.description(), principal(), request)));
  }

  /** Deletes a team. */
  @DeleteMapping("/{teamId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit({AuditEvent.TEAM_DELETED, AuditEvent.SESSION_REVOKED})
  @Operation(
      operationId = "admin_teams_delete",
      summary = "Delete a team",
      description =
          "The team goes with its memberships, services and dashboard shares. Every member whose"
              + " application scope shrinks loses its sessions at once (reason role_changed).")
  public void delete(@PathVariable("teamId") String teamId, HttpServletRequest request) {
    teams.delete(id(teamId), principal(), request);
  }

  /** Replaces the members of a team. */
  @PutMapping("/{teamId}/members")
  @ArgosAudit({AuditEvent.TEAM_MEMBERS_CHANGED, AuditEvent.SESSION_REVOKED})
  @Operation(
      operationId = "admin_teams_members_replace",
      summary = "Replace the members of a team",
      description =
          "user_ids is the complete new set (at most 500). A user belongs to at most 20 teams."
              + " Every added or removed member whose application scope changes loses its"
              + " sessions at once (reason role_changed).")
  public Envelope<TeamDtos.AdminTeamDetailView> members(
      @PathVariable("teamId") String teamId,
      @RequestBody(required = false) TeamDtos.TeamMembersRequest body,
      HttpServletRequest request) {
    UUID id = id(teamId);
    if (body == null || body.userIds() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("user_ids", "required");
    }
    if (body.userIds().size() > TeamAdministration.MAX_MEMBERS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("user_ids", "too_many");
    }
    Set<UUID> users = new TreeSet<>();
    for (String value : body.userIds()) {
      if (value == null || !ObjectAccessPolicy.isUuidV4(value)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("user_ids", "invalid");
      }
      users.add(UUID.fromString(value));
    }
    return Envelope.of(
        TeamDtos.AdminTeamDetailView.of(teams.replaceMembers(id, users, principal(), request)));
  }

  /** Replaces the services of a team. */
  @PutMapping("/{teamId}/apps")
  @ArgosAudit({AuditEvent.TEAM_APPS_CHANGED, AuditEvent.SESSION_REVOKED})
  @Operation(
      operationId = "admin_teams_apps_replace",
      summary = "Replace the services of a team",
      description =
          "Applications and application groups, as the grants of a listed user (at most 200; a"
              + " group also covers the applications put into it later). Every member whose"
              + " application scope changes loses its sessions at once (reason role_changed).")
  public Envelope<TeamDtos.AdminTeamDetailView> apps(
      @PathVariable("teamId") String teamId,
      @RequestBody(required = false) TeamDtos.TeamServicesRequest body,
      HttpServletRequest request) {
    UUID id = id(teamId);
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("apps", "required");
    }
    return Envelope.of(
        TeamDtos.AdminTeamDetailView.of(
            teams.replaceServices(
                id,
                TeamAdministration.services(body.apps(), body.groups()),
                principal(),
                request)));
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  /** A UUIDv4 in canonical form (16 §7.11). */
  private static UUID id(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "teamId");
  }
}
