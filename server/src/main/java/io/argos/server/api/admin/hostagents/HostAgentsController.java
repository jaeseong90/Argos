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
import io.argos.server.hostagent.HostAgentConfigRenderer.Options;
import io.argos.server.hostagent.HostAgentConfigRenderer.WatchedProcess;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostTokenService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The host agent administration (docs/27 section 4, ADR-0011 C-336), administrators only: host
 * tokens (list, issue, revoke), the hosts that report through a host agent (state, version,
 * retirement) and the configuration generator (the same template as {@code
 * deploy/host-agent/config.yaml.tmpl}; the token is never in it). Every {@code /api/**} response is
 * {@code Cache-Control: no-store}.
 */
@RestController
@RequiresRole(Role.ADMIN)
public class HostAgentsController {

  private final HostTokenService tokens;
  private final HostAgentTracker agents;
  private final HostAgentConfigRenderer renderer = new HostAgentConfigRenderer();
  private final Clock clock;
  private final @Nullable String collectorAddress;

  public HostAgentsController(
      HostTokenService tokens, HostAgentTracker agents, ArgosProperties properties, Clock clock) {
    this.tokens = tokens;
    this.agents = agents;
    this.clock = clock;
    this.collectorAddress = properties.collector().publicAddress();
  }

  /** The host tokens, newest first (no token, no hash). */
  @GetMapping("/api/v1/admin/host-agents/tokens")
  public Envelope<List<HostAgentDtos.HostTokenView>> tokens() {
    Instant now = clock.instant();
    return Envelope.of(
        tokens.list().stream().map(t -> HostAgentDtos.HostTokenView.of(t, now)).toList());
  }

  /** Issues a host token; the token is in this response once. */
  @PostMapping("/api/v1/admin/host-agents/tokens")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.HOST_TOKEN_ISSUED)
  public Envelope<HostAgentDtos.IssuedHostTokenResponse> issue(
      @RequestBody(required = false) HostAgentDtos.IssueHostTokenRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "name is required")
          .detail("name", "required");
    }
    return Envelope.of(
        HostAgentDtos.IssuedHostTokenResponse.of(
            tokens.issue(actor(request), body.name(), body.expiresInDays()), collectorAddress));
  }

  /** Revokes a host token; the OTLP intake refuses it within 5 seconds. */
  @DeleteMapping("/api/v1/admin/host-agents/tokens/{tokenId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.HOST_TOKEN_REVOKED)
  public void revoke(
      @PathVariable("tokenId") String tokenId,
      @RequestParam(value = "reason", required = false) @Nullable String reason,
      HttpServletRequest request) {
    UUID id = ObjectAccessPolicy.requireUuidV4(tokenId, "tokenId");
    tokens.revoke(actor(request), id, reason);
  }

  /** The hosts that reported through a host agent: state, last report, version, os, nginx. */
  @GetMapping("/api/v1/admin/host-agents")
  public Envelope<List<HostAgentDtos.HostAgentRow>> agents() {
    return Envelope.of(agents.list().stream().map(HostAgentDtos.HostAgentRow::of).toList());
  }

  /** Retires a host (no more host_agent_up, its down alert ends) or makes it active again. */
  @PutMapping("/api/v1/admin/host-agents/{entityId}")
  @ArgosAudit(AuditEvent.HOST_AGENT_RETIRED)
  public Envelope<HostAgentDtos.HostAgentRow> state(
      @PathVariable("entityId") String entityId,
      @RequestBody(required = false) HostAgentDtos.HostAgentStateRequest body,
      HttpServletRequest request) {
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    String state = body == null ? null : body.state();
    if (!"retired".equals(state) && !"active".equals(state)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "state must be active or retired")
          .detail("state", "invalid");
    }
    return Envelope.of(
        HostAgentDtos.HostAgentRow.of(
            agents
                .state(actor(request), id, "retired".equals(state))
                .orElseThrow(
                    () ->
                        new ApiException(
                            ErrorCode.NOT_FOUND, "No host reported through a host agent"))));
  }

  /**
   * The configuration file of a host agent for the given choices (the options of {@code
   * install.sh}); no token. {@code server} defaults to {@code argos.collector.public-address}.
   */
  @GetMapping("/api/v1/admin/host-agents/config")
  public Envelope<HostAgentDtos.HostAgentConfigView> config(
      @RequestParam(value = "server", required = false) @Nullable String server,
      @RequestParam(value = "env", required = false) @Nullable String env,
      @RequestParam(value = "process", required = false) @Nullable List<String> process,
      @RequestParam(value = "nginx_status_url", required = false) @Nullable List<String> nginx,
      @RequestParam(value = "ca_file", required = false) @Nullable String caFile,
      @RequestParam(value = "server_name", required = false) @Nullable String serverName,
      @RequestParam(value = "ec2", required = false) @Nullable Boolean ec2,
      @RequestParam(value = "plaintext", required = false) @Nullable Boolean plaintext) {
    String target = blank(server) ? collectorAddress : server.strip();
    if (blank(target)) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST,
              "server is required (host:port of the collector) when argos.collector.public-address"
                  + " is not set")
          .detail("server", "required");
    }
    List<WatchedProcess> processes = new ArrayList<>();
    try {
      if (process != null) {
        for (String p : process) {
          processes.add(HostAgentConfigRenderer.process(p));
        }
      }
      Options o =
          new Options(
              target,
              blank(env) ? null : env.strip(),
              HostAgentConfigRenderer.COLLECTOR_VERSION,
              blank(caFile) ? null : caFile.strip(),
              blank(serverName) ? null : serverName.strip(),
              Boolean.TRUE.equals(plaintext),
              Boolean.TRUE.equals(ec2),
              processes,
              nginx == null ? List.of() : nginx.stream().map(String::strip).toList());
      String config = renderer.render(o);
      return Envelope.of(
          new HostAgentDtos.HostAgentConfigView(
              config, "config.yaml", HostAgentConfigRenderer.COLLECTOR_VERSION, command(o)));
    } catch (HostAgentConfigRenderer.InvalidOptionException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, e.getMessage())
          .detail(e.option(), "invalid");
    }
  }

  /** The install.sh command line of {@code o} (the token file path, never a token). */
  static String command(Options o) {
    StringBuilder b =
        new StringBuilder("sudo sh install.sh --server ")
            .append(o.server())
            .append(" --token-file /root/argos-host-token");
    if (o.caFile() != null) {
      b.append(" --ca-file ").append(o.caFile());
    }
    if (o.serverName() != null) {
      b.append(" --server-name ").append(o.serverName());
    }
    if (o.plaintext()) {
      b.append(" --plaintext");
    }
    if (o.env() != null) {
      b.append(" --env ").append(o.env());
    }
    b.append(o.ec2() ? " --ec2 on" : " --ec2 auto");
    for (WatchedProcess p : o.processes()) {
      b.append(" --process '").append(p.name()).append('=').append(p.regex()).append('\'');
    }
    for (String url : o.nginxUrls()) {
      b.append(" --nginx-status-url ").append(url);
    }
    return b.append(" --package <otelcol-contrib rpm>").toString();
  }

  private static boolean blank(@Nullable String s) {
    return s == null || s.isBlank();
  }

  private static Actor actor(HttpServletRequest request) {
    ArgosPrincipal principal =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    return Actor.user(principal, request);
  }
}
