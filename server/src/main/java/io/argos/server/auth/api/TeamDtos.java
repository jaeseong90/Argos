/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.Role;
import io.argos.server.auth.Sensitive;
import io.argos.server.auth.teams.TeamAdministration;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.storage.postgres.auth.TeamRepository.MemberRow;
import io.argos.server.storage.postgres.auth.TeamRepository.Services;
import io.argos.server.storage.postgres.auth.TeamRepository.TeamRow;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Request and response bodies of the teams API (ADR-0010 C-284; 14 §4.14) and of {@code
 * /account/email}. Team names, descriptions, user names and group names are strings an
 * administrator typed: {@code x-argos-untrusted} (16 §9.1).
 */
final class TeamDtos {

  private TeamDtos() {}

  /** A team in the administration list. */
  @Schema(name = "AdminTeam")
  record AdminTeamView(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String description,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("member_count") int memberCount,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Rows of the team's services (applications and groups)")
          @JsonProperty("service_count")
          int serviceCount,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("created_at") Instant createdAt,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("updated_at") Instant updatedAt) {

    static AdminTeamView of(TeamRow t) {
      return new AdminTeamView(
          t.id().toString(),
          t.name(),
          t.description(),
          t.memberCount(),
          t.serviceCount(),
          AuthDtos.millis(t.createdAt()),
          AuthDtos.millis(t.updatedAt()));
    }
  }

  /** A member of a team. */
  @Schema(name = "TeamMember")
  record MemberView(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String username,
      @ArraySchema(
              arraySchema = @Schema(requiredMode = RequiredMode.REQUIRED),
              schema = @Schema(allowableValues = {"viewer", "operator", "admin"}))
          List<String> roles,
      @Schema(requiredMode = RequiredMode.REQUIRED) boolean enabled,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"all", "listed"},
              description =
                  "The member's application scope: team services widen only a listed scope")
          @JsonProperty("app_scope")
          String appScope) {

    static MemberView of(MemberRow m) {
      return new MemberView(
          m.userId().toString(),
          m.username(),
          List.of(m.role().extensionValue()),
          m.enabled(),
          m.role() == Role.ADMIN ? "all" : m.appScope());
    }
  }

  /** The services of a team as a response. */
  @Schema(name = "TeamServices")
  record ServicesView(
      @Schema(requiredMode = RequiredMode.REQUIRED) List<Integer> apps,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted List<String> groups) {

    static ServicesView of(Services s) {
      return new ServicesView(s.sortedAppIds(), s.sortedGroups());
    }
  }

  /** A team with its members and services. */
  @Schema(name = "AdminTeamDetail")
  record AdminTeamDetailView(
      @Schema(requiredMode = RequiredMode.REQUIRED) AdminTeamView team,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<MemberView> members,
      @Schema(requiredMode = RequiredMode.REQUIRED) ServicesView services) {

    static AdminTeamDetailView of(TeamAdministration.Detail d) {
      return new AdminTeamDetailView(
          AdminTeamView.of(d.team()),
          d.members().stream().map(MemberView::of).toList(),
          ServicesView.of(d.services()));
    }
  }

  /** {@code POST /admin/teams}. */
  record CreateTeamRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "1 to 64 characters, unique ignoring case (409 already_exists)")
          String name,
      @Schema(description = "At most 256 characters") String description) {}

  /** {@code PATCH /admin/teams/{teamId}}: absent fields stay; an empty description clears it. */
  record PatchTeamRequest(
      @Schema(description = "1 to 64 characters, unique ignoring case") String name,
      @Schema(description = "At most 256 characters; an empty string clears it")
          String description) {}

  /** {@code PUT /admin/teams/{teamId}/members}. */
  record TeamMembersRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The complete new set of member user ids (at most 500; unknown ids answer"
                      + " user_ids not_found, a user already in 20 other teams user_ids"
                      + " too_many_teams)")
          @JsonProperty("user_ids")
          List<String> userIds) {}

  /** {@code PUT /admin/teams/{teamId}/apps}: the services in the shape of the user grants. */
  @Schema(name = "TeamServicesRequest")
  record TeamServicesRequest(
      @Schema(
              description =
                  "Application ids (each must exist: apps not_found); at most 200 services with"
                      + " groups (400 limit_exceeded)")
          List<Integer> apps,
      @Schema(
              description =
                  "Application group names (1 to 64 characters); a group also covers the"
                      + " applications put into it later")
          List<String> groups) {}

  /** A team as every signed-in user sees it ({@code GET /teams}). */
  @Schema(name = "Team")
  record TeamView(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String description,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("member_count") int memberCount,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Whether the caller belongs to it")
          boolean mine,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The applications of the team's services that the caller may see (groups"
                      + " resolved now)")
          @JsonProperty("app_ids")
          List<Integer> appIds) {

    static TeamView of(TeamDirectory.Entry e) {
      return new TeamView(
          e.team().id().toString(),
          e.team().name(),
          e.team().description(),
          e.team().memberCount(),
          e.mine(),
          e.appIds());
    }
  }

  /** {@code GET|PUT /account/email}. */
  @Schema(name = "AccountEmail")
  record AccountEmailView(
      @Schema(description = "The caller's e-mail address, or null") @ArgosUntrusted
          @Nullable String email) {

    @Override
    public String toString() {
      return "AccountEmailView[]";
    }
  }

  /** {@code PUT /account/email}. */
  record AccountEmailRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The current password") @Sensitive
          String current,
      @Schema(
              description =
                  "The new address (at most 254 characters, checked for its form only); absent or"
                      + " empty clears it")
          @Sensitive
          String email) {

    @Override
    public String toString() {
      return "AccountEmailRequest[]";
    }
  }
}
