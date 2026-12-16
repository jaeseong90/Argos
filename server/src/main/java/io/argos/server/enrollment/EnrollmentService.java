/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.enrollment;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.admin.token.IssuedToken;
import io.argos.server.admin.token.TokenService;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.Sensitive;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.HostNames;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostTokenService;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.SecretField;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository.AppRow;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository.NewCode;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository.StoredCode;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository.Use;
import io.argos.server.web.AgentDownloads;
import io.argos.server.web.HostAgentDownloads;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Enrollment codes of the one-command installation (docs/27 section 3.3.14, ADR-0011 C-346,
 * SEC-147): an administrator creates a short-lived, use-limited code; {@code POST /api/v1/enroll}
 * exchanges it for the installation's long-lived credential, so that the credential never shows in
 * the command line, the shell history or the process list.
 *
 * <ul>
 *   <li><b>host</b> codes issue a new host token on every exchange, named {@code <code name>/<host
 *       name>}, with the code's teams and default profile and the default expiry (365 days). A host
 *       name already bound to another token gets its token all the same, flagged {@code
 *       bound_to_other_token} (no automatic rebinding, C-339 (2)).
 *   <li><b>java</b> codes issue one agent token at creation (it counts towards the application's
 *       {@value TokenService#MAX_ACTIVE_PER_APP} active tokens) and keep it as a master key
 *       envelope while the code is active; every exchange returns it. The envelope is cleared when
 *       the code expires, is used up or is revoked (a job every minute and a check on every read).
 * </ul>
 *
 * Refusals are counted per client address ({@link EnrollmentFailureLimiter}) and audited at most
 * once an hour per address and reason. Codes and tokens are never logged; logs and audit records
 * name the 12-character code prefix and the token prefixes only.
 */
public class EnrollmentService {

  private static final Logger LOG = LoggerFactory.getLogger(EnrollmentService.class);

  /** Active codes at most. */
  public static final int MAX_ACTIVE_CODES = 100;

  /** Default of {@code max_uses}. */
  public static final int DEFAULT_MAX_USES = 50;

  /** Upper bound of {@code max_uses}. */
  public static final int MAX_MAX_USES = 1000;

  /** Default of {@code expires_in_hours}. */
  public static final int DEFAULT_EXPIRES_IN_HOURS = 24;

  /** Upper bound of {@code expires_in_hours}. */
  public static final int MAX_EXPIRES_IN_HOURS = 168;

  /** Teams of a host code at most. */
  public static final int MAX_TEAMS = 20;

  /** Codes listed at most. */
  public static final int MAX_LISTED = 500;

  /** Uses listed at most. */
  public static final int MAX_USES_LISTED = 200;

  /** How long ended codes and their uses are kept. */
  public static final Duration KEEP_ENDED = Duration.ofDays(90);

  /** A machine's host name as the bootstrap reports it (normalised). */
  static final Pattern HOST_NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,252}");

  /** The {@code os} of the bootstrap ({@code ID} of {@code /etc/os-release} and its version). */
  static final Pattern OS = Pattern.compile("[a-z0-9][a-z0-9._-]{0,31}");

  /** An application name the Java installer accepts ({@code install.sh --app}). */
  static final Pattern APP_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

  /** An environment the Java installer accepts ({@code install.sh --env}). */
  static final Pattern ENV = Pattern.compile("[A-Za-z0-9._-]{1,32}");

  /** A collector address the bootstrap accepts. */
  static final Pattern COLLECTOR_ADDRESS =
      Pattern.compile("(\\[[0-9A-Fa-f:.]{2,45}\\]|[A-Za-z0-9.-]{1,253}):[0-9]{1,5}");

  /** The host agent kind. */
  public static final String HOST = "host";

  /** The Java agent kind. */
  public static final String JAVA = "java";

  private final EnrollmentRepository repository;
  private final HostTokenService hostTokens;
  private final HostSettingsService settings;
  private final HostAgentTracker tracker;
  private final EntityCatalog catalog;
  private final TokenService appTokens;
  private final EnvelopeCipher cipher;
  private final AuditService audit;
  private final AgentDownloads agentDownloads;
  private final HostAgentDownloads hostDownloads;
  private final ArgosProperties properties;
  private final EnrollmentFailureLimiter limiter;
  private final Clock clock;
  private final Cache<String, Boolean> refusalAudited =
      Caffeine.newBuilder().maximumSize(100_000).expireAfterWrite(Duration.ofHours(1)).build();

  /** The service and its collaborators. */
  public EnrollmentService(
      EnrollmentRepository repository,
      HostTokenService hostTokens,
      HostSettingsService settings,
      HostAgentTracker tracker,
      EntityCatalog catalog,
      TokenService appTokens,
      EnvelopeCipher cipher,
      AuditService audit,
      AgentDownloads agentDownloads,
      HostAgentDownloads hostDownloads,
      ArgosProperties properties,
      EnrollmentFailureLimiter limiter,
      Clock clock) {
    this.repository = repository;
    this.hostTokens = hostTokens;
    this.settings = settings;
    this.tracker = tracker;
    this.catalog = catalog;
    this.appTokens = appTokens;
    this.cipher = cipher;
    this.audit = audit;
    this.agentDownloads = agentDownloads;
    this.hostDownloads = hostDownloads;
    this.properties = properties;
    this.limiter = limiter;
    this.clock = clock;
  }

  // --- administration -------------------------------------------------------------------------

  /**
   * What an administrator asks for.
   *
   * @param kind {@code host} or {@code java}
   * @param name 1 to 64 characters
   * @param teams host codes: at most {@value #MAX_TEAMS} existing teams
   * @param profileId host codes: an existing collection profile, or null (Default)
   * @param appId java codes: the application
   * @param env java codes: the environment, null for the application's own
   * @param maxUses 1 to {@value #MAX_MAX_USES}, null for {@value #DEFAULT_MAX_USES}
   * @param expiresInHours 1 to {@value #MAX_EXPIRES_IN_HOURS}, null for {@value
   *     #DEFAULT_EXPIRES_IN_HOURS}
   */
  public record CreateCommand(
      @Nullable String kind,
      @Nullable String name,
      @Nullable List<UUID> teams,
      @Nullable UUID profileId,
      @Nullable Integer appId,
      @Nullable String env,
      @Nullable Integer maxUses,
      @Nullable Integer expiresInHours) {}

  /**
   * A created code: the stored row and the code, the only time it is available.
   *
   * @param stored the stored row
   * @param code the code
   */
  public record Created(StoredCode stored, @Sensitive String code) {
    @Override
    public String toString() {
      return "Created[" + stored + ", code=" + EnrollmentCodes.MASKED + "]";
    }
  }

  /**
   * Creates a code.
   *
   * @throws ApiException 400 {@code invalid_request} for a bad field, 409 {@code invalid_state} at
   *     {@value #MAX_ACTIVE_CODES} active codes, 409 {@code secret_unavailable} for a java code
   *     without a master key, 409 {@code token_limit} when the application has its maximum of
   *     active agent tokens
   */
  public Created create(Actor actor, CreateCommand c) {
    String kind = kind(c.kind());
    String name = c.name() == null ? "" : c.name().strip();
    if (name.isEmpty() || name.length() > 64 || hasControl(name)) {
      throw invalid("name must be 1 to 64 characters", "name", "invalid");
    }
    int maxUses = c.maxUses() == null ? DEFAULT_MAX_USES : c.maxUses();
    if (maxUses < 1 || maxUses > MAX_MAX_USES) {
      throw invalid("max_uses must be from 1 to 1000", "max_uses", "out_of_range");
    }
    int hours = c.expiresInHours() == null ? DEFAULT_EXPIRES_IN_HOURS : c.expiresInHours();
    if (hours < 1 || hours > MAX_EXPIRES_IN_HOURS) {
      throw invalid("expires_in_hours must be from 1 to 168", "expires_in_hours", "out_of_range");
    }
    List<UUID> teams = List.of();
    UUID profileId = null;
    AppRow app = null;
    String env = null;
    if (HOST.equals(kind)) {
      if (c.appId() != null || c.env() != null) {
        throw invalid("app_id and env belong to java codes", "app_id", "not_allowed");
      }
      List<UUID> given = c.teams() == null ? List.of() : c.teams();
      // Not contains(null): immutable lists throw on a null argument (List.of() included).
      if (given.stream().anyMatch(Objects::isNull)) {
        throw invalid("A team id is missing", "teams", "invalid");
      }
      Set<UUID> ids = new LinkedHashSet<>(given);
      if (ids.size() > MAX_TEAMS) {
        throw invalid("At most 20 teams", "teams", "too_many");
      }
      if (repository.existingTeams(ids).size() != ids.size()) {
        throw invalid("A team does not exist", "teams", "not_found");
      }
      teams = List.copyOf(ids);
      profileId = c.profileId();
      if (profileId != null && settings.find(profileId).isEmpty()) {
        throw invalid("The profile does not exist", "profile_id", "not_found");
      }
    } else {
      if ((c.teams() != null && !c.teams().isEmpty()) || c.profileId() != null) {
        throw invalid("teams and profile_id belong to host codes", "teams", "not_allowed");
      }
      if (c.appId() == null) {
        throw invalid("app_id is required for a java code", "app_id", "required");
      }
      app =
          repository
              .app(c.appId())
              .orElseThrow(() -> invalid("The application does not exist", "app_id", "not_found"));
      if (!APP_NAME.matcher(app.name()).matches()) {
        throw invalid(
            "The application name is not one install.sh accepts (A-Z a-z 0-9 . _ -, 1 to 64)",
            "app_id",
            "name_not_installable");
      }
      env = c.env() == null || c.env().isBlank() ? app.env() : c.env().strip();
      if (!ENV.matcher(env).matches()) {
        throw invalid("env is 1 to 32 characters A-Z a-z 0-9 . _ -", "env", "invalid");
      }
    }
    Instant now = clock.instant();
    if (repository.activeCount(now) >= MAX_ACTIVE_CODES) {
      throw new ApiException(
              ErrorCode.INVALID_STATE, "At most 100 enrollment codes can be active; revoke one")
          .detail("enrollment_codes", "active_limit");
    }
    UUID id = UUID.randomUUID();
    String code = EnrollmentCodes.generate();
    String prefix = EnrollmentCodes.displayPrefix(code);
    IssuedToken token = null;
    String envelope = null;
    if (app != null) {
      if (!cipher.available()) {
        throw new SecretUnavailableException("no_master_key");
      }
      token = issueAppToken(actor, app.id());
      envelope = seal(id, token);
    }
    try {
      repository.insert(
          new NewCode(
              id,
              kind,
              name,
              EnrollmentCodes.hash(code),
              prefix,
              teams,
              profileId,
              app == null ? null : app.id(),
              env,
              token == null ? null : token.tokenId(),
              envelope,
              maxUses,
              userId(actor),
              now,
              now.plus(Duration.ofHours(hours))));
    } catch (RuntimeException e) {
      if (token != null) {
        appTokens.revoke(actor, token.tokenId(), "enrollment_code_not_created");
      }
      throw e;
    }
    StoredCode stored = repository.find(id).orElseThrow();
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("kind", kind);
    after.put("name", name);
    after.put("code_prefix", prefix);
    after.put("max_uses", maxUses);
    after.put("expires_at", stored.expiresAt().toString());
    if (token != null) {
      after.put("app_id", app.id());
      after.put("env", env);
      after.put("app_token_prefix", token.prefix());
    } else {
      List<String> teamTexts = new ArrayList<>();
      teams.forEach(t -> teamTexts.add(t.toString()));
      after.put("teams", teamTexts);
      after.put("profile_id", profileId == null ? "default" : profileId.toString());
    }
    audit.record(
        AuditEvent.ENROLLMENT_CODE_CREATED,
        actor,
        target(stored),
        AuditResult.success(),
        null,
        after);
    LOG.info("Enrollment code {} ({}) created", prefix, kind);
    return new Created(stored, code);
  }

  private IssuedToken issueAppToken(Actor actor, int appId) {
    try {
      return appTokens.issue(actor, appId, null);
    } catch (ApiException e) {
      boolean limit =
          e.errorCode() == ErrorCode.INVALID_STATE
              && e.details().stream().anyMatch(d -> "token_limit".equals(d.reason()));
      if (limit) {
        throw new ApiException(
                ErrorCode.TOKEN_LIMIT,
                "The application has 5 active agent tokens; revoke one to create a java code")
            .detail("app_id", "token_limit");
      }
      throw e;
    }
  }

  /** The codes of {@code kind} (null: both), newest first; ended envelopes are cleared first. */
  public List<StoredCode> list(@Nullable String kind) {
    String k = kind == null || kind.isBlank() ? null : kind(kind);
    repository.clearEnded(clock.instant());
    return repository.list(k, MAX_LISTED);
  }

  /** The stored code of {@code id}. */
  public Optional<StoredCode> find(UUID id) {
    return repository.find(id);
  }

  /**
   * The master key envelope of a java code's agent token (row id the code id). Kept apart from
   * {@link #create}, which logs: no method that logs reads a token (16 §7.9).
   */
  private String seal(UUID id, IssuedToken token) {
    return SecretField.ENROLLMENT_APP_TOKEN.encryptString(cipher, token.token(), id.toString());
  }

  /**
   * The latest uses of code {@code id}, newest first.
   *
   * @throws ApiException 404 for an unknown code
   */
  public List<Use> uses(UUID id) {
    if (repository.find(id).isEmpty()) {
      throw notFound();
    }
    return repository.uses(id, MAX_USES_LISTED);
  }

  /**
   * Revokes code {@code id}; the tokens it issued stay valid.
   *
   * @throws ApiException 404 for an unknown code
   */
  public StoredCode revoke(Actor actor, UUID id) {
    StoredCode before = repository.find(id).orElseThrow(EnrollmentService::notFound);
    Instant now = clock.instant();
    if (repository.revoke(id, userId(actor), now)) {
      Map<String, Object> was = new LinkedHashMap<>();
      was.put("state", before.state(now));
      was.put("uses", before.uses());
      audit.record(
          AuditEvent.ENROLLMENT_CODE_REVOKED,
          actor,
          target(before),
          AuditResult.success(),
          was,
          Map.of("state", "revoked"));
      LOG.info("Enrollment code {} revoked", before.prefix());
    }
    return repository.find(id).orElseThrow(EnrollmentService::notFound);
  }

  /** Clears the envelopes of codes that are no longer active (the job every minute). */
  public int clearEnded() {
    return repository.clearEnded(clock.instant());
  }

  /** Deletes codes (and uses) that ended more than {@link #KEEP_ENDED} ago. */
  public int deleteEnded() {
    int n = repository.deleteEnded(clock.instant().minus(KEEP_ENDED));
    if (n > 0) {
      LOG.info("{} enrollment codes that ended more than 90 days ago deleted", n);
    }
    return n;
  }

  // --- exchange ---------------------------------------------------------------------------------

  /**
   * An exchange request ({@code POST /api/v1/enroll}).
   *
   * @param code the enrollment code
   * @param kind {@code host} or {@code java}
   * @param hostName the machine's host name (required for host codes)
   * @param os the distribution the bootstrap reports, or null
   * @param arch {@code amd64} or {@code arm64} (required for host codes)
   * @param packageFormat host codes: {@code rpm} or {@code tar.gz}
   */
  public record EnrollCommand(
      @Sensitive @Nullable String code,
      @Nullable String kind,
      @Nullable String hostName,
      @Nullable String os,
      @Nullable String arch,
      @Nullable String packageFormat) {
    @Override
    public String toString() {
      return "EnrollCommand[code=" + EnrollmentCodes.MASKED + ", kind=" + kind + "]";
    }
  }

  /**
   * The answer of an exchange: flat values without quotes, backslashes or white space (the
   * bootstrap checks each with a pattern before it uses it). Host fields are null for java and the
   * other way round.
   *
   * @param kind {@code host} or {@code java}
   * @param token the host token (new) or the agent token of the code
   * @param collectorAddress {@code host:port} of the collector
   * @param collectorTls whether the collector port speaks TLS
   * @param collectorServerName the TLS server name to check when it differs from the host ("")
   * @param boundToOtherToken host: whether the host name is bound to another host token already
   * @param hostAgentTarballSha256 host: SHA-256 of {@code /downloads/argos-host-agent.tar.gz}
   * @param otelcolVersion host: the pinned collector version
   * @param packageFile host: the collector package of the host's architecture and format
   * @param packageSha256 host: its pinned SHA-256
   * @param packageOnServer host: whether {@code /downloads/host-agent/<file>} serves it
   * @param app java: the application name
   * @param env java: the environment
   * @param agentTarballSha256 java: SHA-256 of {@code /downloads/argos-agent.tar.gz}
   * @param agentJarSha256 java: SHA-256 of the agent jar
   * @param agentVersion java: the agent version
   */
  public record Exchange(
      String kind,
      @Sensitive String token,
      String collectorAddress,
      boolean collectorTls,
      String collectorServerName,
      @Nullable Boolean boundToOtherToken,
      @Nullable String hostAgentTarballSha256,
      @Nullable String otelcolVersion,
      @Nullable String packageFile,
      @Nullable String packageSha256,
      @Nullable Boolean packageOnServer,
      @Nullable String app,
      @Nullable String env,
      @Nullable String agentTarballSha256,
      @Nullable String agentJarSha256,
      @Nullable String agentVersion) {
    @Override
    public String toString() {
      return "Exchange[kind=" + kind + ", token=****]";
    }
  }

  /**
   * Where an exchange comes from.
   *
   * @param address the client address
   * @param userAgent its {@code User-Agent}, or null
   * @param serverName the host name the client used for this server, or null
   */
  public record Client(String address, @Nullable String userAgent, @Nullable String serverName) {}

  /**
   * Exchanges a code.
   *
   * @throws ApiException 400 {@code invalid_request} for a malformed request (not counted), 401
   *     {@code enroll_code_invalid} (detail {@code code}: {@code unknown}, {@code expired}, {@code
   *     exhausted}, {@code revoked}), 400 {@code enroll_kind_mismatch}, 429 {@code rate_limited}
   *     for a blocked address, 409 {@code secret_unavailable} for a java code without its key, 404
   *     when this server build has no download for the installation
   */
  public Exchange enroll(EnrollCommand r, Client client) {
    long blocked = limiter.blockedForMs(client.address());
    if (blocked > 0) {
      refusedAudit(client, null, "blocked");
      throw new ApiException(
              ErrorCode.RATE_LIMITED, "Too many refused enrollments from this address")
          .header("Retry-After", Long.toString((blocked + 999) / 1000));
    }
    String kind = r.kind() == null ? "" : r.kind().strip();
    if (!HOST.equals(kind) && !JAVA.equals(kind)) {
      throw invalid("kind is host or java", "kind", "invalid");
    }
    String host = optionalHost(r.hostName());
    String os = r.os() == null || r.os().isBlank() ? null : r.os().strip().toLowerCase(Locale.ROOT);
    if (os != null && !OS.matcher(os).matches()) {
      throw invalid("os is 1 to 32 characters a-z 0-9 . _ -", "os", "invalid");
    }
    String arch = r.arch() == null || r.arch().isBlank() ? null : r.arch().strip();
    if (arch != null && !arch.equals("amd64") && !arch.equals("arm64")) {
      throw invalid("arch is amd64 or arm64", "arch", "invalid");
    }
    String format = null;
    if (HOST.equals(kind)) {
      if (host == null) {
        throw invalid("host_name is required", "host_name", "required");
      }
      if (arch == null) {
        throw invalid("arch is required (amd64 or arm64)", "arch", "required");
      }
      format = r.packageFormat() == null ? "" : r.packageFormat().strip();
      if (!format.equals("rpm") && !format.equals("tar.gz")) {
        throw invalid("package is rpm or tar.gz", "package", "invalid");
      }
    }
    if (!EnrollmentCodes.isWellFormed(r.code())) {
      throw refuse(client, null, "unknown");
    }
    StoredCode code =
        repository
            .findByHash(EnrollmentCodes.hash(r.code()))
            .orElseThrow(() -> refuse(client, null, "unknown"));
    Instant now = clock.instant();
    if (!code.kind().equals(kind)) {
      throw refuse(client, code, "kind_mismatch");
    }
    String state = code.state(now);
    if (!"active".equals(state)) {
      repository.clearIfEnded(code.id(), now);
      throw refuse(client, code, state);
    }
    return HOST.equals(kind)
        ? enrollHost(code, client, host, os, arch, format, now)
        : enrollJava(code, client, host, os, arch, now);
  }

  private Exchange enrollHost(
      StoredCode code,
      Client client,
      String host,
      @Nullable String os,
      String arch,
      String format,
      Instant now) {
    HostAgentDownloads.Blob bundle =
        hostDownloads.bundle().orElseThrow(EnrollmentService::noHostDownload);
    HostAgentDownloads.Packages packages =
        hostDownloads.packages().orElseThrow(EnrollmentService::noHostDownload);
    HostAgentDownloads.Pinned pinned =
        packages.of(arch, format).orElseThrow(EnrollmentService::noHostDownload);
    String collector = collectorAddress(client);
    if (!repository.consume(code.id(), now)) {
      throw refuse(client, code, stateNow(code, now));
    }
    Actor actor = enrollActor(code, client);
    HostTokenService.Issued issued;
    boolean bound;
    long entityId;
    try {
      List<UUID> teams = new ArrayList<>(code.teams());
      teams.retainAll(repository.existingTeams(code.teams()));
      String name = code.name() + "/" + host;
      if (name.length() > 64) {
        name = name.substring(0, 64);
      }
      issued = hostTokens.issue(actor, name, null, false, teams);
      if (code.profileId() != null && settings.find(code.profileId()).isPresent()) {
        settings.setTokenDefault(actor, issued.stored().id(), code.profileId());
      }
      bound = tracker.boundToken(host).isPresent();
      entityId = catalog.resolveId(EntityKind.HOST, host);
    } catch (RuntimeException e) {
      repository.release(code.id());
      throw e;
    }
    String result = bound ? "bound_to_other_token" : "issued";
    repository.insertUse(
        new Use(
            UUID.randomUUID(),
            code.id(),
            now,
            host,
            client.address(),
            os,
            arch,
            result,
            issued.stored().id(),
            entityId));
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("kind", HOST);
    after.put("host_name", host);
    after.put("os", os == null ? "" : os);
    after.put("arch", arch);
    after.put("host_token_prefix", issued.stored().prefix());
    after.put("uses", code.uses() + 1);
    after.put("max_uses", code.maxUses());
    audit.record(
        AuditEvent.ENROLLMENT_USED,
        actor,
        target(code),
        bound ? AuditResult.success("bound_to_other_token") : AuditResult.success(),
        null,
        after);
    LOG.info(
        "Enrollment code {} used for host {} from {}: host token {}{}",
        code.prefix(),
        host,
        client.address(),
        issued.stored().prefix(),
        bound ? " (the host is bound to another token; an administrator must rebind it)" : "");
    boolean onServer = hostDownloads.packageFile(pinned.file()).isPresent();
    return new Exchange(
        HOST,
        issued.token(),
        collector,
        properties.collector().tls().enabled(),
        "",
        bound,
        bundle.sha256(),
        packages.version(),
        pinned.file(),
        pinned.sha256(),
        onServer,
        null,
        null,
        null,
        null,
        null);
  }

  private Exchange enrollJava(
      StoredCode code,
      Client client,
      @Nullable String host,
      @Nullable String os,
      @Nullable String arch,
      Instant now) {
    AgentDownloads.Published agent =
        agentDownloads
            .published()
            .orElseThrow(
                () ->
                    new ApiException(
                        ErrorCode.NOT_FOUND, "This server build has no agent download"));
    if (!cipher.available()) {
      throw new SecretUnavailableException("no_master_key");
    }
    String envelope = code.appTokenEnvelope();
    if (envelope == null || code.appName() == null || code.env() == null) {
      throw new SecretUnavailableException("malformed");
    }
    String token =
        SecretField.ENROLLMENT_APP_TOKEN.decryptString(cipher, envelope, code.id().toString());
    String collector = collectorAddress(client);
    if (!repository.consume(code.id(), now)) {
      throw refuse(client, code, stateNow(code, now));
    }
    repository.clearIfEnded(code.id(), now);
    Actor actor = enrollActor(code, client);
    repository.insertUse(
        new Use(
            UUID.randomUUID(),
            code.id(),
            now,
            host,
            client.address(),
            os,
            arch,
            "issued",
            null,
            null));
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("kind", JAVA);
    after.put("host_name", host == null ? "" : host);
    after.put("app_id", code.appId());
    after.put("env", code.env());
    after.put("uses", code.uses() + 1);
    after.put("max_uses", code.maxUses());
    audit.record(
        AuditEvent.ENROLLMENT_USED, actor, target(code), AuditResult.success(), null, after);
    LOG.info(
        "Enrollment code {} used for application {} from {}",
        code.prefix(),
        code.appName(),
        client.address());
    return new Exchange(
        JAVA,
        token,
        collector,
        properties.collector().tls().enabled(),
        "",
        null,
        null,
        null,
        null,
        null,
        null,
        code.appName(),
        code.env(),
        agent.tarballSha256(),
        agent.jarSha256(),
        agent.version());
  }

  /** The collector address of the answer: the public address, else the request's host and port. */
  String collectorAddress(Client client) {
    String configured = properties.collector().publicAddress();
    String address;
    if (configured != null) {
      boolean hasPort =
          configured.startsWith("[") ? configured.contains("]:") : configured.contains(":");
      address = hasPort ? configured : configured + ":" + properties.collector().port();
    } else {
      String host = client.serverName() == null ? "" : client.serverName().strip();
      if (host.contains(":") && !host.startsWith("[")) {
        host = "[" + host + "]";
      }
      address = host + ":" + properties.collector().port();
    }
    if (!COLLECTOR_ADDRESS.matcher(address).matches()) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST,
              "The collector address cannot be derived from this request; set"
                  + " argos.collector.public-address")
          .detail("collector_address", "invalid");
    }
    return address;
  }

  private String stateNow(StoredCode code, Instant now) {
    String state = repository.find(code.id()).map(c -> c.state(now)).orElse("unknown");
    return "active".equals(state) ? "exhausted" : state;
  }

  private static @Nullable String optionalHost(@Nullable String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String h = HostNames.normalize(raw);
    if (h == null || !HOST_NAME.matcher(h).matches()) {
      throw invalid("host_name is a host name (a-z 0-9 . _ -)", "host_name", "invalid");
    }
    return h;
  }

  /** Counts a refusal, audits it (once an hour per address and reason) and builds its error. */
  private ApiException refuse(Client client, @Nullable StoredCode code, String reason) {
    limiter.recordFailure(client.address());
    refusedAudit(client, code, reason);
    if ("kind_mismatch".equals(reason)) {
      return new ApiException(ErrorCode.ENROLL_KIND_MISMATCH).detail("kind", "mismatch");
    }
    return new ApiException(ErrorCode.ENROLL_CODE_INVALID).detail("code", reason);
  }

  private void refusedAudit(Client client, @Nullable StoredCode code, String reason) {
    String key = client.address() + "\u0000" + reason;
    if (refusalAudited.asMap().putIfAbsent(key, Boolean.TRUE) != null) {
      return;
    }
    Actor actor =
        new Actor(
            Actor.Type.AGENT,
            code == null ? EnrollmentCodes.MASKED : code.prefix(),
            "enrollment",
            client.address(),
            client.userAgent());
    Target target =
        code == null ? new Target("enrollment_code", EnrollmentCodes.MASKED, null) : target(code);
    audit.record(
        AuditEvent.ENROLLMENT_REFUSED,
        actor,
        target,
        AuditResult.rejected(reason),
        null,
        Map.of("reason", reason));
  }

  private static Actor enrollActor(StoredCode code, Client client) {
    return new Actor(
        Actor.Type.AGENT, code.prefix(), code.name(), client.address(), client.userAgent());
  }

  private static Target target(StoredCode code) {
    return new Target("enrollment_code", code.id().toString(), code.prefix());
  }

  private static String kind(@Nullable String kind) {
    String k = kind == null ? "" : kind.strip();
    if (!HOST.equals(k) && !JAVA.equals(k)) {
      throw invalid("kind is host or java", "kind", "invalid");
    }
    return k;
  }

  private static ApiException invalid(String message, String field, String reason) {
    return new ApiException(ErrorCode.INVALID_REQUEST, message).detail(field, reason);
  }

  private static ApiException notFound() {
    return new ApiException(ErrorCode.NOT_FOUND, "The enrollment code does not exist");
  }

  private static ApiException noHostDownload() {
    return new ApiException(ErrorCode.NOT_FOUND, "This server build has no host agent download");
  }

  private static boolean hasControl(String s) {
    return s.chars().anyMatch(Character::isISOControl);
  }

  private static @Nullable UUID userId(Actor actor) {
    if (actor.type() != Actor.Type.USER || actor.id() == null) {
      return null;
    }
    try {
      return UUID.fromString(actor.id());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
