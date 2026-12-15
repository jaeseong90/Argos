/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.hosts;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.hostagent.settings.HostSettingsService.HostSettingsView;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The remote collection settings of a host as the host list, the host detail and the host agent
 * administration show them (docs/27 section 3.3.11, ADR-0011 C-342, C-343 (5)): the profile the
 * host should use and where it comes from, the version it applied, the sync state and the host's
 * local policy summary.
 */
public record HostSettingsFacts(
    @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("profile_id") String profileId,
    @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("profile_name") String profileName,
    @Schema(
            requiredMode = RequiredMode.REQUIRED,
            allowableValues = {"host", "token", "default"},
            description =
                "Where the profile comes from: assigned to the host, the default profile of the"
                    + " host's token, or the built-in Default")
        @JsonProperty("profile_source")
        String profileSource,
    @Schema(requiredMode = RequiredMode.REQUIRED, description = "The profile's current version")
        @JsonProperty("desired_version")
        int desiredVersion,
    @Schema(
            requiredMode = RequiredMode.REQUIRED,
            description = "The version the host reports as applied; 0: none")
        @JsonProperty("applied_version")
        int appliedVersion,
    @Schema(
            requiredMode = RequiredMode.REQUIRED,
            allowableValues = {"applied", "pending", "rejected", "never"},
            description =
                "applied: the host runs the desired version; pending: not yet; rejected: the host"
                    + " refused the desired version (see reason); never: no status report yet"
                    + " (local mode or not installed with --api-url)")
        @JsonProperty("sync_state")
        String syncState,
    @Schema(description = "Why the host refused the desired version (the host's text)")
        @ArgosUntrusted
        @Nullable String reason,
    @Schema(description = "The host's last call of the settings endpoints")
        @JsonProperty("last_sync")
        @Nullable Instant lastSync,
    @Schema(description = "The host's last status report") @JsonProperty("last_status")
        @Nullable Instant lastStatus,
    @Schema(description = "The version of the host's sync script")
        @ArgosUntrusted
        @JsonProperty("sync_version")
        @Nullable String syncVersion,
    @Schema(
            allowableValues = {"remote", "local"},
            description = "The settings mode the host last reported")
        @Nullable String mode,
    @Schema(
            requiredMode = RequiredMode.REQUIRED,
            description =
                "The host's local policy summary (logs, log_roots, journald, process, http_check,"
                    + " custom_metrics, caps); empty when unknown")
        @ArgosUntrusted
        Map<String, String> policy,
    @Schema(description = "argos.settings.version of the host's exports")
        @JsonProperty("reported_version")
        @Nullable Integer reportedVersion,
    @Schema(
            allowableValues = {"remote", "local"},
            description = "argos.settings.mode of the host's exports")
        @JsonProperty("reported_mode")
        @Nullable String reportedMode) {

  /** The facts of a view. */
  public static HostSettingsFacts of(HostSettingsView v) {
    return new HostSettingsFacts(
        v.profileId().toString(),
        v.profileName(),
        v.source(),
        v.desiredVersion(),
        v.appliedVersion(),
        v.state(),
        v.reason(),
        v.lastSync(),
        v.lastStatus(),
        v.syncVersion(),
        v.mode(),
        v.policy(),
        v.reportedVersion(),
        v.reportedMode());
  }
}
