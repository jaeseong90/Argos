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
import io.argos.server.hostagent.HostAgentTracker.HostAgentView;
import io.argos.server.hostagent.HostTokenService;
import io.argos.server.hostagent.settings.HostLogPolicy;
import io.argos.server.hostagent.settings.HostSettingsOptions;
import io.argos.server.hostagent.settings.HostSettingsRendering;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.hostagent.settings.HostSettingsService.HostSettingsView;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository.Profile;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.StoredHostToken;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.TokenTeam;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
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
 * The host agent administration (docs/27 section 4, ADR-0011 C-336, C-339, C-341), administrators
 * only: host tokens (list, issue with an expiry and teams, revoke), the hosts that report through a
 * host agent (state, version, binding, retirement, rebind) and the configuration generator (the
 * same template as {@code deploy/host-agent/config.yaml.tmpl}; the token is never in it). Every
 * {@code /api/**} response is {@code Cache-Control: no-store}.
 */
@RestController
@RequiresRole(Role.ADMIN)
public class HostAgentsController {

  /** The Argos API base URL of {@code install.sh --api-url} (lib.sh {@code ha_check_api_url}). */
  static final Pattern API_URL =
      Pattern.compile(
          "https?://(\\[[0-9A-Fa-f:.]{2,45}\\]|[A-Za-z0-9.-]{1,253})(:[0-9]{1,5})?"
              + "(/[A-Za-z0-9._~/-]*)?");

  /** A directory of {@code install.sh --allow-log-root}. */
  static final Pattern LOG_ROOT = Pattern.compile("/[A-Za-z0-9._/-]{1,200}");

  /** A file name pattern of {@code install.sh --allow-log-pattern}. */
  static final Pattern LOG_PATTERN = Pattern.compile("[\\]A-Za-z0-9._*?\\[-]{1,64}");

  /** The features of {@code install.sh --deny-remote}. */
  static final List<String> DENY_FEATURES =
      List.of("logs", "journald", "process", "http_check", "custom_metrics");

  private final HostTokenService tokens;
  private final HostAgentTracker agents;
  private final HostSettingsService settings;
  private final HostAgentConfigRenderer renderer = new HostAgentConfigRenderer();
  private final Clock clock;
  private final @Nullable String collectorAddress;

  public HostAgentsController(
      HostTokenService tokens,
      HostAgentTracker agents,
      HostSettingsService settings,
      ArgosProperties properties,
      Clock clock) {
    this.tokens = tokens;
    this.agents = agents;
    this.settings = settings;
    this.clock = clock;
    this.collectorAddress = properties.collector().publicAddress();
  }

  /** The host tokens, newest first (no token, no hash). */
  @GetMapping("/api/v1/admin/host-agents/tokens")
  public Envelope<List<HostAgentDtos.HostTokenView>> tokens() {
    Instant now = clock.instant();
    Map<UUID, List<TokenTeam>> teams = tokens.teams();
    Map<UUID, UUID> defaults = settings.tokenDefaults();
    return Envelope.of(
        tokens.list().stream()
            .map(
                t ->
                    HostAgentDtos.HostTokenView.of(
                        t,
                        now,
                        teams.getOrDefault(t.id(), List.of()),
                        agents.activeHosts(t.id()),
                        defaults.get(t.id())))
            .toList());
  }

  /** Issues a host token; the token is in this response once. */
  @PostMapping("/api/v1/admin/host-agents/tokens")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit({AuditEvent.HOST_TOKEN_ISSUED, AuditEvent.HOST_AGENT_PROFILE_ASSIGNED})
  public Envelope<HostAgentDtos.IssuedHostTokenResponse> issue(
      @RequestBody(required = false) HostAgentDtos.IssueHostTokenRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "name is required")
          .detail("name", "required");
    }
    List<UUID> teams = new ArrayList<>();
    if (body.teams() != null) {
      for (String t : body.teams()) {
        teams.add(ObjectAccessPolicy.requireUuidV4(t, "teams"));
      }
    }
    UUID profile = null;
    if (body.defaultProfileId() != null) {
      profile = ObjectAccessPolicy.requireUuidV4(body.defaultProfileId(), "default_profile_id");
      if (settings.find(profile).isEmpty()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "The profile does not exist")
            .detail("default_profile_id", "not_found");
      }
    }
    Actor actor = actor(request);
    HostTokenService.Issued issued =
        tokens.issue(
            actor, body.name(), body.expiresInDays(), Boolean.TRUE.equals(body.noExpiry()), teams);
    if (profile != null) {
      settings.setTokenDefault(actor, issued.stored().id(), profile);
    }
    return Envelope.of(HostAgentDtos.IssuedHostTokenResponse.of(issued, collectorAddress));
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

  /**
   * The hosts that reported through a host agent: state, last report, version (and whether it is
   * older than the pinned collector), os, nginx, the remote collection settings.
   */
  @GetMapping("/api/v1/admin/host-agents")
  public Envelope<List<HostAgentDtos.HostAgentRow>> agents() {
    List<HostAgentView> views = agents.list();
    Map<Long, @Nullable UUID> hosts = new LinkedHashMap<>();
    for (HostAgentView v : views) {
      hosts.put(v.entityId(), v.tokenId());
    }
    Map<Long, HostSettingsView> byHost = settings.views(hosts);
    return Envelope.of(
        views.stream()
            .map(v -> HostAgentDtos.HostAgentRow.of(v, byHost.get(v.entityId())))
            .toList());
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
   * Rebinds a host (ADR-0011 C-339 (2)): without a token the host is unbound and its next accepted
   * report binds it to that report's token; with {@code token_id} it is bound to that token now
   * (the token's teams are added). Reports through any other token are refused.
   */
  @PostMapping("/api/v1/admin/host-agents/{entityId}/rebind")
  @ArgosAudit(AuditEvent.HOST_AGENT_REBOUND)
  public Envelope<HostAgentDtos.HostAgentRow> rebind(
      @PathVariable("entityId") String entityId,
      @RequestBody(required = false) HostAgentDtos.HostAgentRebindRequest body,
      HttpServletRequest request) {
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    UUID token = null;
    if (body != null && body.tokenId() != null) {
      token = ObjectAccessPolicy.requireUuidV4(body.tokenId(), "token_id");
      StoredHostToken t =
          tokens
              .get(token)
              .orElseThrow(
                  () ->
                      new ApiException(ErrorCode.INVALID_REQUEST, "The host token does not exist")
                          .detail("token_id", "not_found"));
      if (!t.authenticates(clock.instant())) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "The host token is revoked or expired")
            .detail("token_id", "not_active");
      }
    }
    return Envelope.of(
        HostAgentDtos.HostAgentRow.of(
            agents
                .rebind(
                    actor(request),
                    id,
                    token,
                    t -> tokens.get(t).map(StoredHostToken::prefix).orElse("unknown"))
                .orElseThrow(
                    () ->
                        new ApiException(
                            ErrorCode.NOT_FOUND, "No host reported through a host agent"))));
  }

  /**
   * The configuration file of a host agent for the given choices (the options of {@code
   * install.sh}); no token. {@code server} defaults to {@code argos.collector.public-address}.
   *
   * <p>With {@code api_url} (and {@code remote_settings} not false) the host takes its collection
   * options from the server (ADR-0011 C-342 (2)): the install command has no collection option
   * (install.sh refuses them in remote mode), only the installation options, {@code --api-url} and
   * the local policy flags; the configuration shows what the host renders from the collection
   * profile {@code profile_id} (the built-in Default when omitted).
   *
   * <p>{@code telemetry_port} ({@code install.sh --telemetry-port}, both modes) is checked like
   * install.sh checks it; the configuration is rendered with it and the command carries it unless
   * it is the default 8888.
   */
  @GetMapping("/api/v1/admin/host-agents/config")
  public Envelope<HostAgentDtos.HostAgentConfigView> config(
      @RequestParam(value = "server", required = false) @Nullable String server,
      @RequestParam(value = "env", required = false) @Nullable String env,
      @RequestParam(value = "process", required = false) @Nullable List<String> process,
      @RequestParam(value = "nginx_status_url", required = false) @Nullable List<String> nginx,
      @RequestParam(value = "ca_file", required = false) @Nullable String caFile,
      @RequestParam(value = "server_name", required = false) @Nullable String serverName,
      @Parameter(
              description =
                  "The EC2 detector: true --ec2 on, false --ec2 off, omitted --ec2 auto (on when"
                      + " install.sh finds EC2 instance metadata; the preview has no detector)")
          @RequestParam(value = "ec2", required = false)
          @Nullable Boolean ec2,
      @RequestParam(value = "plaintext", required = false) @Nullable Boolean plaintext,
      @Parameter(
              description =
                  "Log files to send (ADR-0011 C-340): <glob>[=<source>], an absolute path with"
                      + " * ? [ ] and ** for directories; source default file")
          @RequestParam(value = "log", required = false)
          @Nullable List<String> log,
      @RequestParam(value = "nginx_access_log", required = false)
          @Nullable List<String> nginxAccessLog,
      @RequestParam(value = "nginx_error_log", required = false)
          @Nullable List<String> nginxErrorLog,
      @Parameter(description = "Send the system journal (info and above)")
          @RequestParam(value = "journald", required = false)
          @Nullable Boolean journald,
      @Parameter(description = "The journal units to send (all when empty); implies journald")
          @RequestParam(value = "journald_unit", required = false)
          @Nullable List<String> journaldUnit,
      @Parameter(
              description =
                  "The top processes by CPU and by memory (0 to 50, 0 off; ADR-0011 C-343 (1))")
          @RequestParam(value = "top_processes", required = false)
          @Nullable Integer topProcesses,
      @Parameter(
              description =
                  "HTTP checks <name>=<url> (at most 20, http or https, no user information;"
                      + " ADR-0011 C-343 (2))")
          @RequestParam(value = "http_check", required = false)
          @Nullable List<String> httpCheck,
      @Parameter(description = "Receive custom metrics by OTLP on 127.0.0.1:4317 and 4318")
          @RequestParam(value = "custom_metrics_otlp", required = false)
          @Nullable Boolean customMetricsOtlp,
      @Parameter(description = "Receive custom metrics by DogStatsD on this UDP port of 127.0.0.1")
          @RequestParam(value = "custom_metrics_statsd", required = false)
          @Nullable Integer customMetricsStatsd,
      @Parameter(
              description =
                  "The Argos address for remote settings (install.sh --api-url,"
                      + " https://host[:port][/path]; http only with plaintext). Turns on remote"
                      + " settings unless remote_settings is false")
          @RequestParam(value = "api_url", required = false)
          @Nullable String apiUrl,
      @Parameter(description = "false: --remote-settings off (local mode with an api_url)")
          @RequestParam(value = "remote_settings", required = false)
          @Nullable Boolean remoteSettings,
      @Parameter(description = "Extra log directories the local policy allows (--allow-log-root)")
          @RequestParam(value = "allow_log_root", required = false)
          @Nullable List<String> allowLogRoot,
      @Parameter(
              description =
                  "Extra log file name patterns the local policy allows (--allow-log-pattern)")
          @RequestParam(value = "allow_log_pattern", required = false)
          @Nullable List<String> allowLogPattern,
      @Parameter(
              description =
                  "Features the server may not turn on (--deny-remote): logs, journald, process,"
                      + " http_check, custom_metrics")
          @RequestParam(value = "deny_remote", required = false)
          @Nullable List<String> denyRemote,
      @Parameter(
              description =
                  "Remote mode: the collection profile whose configuration is shown (default the"
                      + " built-in Default)")
          @RequestParam(value = "profile_id", required = false)
          @Nullable String profileId,
      @Parameter(
              description =
                  "The port on 127.0.0.1 where the agent serves its own metrics (install.sh"
                      + " --telemetry-port, both modes): 1024 to 65535, not 4317 or 4318; default"
                      + " 8888. The command carries --telemetry-port when it is not 8888 and the"
                      + " configuration uses it; never a remote setting")
          @RequestParam(value = "telemetry_port", required = false)
          @Nullable Integer telemetryPort) {
    String target = blank(server) ? collectorAddress : server.strip();
    if (blank(target)) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST,
              "server is required (host:port of the collector) when argos.collector.public-address"
                  + " is not set")
          .detail("server", "required");
    }
    int telemetry = HostAgentConfigRenderer.DEFAULT_TELEMETRY_PORT;
    if (telemetryPort != null) {
      try {
        telemetry = HostAgentConfigRenderer.telemetryPort(Integer.toString(telemetryPort));
      } catch (HostAgentConfigRenderer.InvalidOptionException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, e.getMessage())
            .detail("telemetry_port", "invalid");
      }
    }
    boolean plain = Boolean.TRUE.equals(plaintext);
    String api = blank(apiUrl) ? null : apiUrl.strip();
    if (api != null && (!API_URL.matcher(api).matches() || (api.startsWith("http:") && !plain))) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST,
              "api_url is https://host[:port][/path] (http only with plaintext)")
          .detail("api_url", "invalid");
    }
    boolean remote = api != null && !Boolean.FALSE.equals(remoteSettings);
    Install install =
        new Install(
            api,
            remote,
            ec2,
            policyList(allowLogRoot, LOG_ROOT, "allow_log_root"),
            policyList(allowLogPattern, LOG_PATTERN, "allow_log_pattern"),
            denyList(denyRemote));
    if (remote) {
      Map<String, Boolean> collection = new LinkedHashMap<>();
      collection.put("env", !blank(env));
      collection.put("process", process != null && !process.isEmpty());
      collection.put("nginx_status_url", nginx != null && !nginx.isEmpty());
      collection.put("log", log != null && !log.isEmpty());
      collection.put("nginx_access_log", nginxAccessLog != null && !nginxAccessLog.isEmpty());
      collection.put("nginx_error_log", nginxErrorLog != null && !nginxErrorLog.isEmpty());
      collection.put("journald", Boolean.TRUE.equals(journald));
      collection.put("journald_unit", journaldUnit != null && !journaldUnit.isEmpty());
      collection.put("top_processes", topProcesses != null);
      collection.put("http_check", httpCheck != null && !httpCheck.isEmpty());
      collection.put("custom_metrics_otlp", Boolean.TRUE.equals(customMetricsOtlp));
      collection.put("custom_metrics_statsd", customMetricsStatsd != null);
      for (Map.Entry<String, Boolean> e : collection.entrySet()) {
        if (e.getValue()) {
          throw new ApiException(
                  ErrorCode.INVALID_REQUEST,
                  "With remote settings the collection options come from a collection profile;"
                      + " install.sh refuses them")
              .detail(e.getKey(), "not_in_remote_mode");
        }
      }
      return Envelope.of(
          remoteConfig(target, caFile, serverName, plain, ec2, install, profileId, telemetry));
    } else if (profileId != null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "profile_id is for remote settings")
          .detail("profile_id", "not_in_local_mode");
    }
    List<WatchedProcess> processes = new ArrayList<>();
    try {
      if (process != null) {
        for (String p : process) {
          processes.add(HostAgentConfigRenderer.process(p));
        }
      }
      List<HostAgentConfigRenderer.LogFile> files = new ArrayList<>();
      if (log != null) {
        for (String l : log) {
          files.add(HostAgentConfigRenderer.logFile(l));
        }
      }
      List<String> units = journaldUnit == null ? List.of() : stripped(journaldUnit);
      HostAgentConfigRenderer.Logs logs =
          new HostAgentConfigRenderer.Logs(
              files,
              nginxAccessLog == null ? List.of() : stripped(nginxAccessLog),
              nginxErrorLog == null ? List.of() : stripped(nginxErrorLog),
              Boolean.TRUE.equals(journald) || !units.isEmpty(),
              units);
      List<HostAgentConfigRenderer.HttpCheck> checks = new ArrayList<>();
      if (httpCheck != null) {
        for (String c : httpCheck) {
          checks.add(HostAgentConfigRenderer.httpCheck(c == null ? "" : c.strip()));
        }
      }
      int top =
          topProcesses == null
              ? 0
              : HostAgentConfigRenderer.topProcesses(Integer.toString(topProcesses));
      Integer statsd =
          customMetricsStatsd == null
              ? null
              : HostAgentConfigRenderer.statsdPort(Integer.toString(customMetricsStatsd));
      Options o =
          new Options(
              target,
              blank(env) ? null : env.strip(),
              HostAgentConfigRenderer.COLLECTOR_VERSION,
              blank(caFile) ? null : caFile.strip(),
              blank(serverName) ? null : serverName.strip(),
              plain,
              Boolean.TRUE.equals(ec2),
              processes,
              nginx == null ? List.of() : nginx.stream().map(String::strip).toList(),
              logs,
              new HostAgentConfigRenderer.Extras(
                  top, checks, Boolean.TRUE.equals(customMetricsOtlp), statsd, 0, "local"),
              telemetry);
      String config = renderer.render(o);
      return Envelope.of(
          new HostAgentDtos.HostAgentConfigView(
              config,
              "config.yaml",
              HostAgentConfigRenderer.COLLECTOR_VERSION,
              command(o, install),
              "local"));
    } catch (HostAgentConfigRenderer.InvalidOptionException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, e.getMessage())
          .detail(e.option(), "invalid");
    }
  }

  /**
   * The installation choices beyond {@link Options}: the EC2 mode, remote settings and the local
   * policy flags.
   *
   * @param apiUrl the {@code --api-url}, or null
   * @param remote whether remote settings are on
   * @param ec2 true on, false off, null auto
   * @param logRoots {@code --allow-log-root} directories
   * @param logPatterns {@code --allow-log-pattern} patterns
   * @param denied {@code --deny-remote} features
   */
  record Install(
      @Nullable String apiUrl,
      boolean remote,
      @Nullable Boolean ec2,
      List<String> logRoots,
      List<String> logPatterns,
      List<String> denied) {

    /** Local mode, {@code --ec2 auto}. */
    static final Install LOCAL = new Install(null, false, null, List.of(), List.of(), List.of());
  }

  /**
   * The remote-mode answer: the installation command and the profile's configuration with the
   * telemetry port of the installation (a local policy value the host renders with, never part of
   * the profile).
   */
  private HostAgentDtos.HostAgentConfigView remoteConfig(
      String target,
      @Nullable String caFile,
      @Nullable String serverName,
      boolean plaintext,
      @Nullable Boolean ec2,
      Install install,
      @Nullable String profileId,
      int telemetryPort) {
    Profile profile;
    if (profileId == null) {
      profile = settings.builtIn();
    } else {
      UUID id = ObjectAccessPolicy.requireUuidV4(profileId, "profile_id");
      profile =
          settings
              .find(id)
              .orElseThrow(
                  () ->
                      new ApiException(ErrorCode.INVALID_REQUEST, "The profile does not exist")
                          .detail("profile_id", "not_found"));
    }
    try {
      Options o =
          HostSettingsRendering.options(
                  HostSettingsOptions.parse(profile.options()).collection(),
                  target,
                  blank(caFile) ? null : caFile.strip(),
                  blank(serverName) ? null : serverName.strip(),
                  plaintext,
                  Boolean.TRUE.equals(ec2),
                  profile.version())
              .withTelemetryPort(telemetryPort);
      return new HostAgentDtos.HostAgentConfigView(
          renderer.render(o),
          "config.yaml",
          HostAgentConfigRenderer.COLLECTOR_VERSION,
          command(o, install),
          "remote");
    } catch (HostAgentConfigRenderer.InvalidOptionException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, e.getMessage())
          .detail(e.option(), "invalid");
    }
  }

  private static List<String> policyList(
      @Nullable List<String> values, Pattern pattern, String field) {
    if (values == null) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String v : values) {
      String t = v == null ? "" : v.strip();
      boolean ok = pattern.matcher(t).matches();
      if (ok && field.equals("allow_log_root")) {
        ok =
            !t.equals("/")
                && !t.contains("//")
                && !t.contains("/../")
                && !t.endsWith("/..")
                && !t.endsWith("/.")
                && !t.endsWith("/")
                && !t.equals("/root")
                && !HostLogPolicy.denied(t + "/x.log");
      }
      if (ok && field.equals("allow_log_pattern")) {
        ok = !t.replace("*", "").replace("?", "").replace("[", "").replace("]", "").isEmpty();
      }
      if (!ok) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "A local policy value is invalid")
            .detail(field, "invalid");
      }
      if (!out.contains(t)) {
        out.add(t);
      }
    }
    if (out.size() > 20) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "At most 20 values of a policy flag")
          .detail(field, "too_many");
    }
    return out;
  }

  private static List<String> denyList(@Nullable List<String> values) {
    if (values == null) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String v : values) {
      String t = v == null ? "" : v.strip();
      if (!DENY_FEATURES.contains(t)) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST,
                "deny_remote is logs, journald, process, http_check or custom_metrics")
            .detail("deny_remote", "invalid");
      }
      if (!out.contains(t)) {
        out.add(t);
      }
    }
    return out;
  }

  /** The install.sh command line of {@code o} in local mode with {@code --ec2 auto}. */
  static String command(Options o) {
    return command(o, Install.LOCAL);
  }

  /**
   * The install.sh command line of {@code o} (the token file path, never a token). In remote mode
   * only the installation options, {@code --api-url} and the policy flags: the collection options
   * come from the profile. {@code --ec2} follows the choice: on, off, or auto when none was made
   * (ADR-0011 C-345 (1)). Both modes end with {@code --telemetry-port} when the port is not the
   * default 8888, then {@code --package}.
   */
  static String command(Options o, Install install) {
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
    Boolean ec2 = install.ec2();
    if (!install.remote() && o.env() != null) {
      b.append(" --env ").append(o.env());
    }
    b.append(ec2 == null ? " --ec2 auto" : ec2 ? " --ec2 on" : " --ec2 off");
    if (install.apiUrl() != null) {
      b.append(" --api-url ").append(install.apiUrl());
      if (!install.remote()) {
        b.append(" --remote-settings off");
      }
    }
    for (String root : install.logRoots()) {
      b.append(" --allow-log-root ").append(root);
    }
    for (String pattern : install.logPatterns()) {
      b.append(" --allow-log-pattern '").append(pattern).append('\'');
    }
    for (String feature : install.denied()) {
      b.append(" --deny-remote ").append(feature);
    }
    if (install.remote()) {
      return end(b, o);
    }
    for (WatchedProcess p : o.processes()) {
      b.append(" --process '").append(p.name()).append('=').append(p.regex()).append('\'');
    }
    for (String url : o.nginxUrls()) {
      b.append(" --nginx-status-url ").append(url);
    }
    HostAgentConfigRenderer.Logs logs = o.logs();
    for (HostAgentConfigRenderer.LogFile f : logs.files()) {
      b.append(" --log '").append(f.glob());
      if (!"file".equals(f.source())) {
        b.append('=').append(f.source());
      }
      b.append('\'');
    }
    for (String p : logs.nginxAccess()) {
      b.append(" --nginx-access-log '").append(p).append('\'');
    }
    for (String p : logs.nginxError()) {
      b.append(" --nginx-error-log '").append(p).append('\'');
    }
    if (logs.journald()) {
      b.append(" --journald");
      if (!logs.journaldUnits().isEmpty()) {
        b.append('=').append(String.join(",", logs.journaldUnits()));
      }
    }
    HostAgentConfigRenderer.Extras extras = o.extras();
    if (extras.topProcesses() > 0) {
      b.append(" --top-processes ").append(extras.topProcesses());
    }
    for (HostAgentConfigRenderer.HttpCheck c : extras.httpChecks()) {
      b.append(" --http-check '").append(c.name()).append('=').append(c.url()).append('\'');
    }
    if (extras.customOtlp()) {
      b.append(" --custom-metrics-otlp");
    }
    if (extras.customStatsdPort() != null) {
      b.append(" --custom-metrics-statsd ").append(extras.customStatsdPort());
    }
    return end(b, o);
  }

  /** The end of an install command: the telemetry port when not 8888, then the package. */
  private static String end(StringBuilder b, Options o) {
    if (o.telemetryPort() != HostAgentConfigRenderer.DEFAULT_TELEMETRY_PORT) {
      b.append(" --telemetry-port ").append(o.telemetryPort());
    }
    return b.append(" --package <otelcol-contrib rpm>").toString();
  }

  private static List<String> stripped(List<String> values) {
    return values.stream().map(v -> v == null ? "" : v.strip()).toList();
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
