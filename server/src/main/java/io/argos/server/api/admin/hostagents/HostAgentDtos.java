/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.hostagents;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.hosts.HostSettingsFacts;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.Sensitive;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.hostagent.HostAgentTracker.HostAgentView;
import io.argos.server.hostagent.HostTokenService;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.hostagent.settings.HostSettingsService.HostSettingsView;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.StoredHostToken;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.TokenTeam;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of the host agent administration API (docs/27 section 4, ADR-0011 C-336). The host token
 * appears in exactly one response, once (issuance), and in no {@code toString()} (T-SEC-48b).
 */
final class HostAgentDtos {

  private HostAgentDtos() {}

  static @Nullable Instant millis(@Nullable Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
  }

  /** A team a host token gives its hosts. */
  record HostTokenTeam(
      @Schema(requiredMode = RequiredMode.REQUIRED, format = "uuid") String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name) {}

  /** One host token: no token, no hash. */
  record HostTokenView(
      @Schema(requiredMode = RequiredMode.REQUIRED, format = "uuid") @JsonProperty("token_id")
          String tokenId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "argos_h_ and the next 8 characters of the token")
          String prefix,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"active", "revoked", "expired"})
          String state,
      @Schema(description = "Name of the issuing user") @ArgosUntrusted @JsonProperty("created_by")
          @Nullable String createdBy,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("created_at") Instant createdAt,
      @Schema(description = "null: the token does not expire") @JsonProperty("expires_at")
          @Nullable Instant expiresAt,
      @JsonProperty("revoked_at") @Nullable Instant revokedAt,
      @JsonProperty("last_used_at") @Nullable Instant lastUsedAt,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The teams the token gives the hosts bound to it (ADR-0011 C-341 (1)), chosen"
                      + " at issuance")
          List<HostTokenTeam> teams,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "Active hosts bound to the token (at most argos.host-agent.max-hosts-"
                      + "per-token)")
          @JsonProperty("hosts")
          int hosts,
      @Schema(
              format = "uuid",
              description =
                  "The collection profile the token's hosts use when they have no assigned profile"
                      + " (ADR-0011 C-342 (1)); null: the built-in Default")
          @JsonProperty("default_profile_id")
          @Nullable String defaultProfileId) {

    static HostTokenView of(
        StoredHostToken t,
        Instant now,
        List<TokenTeam> teams,
        int hosts,
        @Nullable UUID defaultProfileId) {
      String state =
          t.revokedAt() != null ? "revoked" : t.authenticates(now) ? "active" : "expired";
      return new HostTokenView(
          t.id().toString(),
          t.name(),
          t.prefix(),
          state,
          t.createdByName(),
          millis(t.createdAt()),
          millis(t.expiresAt()),
          millis(t.revokedAt()),
          millis(t.lastUsedAt()),
          teams.stream().map(x -> new HostTokenTeam(x.id().toString(), x.name())).toList(),
          hosts,
          defaultProfileId == null ? null : defaultProfileId.toString());
    }
  }

  /** {@code POST /admin/host-agents/tokens}. */
  record IssueHostTokenRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              maxLength = HostTokenService.MAX_NAME_CHARS,
              description = "A label for the token, for example the environment or host group")
          @Nullable String name,
      @Schema(
              minimum = "1",
              maximum = "3650",
              description =
                  "Days until the token expires. Optional: 365 when omitted (ADR-0011 C-339"
                      + " (5)); not together with no_expiry.")
          @JsonProperty("expires_in_days")
          @Nullable Integer expiresInDays,
      @Schema(
              description =
                  "true: the token never expires (an explicit choice). Optional, default false.")
          @JsonProperty("no_expiry")
          @Nullable Boolean noExpiry,
      @Schema(
              description =
                  "Team ids (at most 20) the token gives the hosts bound to it (ADR-0011 C-341"
                      + " (1)). Optional.")
          @Nullable List<String> teams,
      @Schema(
              format = "uuid",
              description =
                  "The collection profile the token's hosts use when no profile is assigned to"
                      + " them (ADR-0011 C-342 (1)). Optional: the built-in Default.")
          @JsonProperty("default_profile_id")
          @Nullable String defaultProfileId) {}

  /** The issued host token, shown once. */
  record IssuedHostTokenResponse(
      @Schema(requiredMode = RequiredMode.REQUIRED, format = "uuid") @JsonProperty("token_id")
          String tokenId,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Shown once, never again")
          @Sensitive
          String token,
      @Schema(requiredMode = RequiredMode.REQUIRED) String prefix,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(description = "null: the token does not expire") @JsonProperty("expires_at")
          @Nullable Instant expiresAt,
      @Schema(
              description =
                  "The collector address (host:port) host agents should use, from the server"
                      + " setting argos.collector.public-address; null when it is not set")
          @JsonProperty("collector_address")
          @Nullable String collectorAddress) {

    static IssuedHostTokenResponse of(
        HostTokenService.Issued issued, @Nullable String collectorAddress) {
      StoredHostToken t = issued.stored();
      return new IssuedHostTokenResponse(
          t.id().toString(),
          issued.token(),
          t.prefix(),
          t.name(),
          millis(t.expiresAt()),
          collectorAddress);
    }

    /** The prefix only, never the token. */
    @Override
    public String toString() {
      return "IssuedHostTokenResponse[tokenId=" + tokenId + ", prefix=" + prefix + "]";
    }
  }

  /** One nginx endpoint of a host. */
  record NginxEndpointView(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "host:port of the status page")
          @ArgosUntrusted
          String endpoint,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Last points of the endpoint")
          @JsonProperty("last_seen")
          Instant lastSeen) {}

  /** One host of the host agent. */
  record HostAgentRow(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The host entity")
          @JsonProperty("entity_id")
          String entityId,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Host name of the last report")
          @ArgosUntrusted
          String host,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"active", "retired"})
          String state,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Whether the last report is within 60 seconds")
          boolean up,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("first_report")
          Instant firstReport,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("last_report") Instant lastReport,
      @ArgosUntrusted @JsonProperty("agent_version") @Nullable String agentVersion,
      @ArgosUntrusted @Nullable String os,
      @Schema(
              format = "uuid",
              description =
                  "The host token the host is bound to (ADR-0011 C-339 (2)); null: unbound, the"
                      + " next report binds it")
          @JsonProperty("token_id")
          @Nullable String tokenId,
      @Schema(description = "When the host was bound to its token") @JsonProperty("bound_at")
          @Nullable Instant boundAt,
      @JsonProperty("retired_at") @Nullable Instant retiredAt,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<NginxEndpointView> nginx,
      @Schema(
              description =
                  "Whether the collector is older than the version this server pins (ADR-0011"
                      + " C-344 (2)); null when unknown")
          @JsonProperty("agent_outdated")
          @Nullable Boolean agentOutdated,
      @Schema(description = "The remote collection settings; null when they cannot be read")
          @Nullable HostSettingsFacts settings) {

    static HostAgentRow of(HostAgentView v) {
      return of(v, null);
    }

    static HostAgentRow of(HostAgentView v, @Nullable HostSettingsView settings) {
      return new HostAgentRow(
          EntityIds.format(v.entityId()),
          v.hostName(),
          v.state(),
          v.up(),
          millis(v.firstReport()),
          millis(v.lastReport()),
          v.agentVersion(),
          v.os(),
          v.tokenId() == null ? null : v.tokenId().toString(),
          millis(v.boundAt()),
          millis(v.retiredAt()),
          nginx(v.nginx()),
          HostSettingsService.outdated(v.agentVersion()),
          settings == null ? null : HostSettingsFacts.of(settings));
    }

    static List<NginxEndpointView> nginx(Map<String, Instant> nginx) {
      return nginx.entrySet().stream()
          .map(e -> new NginxEndpointView(e.getKey(), millis(e.getValue())))
          .toList();
    }
  }

  /** {@code POST /admin/host-agents/{entityId}/rebind}. */
  record HostAgentRebindRequest(
      @Schema(
              format = "uuid",
              description =
                  "The host token to bind the host to now (it must authenticate). Omitted: the"
                      + " host is unbound and its next accepted report binds it.")
          @JsonProperty("token_id")
          @Nullable String tokenId) {}

  /** {@code PUT /admin/host-agents/{entityId}}. */
  record HostAgentStateRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"active", "retired"})
          @Nullable String state) {}

  /** {@code GET /admin/host-agents/config}: the configuration file, no token. */
  record HostAgentConfigView(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The configuration file (YAML) for /etc/argos-host-agent/config.yaml; the host"
                      + " token is not in it")
          String config,
      @Schema(requiredMode = RequiredMode.REQUIRED, example = "config.yaml")
          @JsonProperty("file_name")
          String fileName,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The otelcol-contrib version the configuration and installer use")
          @JsonProperty("collector_version")
          String collectorVersion,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The install.sh command line with the same choices (no token)")
          @JsonProperty("install_command")
          String installCommand,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"local", "remote"},
              description =
                  "remote: the host takes its collection options from the server (install.sh"
                      + " --api-url, ADR-0011 C-342 (2)); the install command then has no"
                      + " collection option and the configuration shows the profile's options")
          String mode) {}
}
