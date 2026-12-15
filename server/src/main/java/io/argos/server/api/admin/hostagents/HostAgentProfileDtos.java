/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.hostagents;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.hostagent.settings.HostSettingsOptions;
import io.argos.server.hostagent.settings.HostSettingsService.ProfileView;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository.Profile;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of the collection profile API of the host agent (docs/14, docs/27 section 3.3.11, ADR-0011
 * C-342 (1)). Requests and responses have records of their own.
 */
final class HostAgentProfileDtos {

  private HostAgentProfileDtos() {}

  /** One collection profile. */
  record ProfileResponse(
      @Schema(requiredMode = RequiredMode.REQUIRED, format = "uuid") String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) String name,
      @Schema(requiredMode = RequiredMode.REQUIRED) String description,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The normalised option lines (install.sh syntax, one option a line, LF ends)")
          String options,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The option lines one by one")
          List<String> lines,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "1 at creation, +1 at every change of the options (the hosts' ETag is"
                      + " <id>-<version>)")
          int version,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The built-in Default: editable, never deleted")
          @JsonProperty("built_in")
          boolean builtIn,
      @Schema(description = "Name of the user of the last change") @JsonProperty("updated_by")
          @Nullable String updatedBy,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("updated_at") Instant updatedAt,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Hosts it is assigned to")
          int hosts,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Host tokens whose default profile it is")
          int tokens,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "Log paths a host with the default local policy refuses (log_root_not_default,"
                      + " log_name_not_default): hosts whose policy install.sh --allow-log-root"
                      + " or --allow-log-pattern widened accept them. Empty when there are none")
          List<OptionProblem> warnings) {

    static ProfileResponse of(ProfileView v) {
      Profile p = v.profile();
      return new ProfileResponse(
          p.id().toString(),
          p.name(),
          p.description(),
          p.options(),
          v.lines(),
          p.version(),
          p.builtIn(),
          p.updatedByName(),
          millis(p.updatedAt()),
          v.hosts(),
          v.tokens(),
          HostSettingsOptions.parse(p.options()).warnings().stream()
              .map(OptionProblem::of)
              .toList());
    }
  }

  /** {@code POST /admin/host-agents/profiles}. */
  record CreateProfileRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 64) @Nullable String name,
      @Schema(maxLength = 512, description = "Optional note") @Nullable String description,
      @Schema(
              description =
                  "Option lines in install.sh syntax: --env, --top-processes, --process,"
                      + " --nginx-status-url, --log, --nginx-access-log, --nginx-error-log,"
                      + " --journald[=units], --http-check, --custom-metrics-otlp,"
                      + " --custom-metrics-statsd. Optional: none (host metrics only)")
          @Nullable String options) {}

  /** {@code PUT /admin/host-agents/profiles/{profileId}}. */
  record UpdateProfileRequest(
      @Schema(
              description =
                  "The version the change was made on: 409 version_conflict when the profile"
                      + " changed meanwhile. Optional")
          @Nullable Integer version,
      @Schema(maxLength = 64, description = "Optional: unchanged when omitted")
          @Nullable String name,
      @Schema(maxLength = 512, description = "Optional: unchanged when omitted")
          @Nullable String description,
      @Schema(description = "Optional: unchanged when omitted") @Nullable String options) {}

  /** {@code POST /admin/host-agents/profiles/preview}. */
  record PreviewRequest(
      @Schema(description = "The option lines to check; omitted: the options of profile_id")
          @Nullable String options,
      @Schema(format = "uuid", description = "A stored profile to preview at its version")
          @JsonProperty("profile_id")
          @Nullable String profileId) {}

  /** One problem or warning of an option text. */
  record OptionProblem(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "1-based line; 0: the whole text")
          int line,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The option name, or empty")
          String option,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "A fixed snake_case reason")
          String code,
      @Schema(requiredMode = RequiredMode.REQUIRED) String message) {

    static OptionProblem of(HostSettingsOptions.Problem p) {
      return new OptionProblem(p.line(), p.option(), p.code(), p.message());
    }
  }

  /** The preview: the normalised lines, the problems and the rendered configuration. */
  record PreviewResponse(
      @Schema(requiredMode = RequiredMode.REQUIRED) boolean valid,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The normalised option lines")
          List<String> lines,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<OptionProblem> problems,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "Log paths hosts with the default local policy refuse (outside the default log"
                      + " directories, a file name that does not look like a log)")
          List<OptionProblem> warnings,
      @Schema(
              description =
                  "The configuration a host renders from these options in remote mode (TLS, the"
                      + " collector address of the server, no EC2 detector; the host keeps its own"
                      + " installation settings); null when the options are invalid")
          @Nullable String config,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The settings version the configuration carries (0: not stored)")
          int version,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("collector_version")
          String collectorVersion,
      @Schema(
              description =
                  "The body the host gets from GET /host-agent/settings; null when the options are"
                      + " invalid")
          @JsonProperty("settings_body")
          @Nullable String settingsBody) {}

  /** {@code PUT /admin/host-agents/profile-assignments}. */
  record AssignRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Host entity ids (1 to 1000)")
          @JsonProperty("entity_ids")
          @Nullable List<String> entityIds,
      @Schema(
              format = "uuid",
              description =
                  "The profile; null: remove the assignment (the hosts use their token's default"
                      + " profile, else Default)")
          @JsonProperty("profile_id")
          @Nullable String profileId) {}

  /** The outcome of an assignment. */
  record AssignResponse(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Hosts named") int hosts,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Hosts whose profile changed")
          int changed) {}

  /** {@code PUT /admin/host-agents/tokens/{tokenId}/default-profile}. */
  record TokenDefaultRequest(
      @Schema(format = "uuid", description = "The profile; null: the built-in Default")
          @JsonProperty("profile_id")
          @Nullable String profileId) {}

  /** The default profile of a host token. */
  record TokenDefaultResponse(
      @Schema(requiredMode = RequiredMode.REQUIRED, format = "uuid") @JsonProperty("token_id")
          String tokenId,
      @Schema(format = "uuid", description = "null: the built-in Default")
          @JsonProperty("default_profile_id")
          @Nullable String defaultProfileId) {}

  static Instant millis(Instant t) {
    return t.truncatedTo(ChronoUnit.MILLIS);
  }
}
