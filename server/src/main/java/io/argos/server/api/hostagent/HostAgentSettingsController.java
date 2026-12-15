/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.hostagent;

import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.Sensitive;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.web.security.RateLimiter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The settings endpoints of the host agent's sync script (docs/27 section 3.3.11, ADR-0011 C-342
 * (3), SEC-145): authenticated by the host token ({@code Authorization: Bearer argos_h_...}), never
 * by a session; no cookie is read or set and every answer is {@code Cache-Control: no-store}. The
 * role interceptor sees them as {@code PUBLIC} because no session stands behind them; the handlers
 * refuse every request without a valid host token (401) before doing anything. CSRF does not apply
 * to {@code POST .../status} with a Bearer header (CsrfFilter).
 */
@RestController
@RequiresRole(Role.PUBLIC)
public class HostAgentSettingsController {

  static final String TEXT = "text/plain;charset=utf-8";

  private final HostSettingsService settings;

  public HostAgentSettingsController(HostSettingsService settings) {
    this.settings = settings;
  }

  /** The collection options of a host (the shared contract of docs/27 section 3.3.11). */
  @GetMapping("/api/v1/host-agent/settings")
  @Operation(
      operationId = "host_agent_settings_get",
      summary = "Get the collection settings of a host (host token)",
      description =
          "For argos-host-agent-sync with Authorization: Bearer argos_h_... (never a session):"
              + " text/plain lines '# argos-host-settings 1', '# profile <name>', '# version <n>',"
              + " then one option a line in install.sh syntax; ETag \"<profile id>-<version>\";"
              + " 304 when If-None-Match matches. The host is resolved like the OTLP intake"
              + " (normalised name, aliases); 401 for a bad, revoked or expired token, 403 for a"
              + " host bound to another token, 429 with Retry-After beyond one request per host"
              + " and 10 s or 100 per token and second.",
      responses = {
        @ApiResponse(
            responseCode = "200",
            description = "The settings body",
            content = @Content(mediaType = "text/plain", schema = @Schema(type = "string"))),
        @ApiResponse(responseCode = "304", description = "Not modified (If-None-Match)")
      })
  public void get(
      @Parameter(hidden = true)
          @Sensitive
          @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
          @Nullable String authorization,
      @Parameter(description = "The host name the host agent reports (host.name)")
          @RequestParam(value = "host", required = false)
          @Nullable String host,
      @Parameter(description = "The EC2 instance id (i-...), when on EC2; checked, never merged")
          @RequestParam(value = "instance_id", required = false)
          @Nullable String instanceId,
      @Parameter(description = "The ETag of the settings the host runs")
          @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false)
          @Nullable String ifNoneMatch,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    HostSettingsService.SettingsAnswer answer =
        settings.settings(
            authorization, host, instanceId, ifNoneMatch, RateLimiter.clientAddress(request));
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.setHeader(HttpHeaders.ETAG, answer.etag());
    if (answer.status() == HttpServletResponse.SC_NOT_MODIFIED) {
      response.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
      return;
    }
    byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType(TEXT);
    response.setContentLength(body.length);
    response.getOutputStream().write(body);
  }

  /** The outcome of a host's last sync. */
  @PostMapping("/api/v1/host-agent/settings/status")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.HOST_AGENT_SETTINGS_REJECTED)
  @Operation(
      operationId = "host_agent_settings_status",
      summary = "Report the settings sync outcome of a host (host token)",
      description =
          "For argos-host-agent-sync with Authorization: Bearer argos_h_...: text/plain lines"
              + " 'key value': host, version (0: none), state applied|rejected|unchanged, reason"
              + " (with rejected, at most 500 characters), agent, sync, mode, policy, os. A"
              + " rejection is audited at most once an hour per host and version. 204.",
      requestBody =
          @io.swagger.v3.oas.annotations.parameters.RequestBody(
              content = @Content(mediaType = "text/plain", schema = @Schema(type = "string"))))
  public void status(
      @Parameter(hidden = true)
          @Sensitive
          @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
          @Nullable String authorization,
      @RequestBody(required = false) byte @Nullable [] body,
      HttpServletRequest request,
      HttpServletResponse response) {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    settings.status(authorization, body, RateLimiter.clientAddress(request));
  }
}
