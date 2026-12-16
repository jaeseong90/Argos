/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.enroll;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.Sensitive;
import io.argos.server.enrollment.EnrollmentCodes;
import io.argos.server.enrollment.EnrollmentService;
import io.argos.server.web.security.RateLimiter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The exchange of an enrollment code (docs/27 section 3.3.14 (3), ADR-0011 C-346, SEC-147): the
 * bootstrap scripts ({@code /install/host.sh}, {@code /install/java.sh}) send the code they were
 * given on the command line and receive the long-lived credential of the installation.
 *
 * <p>No session: the endpoint never reads or sets a cookie and is exempt from the CSRF check (the
 * code authenticates it; {@code CsrfFilter}). The answer is {@code Cache-Control: no-store} like
 * every {@code /api/**} response and holds flat values without quotes, backslashes or white space,
 * which the bootstrap extracts by key and checks with a pattern before it uses them. Refusals are
 * counted per client address: 10 within a minute block the address for 10 minutes (429).
 */
@RestController
@RequiresRole(Role.PUBLIC)
public class EnrollController {

  /** The exchange path. */
  public static final String PATH = "/api/v1/enroll";

  private final EnrollmentService service;

  public EnrollController(EnrollmentService service) {
    this.service = service;
  }

  /**
   * An exchange request.
   *
   * @param code the enrollment code ({@code argos_e_} and 32 base32 characters)
   * @param kind {@code host} or {@code java}, the bootstrap that sends it
   * @param hostName the machine's host name (required for host codes)
   * @param os the distribution ({@code ID} and version of {@code /etc/os-release}), or null
   * @param arch {@code amd64} or {@code arm64} (required for host codes)
   * @param packageFormat host codes: {@code rpm} or {@code tar.gz}, the collector package format
   */
  @Schema(name = "EnrollRequest")
  public record EnrollRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED) @Sensitive String code,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"host", "java"})
          String kind,
      @Schema(description = "Required for host codes") @JsonProperty("host_name")
          @Nullable String hostName,
      @Nullable String os,
      @Schema(allowableValues = {"amd64", "arm64"}) @Nullable String arch,
      @Schema(
              description = "Host codes: the collector package format",
              allowableValues = {"rpm", "tar.gz"})
          @JsonProperty("package")
          @Nullable String packageFormat) {

    @Override
    public String toString() {
      return "EnrollRequest[code=" + EnrollmentCodes.MASKED + ", kind=" + kind + "]";
    }
  }

  /**
   * The credential and the facts the bootstrap needs. Host answers carry the host fields, java
   * answers the java fields; the other kind's fields are absent.
   */
  @Schema(name = "EnrollResponse")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record EnrollResponse(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"host", "java"})
          String kind,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "host: a new host token; java: the agent token of the code")
          @Sensitive
          String token,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "host:port of the collector")
          @JsonProperty("collector_address")
          String collectorAddress,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("collector_tls")
          boolean collectorTls,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The TLS server name to check when it differs from the host, else empty")
          @JsonProperty("collector_server_name")
          String collectorServerName,
      @Schema(description = "host: the host name is bound to another host token already")
          @JsonProperty("bound_to_other_token")
          @Nullable Boolean boundToOtherToken,
      @Schema(description = "host: SHA-256 of /downloads/argos-host-agent.tar.gz")
          @JsonProperty("host_agent_tarball_sha256")
          @Nullable String hostAgentTarballSha256,
      @Schema(description = "host: the pinned collector version") @JsonProperty("otelcol_version")
          @Nullable String otelcolVersion,
      @Schema(description = "host: the collector package file of the host")
          @JsonProperty("package_file")
          @Nullable String packageFile,
      @Schema(description = "host: its pinned SHA-256") @JsonProperty("package_sha256")
          @Nullable String packageSha256,
      @Schema(description = "host: whether /downloads/host-agent/<package_file> serves it")
          @JsonProperty("package_on_server")
          @Nullable Boolean packageOnServer,
      @Schema(description = "java: the application name") @ArgosUntrusted @Nullable String app,
      @Schema(description = "java: the environment") @ArgosUntrusted @Nullable String env,
      @Schema(description = "java: SHA-256 of /downloads/argos-agent.tar.gz")
          @JsonProperty("agent_tarball_sha256")
          @Nullable String agentTarballSha256,
      @Schema(description = "java: SHA-256 of the agent jar") @JsonProperty("agent_jar_sha256")
          @Nullable String agentJarSha256,
      @Schema(description = "java: the agent version") @JsonProperty("agent_version")
          @Nullable String agentVersion) {

    static EnrollResponse of(EnrollmentService.Exchange e) {
      return new EnrollResponse(
          e.kind(),
          e.token(),
          e.collectorAddress(),
          e.collectorTls(),
          e.collectorServerName(),
          e.boundToOtherToken(),
          e.hostAgentTarballSha256(),
          e.otelcolVersion(),
          e.packageFile(),
          e.packageSha256(),
          e.packageOnServer(),
          e.app(),
          e.env(),
          e.agentTarballSha256(),
          e.agentJarSha256(),
          e.agentVersion());
    }

    @Override
    public String toString() {
      return "EnrollResponse[kind=" + kind + ", token=****]";
    }
  }

  /** Exchanges an enrollment code for the installation's credential. */
  @PostMapping(value = PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
  @ArgosAudit({
    AuditEvent.ENROLLMENT_USED,
    AuditEvent.ENROLLMENT_REFUSED,
    AuditEvent.HOST_TOKEN_ISSUED,
    AuditEvent.HOST_AGENT_PROFILE_ASSIGNED
  })
  @Operation(
      operationId = "enroll_exchange",
      summary = "Exchange an enrollment code",
      description =
          "Used by /install/host.sh and /install/java.sh, without a session. 401"
              + " enroll_code_invalid (detail code: unknown, expired, exhausted, revoked), 400"
              + " enroll_kind_mismatch, 429 rate_limited after 10 refusals a minute from an address"
              + " (for 10 minutes), 409 secret_unavailable, 404 when this server build has no"
              + " download for the installation.")
  public Envelope<EnrollResponse> enroll(
      @RequestBody(required = false) @Nullable EnrollRequest body, HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "code and kind are required")
          .detail("code", "required");
    }
    EnrollmentService.Exchange e =
        service.enroll(
            new EnrollmentService.EnrollCommand(
                body.code(),
                body.kind(),
                body.hostName(),
                body.os(),
                body.arch(),
                body.packageFormat()),
            new EnrollmentService.Client(
                RateLimiter.clientAddress(request),
                request.getHeader(HttpHeaders.USER_AGENT),
                request.getServerName()));
    return Envelope.of(EnrollResponse.of(e));
  }
}
