/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.hostagents;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.Sensitive;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.hostagent.HostAgentTracker.HostAgentView;
import io.argos.server.hostagent.HostTokenService;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.StoredHostToken;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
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
      @JsonProperty("last_used_at") @Nullable Instant lastUsedAt) {

    static HostTokenView of(StoredHostToken t, Instant now) {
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
          millis(t.lastUsedAt()));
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
              description = "Days until the token expires. Optional; no expiry when omitted.")
          @JsonProperty("expires_in_days")
          @Nullable Integer expiresInDays) {}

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
      @Schema(format = "uuid", description = "The host token of the last report")
          @JsonProperty("token_id")
          @Nullable String tokenId,
      @JsonProperty("retired_at") @Nullable Instant retiredAt,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<NginxEndpointView> nginx) {

    static HostAgentRow of(HostAgentView v) {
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
          millis(v.retiredAt()),
          nginx(v.nginx()));
    }

    static List<NginxEndpointView> nginx(Map<String, Instant> nginx) {
      return nginx.entrySet().stream()
          .map(e -> new NginxEndpointView(e.getKey(), millis(e.getValue())))
          .toList();
    }
  }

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
          String installCommand) {}
}
