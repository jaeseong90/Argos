/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.hostagents;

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
import io.argos.server.entity.api.EntityIds;
import io.argos.server.hostagent.HostAgentConfigRenderer;
import io.argos.server.hostagent.settings.HostSettingsOptions;
import io.argos.server.hostagent.settings.HostSettingsRendering;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository.Profile;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The collection profiles of the host agent (docs/27 section 3.3.11, ADR-0011 C-342 (1)),
 * administrators only: list, create, change (the version moves when the options change), delete
 * (never the built-in Default, never a profile in use), a preview (the normalised lines, the
 * problems, the configuration a host renders), the assignment of a profile to hosts and the default
 * profile of a host token.
 */
@RestController
@RequiresRole(Role.ADMIN)
public class HostAgentProfilesController {

  private final HostSettingsService settings;
  private final HostAgentConfigRenderer renderer = new HostAgentConfigRenderer();
  private final @Nullable String collectorAddress;

  public HostAgentProfilesController(HostSettingsService settings, ArgosProperties properties) {
    this.settings = settings;
    this.collectorAddress = properties.collector().publicAddress();
  }

  /** The profiles, the built-in Default first, then by name. */
  @GetMapping("/api/v1/admin/host-agents/profiles")
  @Operation(
      operationId = "host_agent_profiles_list",
      summary = "List the collection profiles of the host agent")
  public Envelope<List<HostAgentProfileDtos.ProfileResponse>> list() {
    return Envelope.of(
        settings.profiles().stream().map(HostAgentProfileDtos.ProfileResponse::of).toList());
  }

  /** One profile. */
  @GetMapping("/api/v1/admin/host-agents/profiles/{profileId}")
  @Operation(operationId = "host_agent_profiles_get", summary = "Get a collection profile")
  public Envelope<HostAgentProfileDtos.ProfileResponse> get(
      @PathVariable("profileId") String profileId) {
    return Envelope.of(HostAgentProfileDtos.ProfileResponse.of(settings.profile(id(profileId))));
  }

  /** Creates a profile at version 1. */
  @PostMapping("/api/v1/admin/host-agents/profiles")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.HOST_AGENT_PROFILE_CHANGED)
  @Operation(
      operationId = "host_agent_profiles_create",
      summary = "Create a collection profile",
      description =
          "The options are checked with the rules of install.sh (400 with one detail"
              + " options[<line>] per problem); 409 already_exists for a name in use.")
  public Envelope<HostAgentProfileDtos.ProfileResponse> create(
      @RequestBody(required = false) HostAgentProfileDtos.CreateProfileRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "name is required")
          .detail("name", "required");
    }
    return Envelope.of(
        HostAgentProfileDtos.ProfileResponse.of(
            settings.create(actor(request), body.name(), body.description(), body.options())));
  }

  /** Changes a profile. */
  @PutMapping("/api/v1/admin/host-agents/profiles/{profileId}")
  @ArgosAudit(AuditEvent.HOST_AGENT_PROFILE_CHANGED)
  @Operation(
      operationId = "host_agent_profiles_update",
      summary = "Change a collection profile",
      description =
          "A change of the options raises the version; the hosts apply it within about a minute."
              + " With version, 409 version_conflict when the profile changed meanwhile.")
  public Envelope<HostAgentProfileDtos.ProfileResponse> update(
      @PathVariable("profileId") String profileId,
      @RequestBody(required = false) HostAgentProfileDtos.UpdateProfileRequest body,
      HttpServletRequest request) {
    UUID id = id(profileId);
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "A body is required")
          .detail("body", "required");
    }
    return Envelope.of(
        HostAgentProfileDtos.ProfileResponse.of(
            settings.update(
                actor(request),
                id,
                body.version(),
                body.name(),
                body.description(),
                body.options())));
  }

  /** Deletes a profile. */
  @DeleteMapping("/api/v1/admin/host-agents/profiles/{profileId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.HOST_AGENT_PROFILE_CHANGED)
  @Operation(
      operationId = "host_agent_profiles_delete",
      summary = "Delete a collection profile",
      description =
          "409 invalid_state for the built-in Default (built_in) and for a profile assigned to"
              + " hosts or the default of a host token (in_use).")
  public void delete(@PathVariable("profileId") String profileId, HttpServletRequest request) {
    settings.delete(actor(request), id(profileId));
  }

  /** Checks options and shows what a host would render; stores nothing. */
  @PostMapping("/api/v1/admin/host-agents/profiles/preview")
  @ArgosAudit(none = "checks and renders options; stores and sends nothing")
  @Operation(
      operationId = "host_agent_profiles_preview",
      summary = "Preview collection options",
      description =
          "The normalised option lines, the problems (the rules of install.sh), warnings for log"
              + " paths hosts with the default local policy refuse, the settings body and the"
              + " configuration a host renders in remote mode. Always 200 for a readable request.")
  public Envelope<HostAgentProfileDtos.PreviewResponse> preview(
      @RequestBody(required = false) HostAgentProfileDtos.PreviewRequest body) {
    String options = body == null ? null : body.options();
    int version = 0;
    Profile stored = null;
    if (body != null && body.profileId() != null) {
      stored = settings.profile(id(body.profileId())).profile();
      if (options == null) {
        options = stored.options();
        version = stored.version();
      }
    }
    HostSettingsService.Checked checked = settings.check(options);
    HostSettingsOptions.Parsed parsed = checked.parsed();
    List<HostAgentProfileDtos.OptionProblem> problems = new ArrayList<>();
    parsed.problems().forEach(p -> problems.add(HostAgentProfileDtos.OptionProblem.of(p)));
    List<HostAgentProfileDtos.OptionProblem> warnings = new ArrayList<>();
    parsed.warnings().forEach(p -> warnings.add(HostAgentProfileDtos.OptionProblem.of(p)));
    String config = null;
    String bodyText = null;
    if (parsed.valid()) {
      String server = collectorAddress == null ? "argos.example:4317" : collectorAddress;
      try {
        config =
            renderer.render(
                HostSettingsRendering.options(
                    parsed.collection(), server, null, null, false, false, version));
      } catch (HostAgentConfigRenderer.InvalidOptionException e) {
        problems.add(
            new HostAgentProfileDtos.OptionProblem(0, "", e.option() + "_invalid", e.getMessage()));
      }
      bodyText =
          HostSettingsService.body(
              stored == null ? "(preview)" : stored.name(), version, checked.text());
    }
    return Envelope.of(
        new HostAgentProfileDtos.PreviewResponse(
            problems.isEmpty(),
            parsed.valid() ? parsed.lines() : List.of(),
            problems,
            warnings,
            problems.isEmpty() ? config : null,
            version,
            HostAgentConfigRenderer.COLLECTOR_VERSION,
            problems.isEmpty() ? bodyText : null));
  }

  /** Assigns a profile to hosts, or removes their assignment. */
  @PutMapping("/api/v1/admin/host-agents/profile-assignments")
  @ArgosAudit(AuditEvent.HOST_AGENT_PROFILE_ASSIGNED)
  @Operation(
      operationId = "host_agent_profile_assignments_update",
      summary = "Assign a collection profile to hosts",
      description =
          "1 to 1000 host entities; profile_id null removes their assignment (they use their"
              + " token's default profile, else Default).")
  public Envelope<HostAgentProfileDtos.AssignResponse> assign(
      @RequestBody(required = false) HostAgentProfileDtos.AssignRequest body,
      HttpServletRequest request) {
    if (body == null || body.entityIds() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "entity_ids is required")
          .detail("entity_ids", "required");
    }
    List<Long> ids = new ArrayList<>();
    for (String e : body.entityIds()) {
      try {
        ids.add(EntityIds.parse(e));
      } catch (IllegalArgumentException | NullPointerException ex) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "entity_ids holds entity ids")
            .detail("entity_ids", "invalid");
      }
    }
    UUID profile =
        body.profileId() == null
            ? null
            : ObjectAccessPolicy.requireUuidV4(body.profileId(), "profile_id");
    int changed = settings.assign(actor(request), ids, profile);
    return Envelope.of(
        new HostAgentProfileDtos.AssignResponse((int) ids.stream().distinct().count(), changed));
  }

  /** Sets the default profile of a host token. */
  @PutMapping("/api/v1/admin/host-agents/tokens/{tokenId}/default-profile")
  @ArgosAudit(AuditEvent.HOST_AGENT_PROFILE_ASSIGNED)
  @Operation(
      operationId = "host_agent_tokens_default_profile_update",
      summary = "Set the default collection profile of a host token",
      description =
          "The profile the token's hosts use when no profile is assigned to them; null: the"
              + " built-in Default.")
  public Envelope<HostAgentProfileDtos.TokenDefaultResponse> tokenDefault(
      @PathVariable("tokenId") String tokenId,
      @RequestBody(required = false) HostAgentProfileDtos.TokenDefaultRequest body,
      HttpServletRequest request) {
    UUID token = ObjectAccessPolicy.requireUuidV4(tokenId, "tokenId");
    UUID profile =
        body == null || body.profileId() == null
            ? null
            : ObjectAccessPolicy.requireUuidV4(body.profileId(), "profile_id");
    settings.setTokenDefault(actor(request), token, profile);
    UUID now = settings.tokenDefault(token);
    return Envelope.of(
        new HostAgentProfileDtos.TokenDefaultResponse(
            token.toString(), now == null ? null : now.toString()));
  }

  private static UUID id(String profileId) {
    return ObjectAccessPolicy.requireUuidV4(profileId, "profileId");
  }

  private static Actor actor(HttpServletRequest request) {
    ArgosPrincipal principal =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    return Actor.user(principal, request);
  }
}
