/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.enrollment;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.Sensitive;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository.StoredCode;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository.Use;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Request and response bodies of the enrollment code administration (14 §4, ADR-0011 C-346). */
final class EnrollmentDtos {

  private EnrollmentDtos() {}

  /**
   * A new enrollment code.
   *
   * @param kind {@code host} or {@code java}
   * @param name 1 to 64 characters
   * @param teams host codes: team ids (at most 20)
   * @param profileId host codes: the default collection profile of the issued host tokens
   * @param appId java codes: the application
   * @param env java codes: the environment (default: the application's)
   * @param maxUses 1 to 1000 (default 50)
   * @param expiresInHours 1 to 168 (default 24)
   * @param apiUrl the URL of this server the installing host reaches ({@code https://host[:port]
   *     [/path]}; {@code http} only when the collector runs without TLS), used in the command
   * @param runAsUser java codes: the user that runs the application ({@code --user}), or null
   */
  @Schema(name = "EnrollmentCodeCreateRequest")
  record CreateRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"host", "java"})
          String kind,
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 64) String name,
      @Schema(description = "Host codes: team ids, at most 20") @Nullable List<String> teams,
      @Schema(description = "Host codes: the default profile of the issued host tokens")
          @JsonProperty("profile_id")
          @Nullable String profileId,
      @Schema(description = "Java codes: the application") @JsonProperty("app_id")
          @Nullable Integer appId,
      @Schema(description = "Java codes: the environment, default the application's")
          @Nullable String env,
      @Schema(description = "1 to 1000, default 50") @JsonProperty("max_uses")
          @Nullable Integer maxUses,
      @Schema(description = "1 to 168, default 24") @JsonProperty("expires_in_hours")
          @Nullable Integer expiresInHours,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The URL of this server that the installing host reaches")
          @JsonProperty("api_url")
          String apiUrl,
      @Schema(description = "Java codes: the user that runs the application (--user)")
          @JsonProperty("run_as_user")
          @Nullable String runAsUser) {}

  /** One enrollment code (never the code itself). */
  @Schema(name = "EnrollmentCodeView")
  record CodeView(
      @Schema(requiredMode = RequiredMode.REQUIRED, format = "uuid") String id,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"host", "java"})
          String kind,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "argos_e_ and 4 characters")
          @JsonProperty("code_prefix")
          String codePrefix,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"active", "expired", "exhausted", "revoked"})
          String state,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("max_uses") int maxUses,
      @Schema(requiredMode = RequiredMode.REQUIRED) int uses,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("created_at") Instant createdAt,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("expires_at") Instant expiresAt,
      @JsonProperty("revoked_at") @Nullable Instant revokedAt,
      @JsonProperty("created_by_name") @ArgosUntrusted @Nullable String createdByName,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<String> teams,
      @JsonProperty("profile_id") @Nullable String profileId,
      @JsonProperty("app_id") @Nullable Integer appId,
      @ArgosUntrusted @Nullable String app,
      @ArgosUntrusted @Nullable String env,
      @Schema(description = "Java codes: the agent token issued with the code")
          @JsonProperty("app_token_id")
          @Nullable String appTokenId) {

    static CodeView of(StoredCode c, Instant now) {
      return new CodeView(
          c.id().toString(),
          c.kind(),
          c.name(),
          c.prefix(),
          c.state(now),
          c.maxUses(),
          c.uses(),
          c.createdAt(),
          c.expiresAt(),
          c.revokedAt(),
          c.createdByName(),
          c.teams().stream().map(Object::toString).toList(),
          c.profileId() == null ? null : c.profileId().toString(),
          c.appId(),
          c.appName(),
          c.env(),
          c.appTokenId() == null ? null : c.appTokenId().toString());
    }
  }

  /** A created code: the code is in this response once, with the commands that carry it. */
  @Schema(name = "EnrollmentCodeCreated")
  record Created(
      @Schema(requiredMode = RequiredMode.REQUIRED) CodeView enrollment,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Shown once, never again")
          @Sensitive
          String code,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The one-line command")
          @JsonProperty("install_command")
          @Sensitive
          String installCommand,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The command for a server certificate of a private CA")
          @JsonProperty("install_command_private_ca")
          @Sensitive
          String installCommandPrivateCa) {

    /** The prefix only, never the code. */
    @Override
    public String toString() {
      return "Created[" + enrollment.codePrefix() + "]";
    }
  }

  /** One exchange of a code. */
  @Schema(name = "EnrollmentUseView")
  record UseView(
      @Schema(requiredMode = RequiredMode.REQUIRED, format = "uuid") String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("used_at") Instant usedAt,
      @JsonProperty("host_name") @ArgosUntrusted @Nullable String hostName,
      @Nullable String address,
      @ArgosUntrusted @Nullable String os,
      @Nullable String arch,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"issued", "bound_to_other_token"})
          String result,
      @JsonProperty("host_token_id") @Nullable String hostTokenId,
      @Schema(description = "Host codes: the host entity") @JsonProperty("entity_id")
          @Nullable String entityId) {

    static UseView of(Use u) {
      return new UseView(
          u.id().toString(),
          u.usedAt(),
          u.hostName(),
          u.address(),
          u.os(),
          u.arch(),
          u.result(),
          u.hostTokenId() == null ? null : u.hostTokenId().toString(),
          u.entityId() == null ? null : Long.toUnsignedString(u.entityId()));
    }
  }
}
