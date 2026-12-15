/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.settings;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.collector.api.TokenStoreUnavailableException;
import io.argos.server.collector.limits.SlidingWindowCounter;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.HostNames;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.hostagent.HostAgentAudit;
import io.argos.server.hostagent.HostAgentConfigRenderer;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostAgentTracker.Admission;
import io.argos.server.hostagent.HostAgentTracker.HostAgentView;
import io.argos.server.hostagent.HostTokenService;
import io.argos.server.hostagent.HostTokens;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository.Profile;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository.SyncRow;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.StoredHostToken;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

/**
 * The remote collection settings of the host agent on the server (docs/27 section 3.3.11, ADR-0011
 * C-342, C-343 (5), C-344 (2)): collection profiles and their versions, the profile of a host
 * (assigned to the host, else the default profile of its host token, else the built-in "Default"),
 * the two endpoints the host's sync script calls with its host token, the sync state of every host
 * and the settings markers its exports carry.
 *
 * <p>Endpoints of the host (no session, no cookie, {@code Cache-Control: no-store}):
 *
 * <ul>
 *   <li>{@code GET /api/v1/host-agent/settings?host=<host name>[&instance_id=<ec2 id>]}: 200 with
 *       the option lines and {@code ETag: "<profile id>-<version>"}, 304 when {@code If-None-Match}
 *       matches, 401 for a bad, unknown, revoked or expired token, 403 for a host bound to another
 *       token, 429 with {@code Retry-After} beyond one request per host and 10 s, 100 requests per
 *       token and second, or the token's host limits;
 *   <li>{@code POST /api/v1/host-agent/settings/status}: the outcome of the last sync ({@code
 *       applied}, {@code rejected} with a reason, {@code unchanged}), the collector and the sync
 *       script versions, the local policy summary; 204.
 * </ul>
 *
 * The host name is resolved like the OTLP intake does (normalised, aliases followed); an EC2
 * instance id is checked for its form only and never moves the request onto another entity
 * (ADR-0011 C-339 (2)).
 */
public class HostSettingsService {

  private static final Logger LOG = LoggerFactory.getLogger(HostSettingsService.class);

  /** The built-in profile "Default" (PostgreSQL V052). */
  public static final UUID DEFAULT_PROFILE_ID =
      UUID.fromString("686f7374-7072-4f66-8000-000000000001");

  /** The first header line of a settings body (format version 1). */
  public static final String BODY_HEADER = "# argos-host-settings 1";

  /** One request per host, token and endpoint within this time. */
  public static final Duration HOST_INTERVAL = Duration.ofSeconds(10);

  /** Requests one host token may make per second (both endpoints together). */
  public static final int TOKEN_REQUESTS_PER_SECOND = 100;

  /** Hosts without a sync row one token may add per minute. */
  public static final int NEW_HOSTS_PER_MINUTE = 60;

  /** Failed authentications of one address within a minute before it gets 429. */
  public static final int AUTH_FAILURES_PER_MINUTE = 20;

  /** Sync rows of hosts that never reported are forgotten after this long without a request. */
  public static final Duration STALE_SYNC = Duration.ofDays(30);

  /** Longest status report in bytes. */
  public static final int MAX_STATUS_BYTES = 8192;

  /** Most lines of a status report. */
  public static final int MAX_STATUS_LINES = 50;

  /** Longest rejection reason. */
  public static final int MAX_REASON_CHARS = 500;

  /** Longest policy summary. */
  public static final int MAX_POLICY_CHARS = 500;

  /** Longest os text. */
  public static final int MAX_OS_CHARS = 128;

  /** Longest profile name. */
  public static final int MAX_NAME_CHARS = 64;

  /** Longest profile description. */
  public static final int MAX_DESCRIPTION_CHARS = 512;

  /** Most hosts of one assignment request. */
  public static final int MAX_ASSIGN_HOSTS = 1000;

  /** A rejected version is recorded in the audit log at most once within this time. */
  public static final Duration REJECTION_AUDIT_PERIOD = Duration.ofHours(1);

  /** The longest options text kept in one audit record. */
  static final int MAX_AUDIT_OPTIONS_CHARS = 4096;

  private static final Pattern EC2_ID = Pattern.compile("i-[0-9a-f]{8,32}");
  private static final Pattern VERSION_TEXT = Pattern.compile("[0-9A-Za-z._+~-]{1,64}");
  private static final Pattern POLICY_KEY = Pattern.compile("[a-z][a-z0-9_]{0,31}");
  private static final Pattern NUMBER = Pattern.compile("0|[1-9][0-9]{0,8}");
  private static final Pattern ETAG = Pattern.compile("\"[0-9a-f-]{36}-[0-9]{1,10}\"");

  private final HostAgentSettingsRepository repository;
  private final HostTokenService tokens;
  private final HostAgentTracker tracker;
  private final EntityCatalog catalog;
  private final AuditService audit;
  private final HostAgentAudit agentAudit;
  private final Clock clock;
  private final int maxSyncRowsPerToken;

  private final SlidingWindowCounter<String> hostRate =
      new SlidingWindowCounter<>(1, HOST_INTERVAL, 200_000, Duration.ofMinutes(1));
  private final SlidingWindowCounter<UUID> tokenRate =
      new SlidingWindowCounter<>(
          TOKEN_REQUESTS_PER_SECOND, Duration.ofSeconds(1), 20_000, Duration.ofMinutes(1));
  private final SlidingWindowCounter<UUID> newHosts =
      new SlidingWindowCounter<>(
          NEW_HOSTS_PER_MINUTE, Duration.ofMinutes(1), 20_000, Duration.ofMinutes(10));
  private final SlidingWindowCounter<String> authFailures =
      new SlidingWindowCounter<>(
          AUTH_FAILURES_PER_MINUTE, Duration.ofMinutes(1), 100_000, Duration.ofMinutes(10));
  private final Cache<String, Long> rejectionAudits =
      Caffeine.newBuilder()
          .maximumSize(100_000)
          .expireAfterWrite(REJECTION_AUDIT_PERIOD.multipliedBy(2))
          .build();

  /** The settings markers of exports, by host entity: the last value seen. */
  private final Map<Long, HostAgentSettingsRepository.Reported> reported =
      new ConcurrentHashMap<>();

  /** The markers stored, by host entity: written again only when they change. */
  private final Map<Long, String> reportedStored = new ConcurrentHashMap<>();

  public HostSettingsService(
      HostAgentSettingsRepository repository,
      HostTokenService tokens,
      HostAgentTracker tracker,
      EntityCatalog catalog,
      AuditService audit,
      HostAgentAudit agentAudit,
      int maxHostsPerToken,
      Clock clock) {
    this.repository = repository;
    this.tokens = tokens;
    this.tracker = tracker;
    this.catalog = catalog;
    this.audit = audit;
    this.agentAudit = agentAudit;
    this.maxSyncRowsPerToken = Math.max(1, maxHostsPerToken) * 2;
    this.clock = clock;
  }

  // --- profiles
  // -----------------------------------------------------------------------------------

  /**
   * A profile with its use.
   *
   * @param profile the stored profile
   * @param lines its normalised option lines
   * @param hosts hosts it is assigned to
   * @param tokens host tokens whose default it is
   */
  public record ProfileView(Profile profile, List<String> lines, int hosts, int tokens) {}

  /** The profiles, the built-in one first. */
  public List<ProfileView> profiles() {
    Map<UUID, HostAgentSettingsRepository.Usage> usages = repository.usages();
    List<ProfileView> out = new ArrayList<>();
    for (Profile p : repository.profiles()) {
      HostAgentSettingsRepository.Usage u =
          usages.getOrDefault(p.id(), new HostAgentSettingsRepository.Usage(0, 0));
      out.add(new ProfileView(p, lines(p.options()), u.hosts(), u.tokens()));
    }
    return out;
  }

  /** One profile, 404 when unknown. */
  public ProfileView profile(UUID id) {
    Profile p = repository.profile(id).orElseThrow(() -> notFound());
    HostAgentSettingsRepository.Usage u = repository.usage(id);
    return new ProfileView(p, lines(p.options()), u.hosts(), u.tokens());
  }

  /** The profile {@code id}, or empty. */
  public Optional<Profile> find(UUID id) {
    return repository.profile(id);
  }

  /**
   * Creates a profile at version 1.
   *
   * @throws ApiException 400 for a bad name, description or option, 409 {@code already_exists} for
   *     a name in use, 400 {@code limit_exceeded} beyond the most profiles
   */
  public ProfileView create(
      Actor actor, @Nullable String name, @Nullable String description, @Nullable String options) {
    String n = name(name);
    String d = description(description);
    String o = options(options);
    if (repository.profileCount() >= HostAgentSettingsRepository.MAX_PROFILES) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 500 collection profiles")
          .detail("profiles", "too_many");
    }
    Profile p;
    try {
      p = repository.insert(UUID.randomUUID(), n, d, o, userId(actor), clock.instant());
    } catch (DuplicateKeyException e) {
      throw nameTaken();
    }
    Map<String, Object> after = profileFields(p);
    audit.record(
        AuditEvent.HOST_AGENT_PROFILE_CHANGED,
        actor,
        target(p),
        AuditResult.success("created"),
        null,
        after);
    LOG.info("Host agent collection profile {} created", p.id());
    return new ProfileView(p, lines(p.options()), 0, 0);
  }

  /**
   * Changes a profile: name, description and options. A change of the options raises the version
   * (the hosts apply it at their next sync); name and description alone keep it.
   *
   * @param expectedVersion the version the change was made on, or null for the current one
   * @throws ApiException 404, 400 as in {@link #create}, 409 {@code version_conflict} when the
   *     profile changed meanwhile, 409 {@code already_exists} for a name in use
   */
  public ProfileView update(
      Actor actor,
      UUID id,
      @Nullable Integer expectedVersion,
      @Nullable String name,
      @Nullable String description,
      @Nullable String options) {
    Profile before = repository.profile(id).orElseThrow(() -> notFound());
    if (expectedVersion != null && expectedVersion != before.version()) {
      throw new ApiException(ErrorCode.VERSION_CONFLICT).detail("version", "stale");
    }
    String n = name == null ? before.name() : name(name);
    String d = description == null ? before.description() : description(description);
    String o = options == null ? before.options() : options(options);
    boolean optionsChanged = !o.equals(before.options());
    if (n.equals(before.name()) && d.equals(before.description()) && !optionsChanged) {
      return profile(id);
    }
    Profile after;
    try {
      after =
          repository
              .update(id, before.version(), n, d, o, optionsChanged, userId(actor), clock.instant())
              .orElseThrow(
                  () -> new ApiException(ErrorCode.VERSION_CONFLICT).detail("version", "stale"));
    } catch (DuplicateKeyException e) {
      throw nameTaken();
    }
    audit.record(
        AuditEvent.HOST_AGENT_PROFILE_CHANGED,
        actor,
        target(after),
        AuditResult.success("updated"),
        profileFields(before),
        profileFields(after));
    LOG.info("Host agent collection profile {} changed to version {}", id, after.version());
    return profile(id);
  }

  /**
   * Deletes a profile.
   *
   * @throws ApiException 404; 409 {@code invalid_state} for the built-in profile ({@code built_in})
   *     or a profile in use ({@code in_use}: assigned to hosts or a token default)
   */
  public void delete(Actor actor, UUID id) {
    Profile before = repository.profile(id).orElseThrow(() -> notFound());
    if (before.builtIn()) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The built-in profile is never deleted")
          .detail("profile", "built_in");
    }
    HostAgentSettingsRepository.Usage usage = repository.usage(id);
    if (usage.inUse() || !repository.delete(id)) {
      HostAgentSettingsRepository.Usage now = repository.usage(id);
      throw new ApiException(
              ErrorCode.INVALID_STATE,
              "The profile is in use by "
                  + now.hosts()
                  + " hosts and "
                  + now.tokens()
                  + " host tokens; assign them another profile first")
          .detail("profile", "in_use");
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("deleted", true);
    audit.record(
        AuditEvent.HOST_AGENT_PROFILE_CHANGED,
        actor,
        target(before),
        AuditResult.success("deleted"),
        profileFields(before),
        after);
    LOG.info("Host agent collection profile {} deleted", id);
  }

  /**
   * The outcome of checking an option text.
   *
   * @param parsed the parse
   * @param text the normalised text (empty when invalid)
   */
  public record Checked(HostSettingsOptions.Parsed parsed, String text) {}

  /** Checks an option text without storing it (the preview). */
  public Checked check(@Nullable String options) {
    HostSettingsOptions.Parsed parsed = HostSettingsOptions.parse(options);
    return new Checked(parsed, parsed.valid() ? parsed.normalized() : "");
  }

  // --- assignments
  // --------------------------------------------------------------------------------

  /**
   * Assigns a profile to hosts, or removes their assignment ({@code profileId} null: they use their
   * token's default profile).
   *
   * @return the hosts changed
   * @throws ApiException 400 for no or too many hosts, an id that is not a host, an unknown profile
   */
  public int assign(Actor actor, List<Long> entityIds, @Nullable UUID profileId) {
    if (entityIds.isEmpty() || entityIds.size() > MAX_ASSIGN_HOSTS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "entity_ids holds 1 to 1000 hosts")
          .detail("entity_ids", entityIds.isEmpty() ? "required" : "too_many");
    }
    List<Long> ids = new ArrayList<>(new LinkedHashSet<>(entityIds));
    for (Long id : ids) {
      if (catalog.kindOf(id).filter(k -> k == EntityKind.HOST).isEmpty()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "Every entity id is a host")
            .detail("entity_ids", "not_a_host");
      }
    }
    Profile profile = null;
    if (profileId != null) {
      profile =
          repository
              .profile(profileId)
              .orElseThrow(
                  () ->
                      new ApiException(ErrorCode.INVALID_REQUEST, "The profile does not exist")
                          .detail("profile_id", "not_found"));
    }
    Map<Long, @Nullable UUID> before =
        repository.assign(ids, profileId, userId(actor), clock.instant());
    int changed = 0;
    for (Map.Entry<Long, @Nullable UUID> e : before.entrySet()) {
      if (!Objects.equals(e.getValue(), profileId)) {
        changed++;
      }
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("profile_id", profileId == null ? "token_default" : profileId.toString());
    after.put("profile_name", profile == null ? "" : profile.name());
    after.put("hosts", ids.size());
    after.put("changed", changed);
    List<String> listed = new ArrayList<>();
    for (Long id : ids.subList(0, Math.min(ids.size(), 50))) {
      listed.add(EntityIds.format(id));
    }
    after.put("entity_ids", listed);
    Map<String, Object> was = new LinkedHashMap<>();
    Map<String, Integer> previous = new LinkedHashMap<>();
    before
        .values()
        .forEach(v -> previous.merge(v == null ? "token_default" : v.toString(), 1, Integer::sum));
    was.put("profiles", previous);
    audit.record(
        AuditEvent.HOST_AGENT_PROFILE_ASSIGNED,
        actor,
        new Target(
            "host_agent_profile",
            profileId == null ? null : profileId.toString(),
            profile == null ? "token default" : profile.name()),
        AuditResult.success(),
        was,
        after);
    return changed;
  }

  /**
   * Sets the default profile of a host token ({@code profileId} null: the built-in profile).
   *
   * @throws ApiException 404 for an unknown token, 400 for an unknown profile
   */
  public void setTokenDefault(Actor actor, UUID tokenId, @Nullable UUID profileId) {
    StoredHostToken token =
        tokens
            .get(tokenId)
            .orElseThrow(
                () -> new ApiException(ErrorCode.NOT_FOUND, "The host token does not exist"));
    Profile profile = null;
    if (profileId != null) {
      profile =
          repository
              .profile(profileId)
              .orElseThrow(
                  () ->
                      new ApiException(ErrorCode.INVALID_REQUEST, "The profile does not exist")
                          .detail("default_profile_id", "not_found"));
    }
    UUID previous = repository.tokenDefault(tokenId).orElse(null);
    if (Objects.equals(previous, profileId)) {
      return;
    }
    repository.setTokenDefault(tokenId, profileId);
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("default_profile_id", previous == null ? "default" : previous.toString());
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("default_profile_id", profileId == null ? "default" : profileId.toString());
    after.put("profile_name", profile == null ? "Default" : profile.name());
    audit.record(
        AuditEvent.HOST_AGENT_PROFILE_ASSIGNED,
        actor,
        new Target("host_token", tokenId.toString(), token.prefix()),
        AuditResult.success("token_default"),
        before,
        after);
  }

  /** The default profile of a host token, or null (the built-in profile). */
  public @Nullable UUID tokenDefault(UUID tokenId) {
    return repository.tokenDefault(tokenId).orElse(null);
  }

  /** The default profiles of the host tokens that have one. */
  public Map<UUID, UUID> tokenDefaults() {
    return repository.tokenDefaults();
  }

  // --- the host's endpoints
  // -----------------------------------------------------------------------

  /**
   * The answer to {@code GET /api/v1/host-agent/settings}.
   *
   * @param status 200 or 304
   * @param etag the entity tag (quoted)
   * @param body the body of a 200, empty for a 304
   */
  public record SettingsAnswer(int status, String etag, String body) {}

  /**
   * Serves the settings of a host.
   *
   * @param authorization the {@code Authorization} header
   * @param host the {@code host} parameter
   * @param instanceId the {@code instance_id} parameter, or null
   * @param ifNoneMatch the {@code If-None-Match} header, or null
   * @param peer the client address
   * @throws ApiException 400, 401, 403, 429, 503 as in the class comment
   */
  public SettingsAnswer settings(
      @Nullable String authorization,
      @Nullable String host,
      @Nullable String instanceId,
      @Nullable String ifNoneMatch,
      String peer) {
    long nowMs = clock.millis();
    StoredHostToken token = authenticate(authorization, peer, nowMs);
    String name = hostName(host);
    if (instanceId != null && !instanceId.isEmpty() && !EC2_ID.matcher(instanceId).matches()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "instance_id is an EC2 instance id")
          .detail("instance_id", "invalid");
    }
    limitHost(token, name, "settings", nowMs);
    long entityId = admit(token, name, peer, nowMs);
    Profile profile = effective(entityId, token.id());
    String etag = etag(profile);
    Instant now = clock.instant();
    if (ifNoneMatch != null && matches(ifNoneMatch, etag)) {
      repository.offered(entityId, name, token.id(), null, null, now);
      return new SettingsAnswer(304, etag, "");
    }
    repository.offered(entityId, name, token.id(), profile.id(), profile.version(), now);
    return new SettingsAnswer(200, etag, body(profile));
  }

  /**
   * Stores the status report of a host's sync ({@code POST /api/v1/host-agent/settings/status}).
   *
   * @param authorization the {@code Authorization} header
   * @param body the request body (UTF-8 text)
   * @param peer the client address
   * @throws ApiException 400, 401, 403, 429, 503 as in the class comment
   */
  public void status(@Nullable String authorization, byte @Nullable [] body, String peer) {
    long nowMs = clock.millis();
    StoredHostToken token = authenticate(authorization, peer, nowMs);
    StatusReport report = StatusReport.parse(body);
    String name = report.host();
    limitHost(token, name, "status", nowMs);
    long entityId = admit(token, name, peer, nowMs);
    Instant now = clock.instant();
    SyncRow row = repository.sync(entityId).orElse(null);
    UUID profileId = null;
    if (report.version() > 0) {
      if (row != null
          && row.offeredProfileId() != null
          && Objects.equals(row.offeredVersion(), report.version())) {
        profileId = row.offeredProfileId();
      } else {
        Profile p = effective(entityId, token.id());
        if (p.version() == report.version()) {
          profileId = p.id();
        } else if (row != null && row.offeredProfileId() != null) {
          profileId = row.offeredProfileId();
        } else {
          profileId = p.id();
        }
      }
    }
    int version = report.version();
    if ("rejected".equals(report.state())) {
      Refused refused = refused(row, profileId, version);
      profileId = refused.profileId();
      version = refused.version();
    }
    repository.status(
        new HostAgentSettingsRepository.Status(
            entityId,
            name,
            token.id(),
            report.state(),
            version,
            profileId,
            report.reason(),
            report.agent(),
            report.sync(),
            report.policy(),
            report.os(),
            report.mode(),
            now));
    if ("rejected".equals(report.state())) {
      auditRejection(token, name, peer, profileId, version, report);
    }
  }

  /** The profile and version a {@code rejected} status report refuses. */
  record Refused(@Nullable UUID profileId, int version) {}

  /**
   * The profile version a {@code rejected} report refuses. The host's {@code version} line is the
   * version it keeps running (0: none applied, docs/27 section 3.3.11.6); the version it refused is
   * the one this server offered it last ({@code offered_*}, written by every 200 answer). Without
   * an offer on record the report's own profile and version are taken (a report that names the
   * refused version itself gives the same result).
   *
   * @param row the host's sync row before this report, or null
   * @param profileId the profile resolved for the report's version, or null
   * @param reported the report's {@code version}
   */
  static Refused refused(@Nullable SyncRow row, @Nullable UUID profileId, int reported) {
    if (row != null && row.offeredProfileId() != null && row.offeredVersion() != null) {
      return new Refused(row.offeredProfileId(), row.offeredVersion());
    }
    return new Refused(profileId, reported);
  }

  private void auditRejection(
      StoredHostToken token,
      String host,
      String peer,
      @Nullable UUID profileId,
      int version,
      StatusReport report) {
    String key = host + "/" + profileId + "/" + version;
    long now = clock.millis();
    boolean[] due = {false};
    rejectionAudits
        .asMap()
        .compute(
            key,
            (k, before) -> {
              if (before == null
                  || now - before >= REJECTION_AUDIT_PERIOD.toMillis()
                  || now < before) {
                due[0] = true;
                return now;
              }
              return before;
            });
    if (!due[0]) {
      return;
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("host", host);
    after.put("profile_id", profileId == null ? "" : profileId.toString());
    after.put("version", version);
    after.put("reason", report.reason() == null ? "" : report.reason());
    after.put("at_most", "one record per host and version and hour");
    audit.record(
        AuditEvent.HOST_AGENT_SETTINGS_REJECTED,
        new Actor(Actor.Type.AGENT, token.prefix(), token.prefix(), peer, null),
        new Target("host", host, host),
        AuditResult.rejected("settings_rejected"),
        null,
        after);
    LOG.info("Host {} rejected the remote settings version {}", host, version);
  }

  /** The host token of {@code Authorization: Bearer argos_h_...}, or 401 / 429. */
  private StoredHostToken authenticate(@Nullable String authorization, String peer, long nowMs) {
    if (authFailures.atLimit(peer, nowMs)) {
      throw new ApiException(ErrorCode.RATE_LIMITED).header("Retry-After", "60");
    }
    String bearer = bearer(authorization);
    if (bearer == null || !HostTokens.isWellFormed(bearer)) {
      authFailures.record(peer, nowMs);
      throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
    Optional<StoredHostToken> found;
    try {
      found = tokens.find(HostTokens.hash(bearer));
    } catch (TokenStoreUnavailableException e) {
      throw new ApiException(ErrorCode.STORAGE_UNAVAILABLE);
    }
    if (found.isEmpty()) {
      authFailures.record(peer, nowMs);
      throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
    StoredHostToken token = found.get();
    if (!token.authenticates(clock.instant())) {
      agentAudit.tokenRefused(
          token.id(),
          token.prefix(),
          peer,
          token.revokedAt() != null ? "host_token_revoked" : "host_token_expired");
      throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
    if (tokenRate.atLimit(token.id(), nowMs)) {
      throw new ApiException(ErrorCode.RATE_LIMITED).header("Retry-After", "1");
    }
    tokenRate.record(token.id(), nowMs);
    tokens.used(token);
    return token;
  }

  /** The token of {@code Bearer <token>}, or null. */
  static @Nullable String bearer(@Nullable String authorization) {
    if (authorization == null || !authorization.startsWith("Bearer ")) {
      return null;
    }
    String t = authorization.substring("Bearer ".length()).strip();
    return t.isEmpty() ? null : t;
  }

  private static String hostName(@Nullable String host) {
    String name = HostNames.normalize(host);
    if (name == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "host is the host name of the host")
          .detail("host", host == null || host.isBlank() ? "required" : "invalid");
    }
    return name;
  }

  private void limitHost(StoredHostToken token, String host, String endpoint, long nowMs) {
    String key = token.id() + "/" + host + "/" + endpoint;
    if (hostRate.atLimit(key, nowMs)) {
      throw new ApiException(ErrorCode.RATE_LIMITED)
          .header("Retry-After", Long.toString(HOST_INTERVAL.toSeconds()));
    }
    hostRate.record(key, nowMs);
  }

  /**
   * The host entity of a request: 403 for a host bound to another token, 429 beyond the token's
   * host limits.
   */
  private long admit(StoredHostToken token, String host, String peer, long nowMs) {
    Admission claim = tracker.claim(host, token.id());
    long entityId = catalog.resolveId(EntityKind.HOST, host);
    HostAgentView view = tracker.find(entityId).orElse(null);
    boolean boundElsewhere =
        claim == Admission.BOUND_TO_OTHER_TOKEN
            || (view != null && view.tokenId() != null && !token.id().equals(view.tokenId()));
    if (boundElsewhere) {
      agentAudit.bindingRefused(
          host, token.prefix(), token.id(), tracker.boundToken(host).orElse(null), peer);
      throw new ApiException(ErrorCode.FORBIDDEN, "The host is bound to another host token")
          .detail("host", "bound_to_other_token");
    }
    if (view != null) {
      return entityId;
    }
    if (claim != Admission.ACCEPTED) {
      throw new ApiException(ErrorCode.RATE_LIMITED)
          .detail("host", Objects.requireNonNullElse(claim.reason(), "host_limit"))
          .header("Retry-After", "60");
    }
    if (repository.sync(entityId).isPresent()) {
      return entityId;
    }
    if (newHosts.atLimit(token.id(), nowMs)) {
      throw new ApiException(ErrorCode.RATE_LIMITED)
          .detail("host", "host_new_hosts")
          .header("Retry-After", "60");
    }
    if (repository.syncCount(token.id()) >= maxSyncRowsPerToken) {
      repository.deleteStale(token.id(), clock.instant().minus(STALE_SYNC));
      if (repository.syncCount(token.id()) >= maxSyncRowsPerToken) {
        throw new ApiException(ErrorCode.RATE_LIMITED)
            .detail("host", "host_token_hosts")
            .header("Retry-After", "3600");
      }
    }
    newHosts.record(token.id(), nowMs);
    return entityId;
  }

  /**
   * The profile a host uses: the one assigned to it, else the default profile of {@code tokenId},
   * else the built-in profile.
   */
  public Profile effective(long entityId, @Nullable UUID tokenId) {
    Optional<UUID> assigned = repository.assignment(entityId);
    if (assigned.isPresent()) {
      Optional<Profile> p = repository.profile(assigned.get());
      if (p.isPresent()) {
        return p.get();
      }
    }
    if (tokenId != null) {
      Optional<UUID> byToken = repository.tokenDefault(tokenId);
      if (byToken.isPresent()) {
        Optional<Profile> p = repository.profile(byToken.get());
        if (p.isPresent()) {
          return p.get();
        }
      }
    }
    return builtIn();
  }

  /** The built-in profile "Default". */
  public Profile builtIn() {
    return repository.builtIn().orElseThrow(() -> new ApiException(ErrorCode.STORAGE_UNAVAILABLE));
  }

  /** {@code "<profile id>-<version>"}. */
  public static String etag(Profile p) {
    return "\"" + p.id() + "-" + p.version() + "\"";
  }

  /**
   * Whether an {@code If-None-Match} header matches {@code etag}: {@code *}, or one of a comma list
   * of (weak or strong) tags equals it.
   */
  static boolean matches(String ifNoneMatch, String etag) {
    for (String part : ifNoneMatch.split(",", 32)) {
      String t = part.strip();
      if (t.equals("*")) {
        return true;
      }
      if (t.startsWith("W/")) {
        t = t.substring(2);
      }
      if (ETAG.matcher(t).matches() && t.equals(etag)) {
        return true;
      }
    }
    return false;
  }

  /** The body of a 200 (the shared contract of docs/27 section 3.3.11). */
  public static String body(Profile p) {
    return body(p.name(), p.version(), p.options());
  }

  /** The body of a profile {@code name} at {@code version} with normalised {@code options}. */
  public static String body(String name, int version, String options) {
    StringBuilder out = new StringBuilder();
    out.append(BODY_HEADER).append('\n');
    out.append("# profile ").append(name).append('\n');
    out.append("# version ").append(version).append('\n');
    out.append(options);
    return out.toString();
  }

  // --- views
  // --------------------------------------------------------------------------------------

  /**
   * The settings of one host as the host list and detail show them.
   *
   * @param profileId the profile the host should use
   * @param profileName its name
   * @param source where the profile comes from: {@code host} (assigned), {@code token} (the token's
   *     default) or {@code default} (the built-in profile)
   * @param desiredVersion the profile's current version
   * @param appliedVersion the version the host reports as applied (0: none)
   * @param appliedProfileId the profile of that version, or null
   * @param state {@code applied}, {@code pending}, {@code rejected} or {@code never}
   * @param reason the reason of the rejection of the desired version, or null
   * @param lastSync the host's last call of the settings endpoints, or null
   * @param lastStatus the host's last status report, or null
   * @param syncVersion the sync script version, or null
   * @param mode {@code remote} or {@code local} as the host last said, or null
   * @param policy the local policy summary (key, value), empty when unknown
   * @param reportedVersion {@code argos.settings.version} of the host's exports, or null
   * @param reportedMode {@code argos.settings.mode} of the host's exports, or null
   * @param agentVersion the collector version the status report gave, or null
   * @param os the distribution the status report gave, or null
   */
  public record HostSettingsView(
      UUID profileId,
      String profileName,
      String source,
      int desiredVersion,
      int appliedVersion,
      @Nullable UUID appliedProfileId,
      String state,
      @Nullable String reason,
      @Nullable Instant lastSync,
      @Nullable Instant lastStatus,
      @Nullable String syncVersion,
      @Nullable String mode,
      Map<String, String> policy,
      @Nullable Integer reportedVersion,
      @Nullable String reportedMode,
      @Nullable String agentVersion,
      @Nullable String os) {}

  /**
   * The settings of some hosts.
   *
   * @param hosts host entity → the token the host is bound to (null: unbound or unknown)
   */
  public Map<Long, HostSettingsView> views(Map<Long, @Nullable UUID> hosts) {
    Map<Long, HostSettingsView> out = new LinkedHashMap<>();
    if (hosts.isEmpty()) {
      return out;
    }
    Map<UUID, Profile> profiles = new LinkedHashMap<>();
    Profile builtIn = null;
    for (Profile p : repository.profiles()) {
      profiles.put(p.id(), p);
      if (p.builtIn() && builtIn == null) {
        builtIn = p;
      }
    }
    if (builtIn == null) {
      return out;
    }
    Map<Long, UUID> assigned = repository.assignments(hosts.keySet());
    Map<UUID, UUID> defaults = repository.tokenDefaults();
    Map<Long, SyncRow> syncs = repository.syncs(hosts.keySet());
    for (Map.Entry<Long, @Nullable UUID> e : hosts.entrySet()) {
      long id = e.getKey();
      SyncRow row = syncs.get(id);
      UUID token = e.getValue() != null ? e.getValue() : row == null ? null : row.tokenId();
      Profile profile = null;
      String source = "default";
      UUID a = assigned.get(id);
      if (a != null && profiles.containsKey(a)) {
        profile = profiles.get(a);
        source = "host";
      } else if (token != null
          && defaults.containsKey(token)
          && profiles.containsKey(defaults.get(token))) {
        profile = profiles.get(defaults.get(token));
        source = "token";
      }
      if (profile == null) {
        profile = builtIn;
      }
      out.put(id, view(profile, source, row));
    }
    return out;
  }

  /** The settings of one host. */
  public Optional<HostSettingsView> view(long entityId, @Nullable UUID tokenId) {
    Map<Long, @Nullable UUID> one = new LinkedHashMap<>();
    one.put(entityId, tokenId);
    return Optional.ofNullable(views(one).get(entityId));
  }

  static HostSettingsView view(Profile profile, String source, @Nullable SyncRow row) {
    String state = state(profile, row);
    String reason = row != null && "rejected".equals(state) ? row.reason() : null;
    return new HostSettingsView(
        profile.id(),
        profile.name(),
        source,
        profile.version(),
        row == null ? 0 : row.appliedVersion(),
        row == null ? null : row.appliedProfileId(),
        state,
        reason,
        row == null ? null : row.lastCheck(),
        row == null ? null : row.lastStatus(),
        row == null ? null : row.syncVersion(),
        row == null ? null : row.mode(),
        row == null ? Map.of() : policy(row.policy()),
        row == null ? null : row.reportedVersion(),
        row == null ? null : row.reportedMode(),
        row == null ? null : row.agentVersion(),
        row == null ? null : row.os());
  }

  /**
   * The sync state against the desired profile: {@code never} without a status report, {@code
   * applied} when the applied version is the desired one, {@code rejected} when the host refused
   * the desired version, else {@code pending}.
   */
  static String state(Profile desired, @Nullable SyncRow row) {
    if (row == null || row.lastStatus() == null) {
      return "never";
    }
    if (desired.id().equals(row.appliedProfileId()) && row.appliedVersion() == desired.version()) {
      return "applied";
    }
    if ("rejected".equals(row.state())
        && desired.id().equals(row.rejectedProfileId())
        && Objects.equals(row.rejectedVersion(), desired.version())) {
      return "rejected";
    }
    return "pending";
  }

  /**
   * The policy summary as keys and values: {@code k=v} items separated by commas; an item without
   * {@code =} continues the value before it (a list value such as {@code log_roots=/var/log,/opt}).
   */
  static Map<String, String> policy(@Nullable String summary) {
    Map<String, String> out = new LinkedHashMap<>();
    if (summary == null || summary.isBlank()) {
      return out;
    }
    String last = null;
    for (String item : summary.split(",", 100)) {
      int eq = item.indexOf('=');
      String key = eq < 0 ? null : item.substring(0, eq).strip();
      if (key != null && POLICY_KEY.matcher(key).matches()) {
        out.put(key, item.substring(eq + 1).strip());
        last = key;
      } else if (last != null) {
        out.put(last, out.get(last) + "," + item.strip());
      }
    }
    return out;
  }

  /**
   * Whether a collector version is older than the version this server pins ({@link
   * HostAgentConfigRenderer#COLLECTOR_VERSION}, ADR-0011 C-344 (2)): numeric comparison of the
   * dotted parts, a leading {@code v} and a suffix after {@code -} or {@code +} ignored. Null when
   * the version is unknown or not of that form.
   */
  public static @Nullable Boolean outdated(@Nullable String version) {
    int[] have = dotted(version);
    int[] want = dotted(HostAgentConfigRenderer.COLLECTOR_VERSION);
    if (have == null || want == null) {
      return null;
    }
    for (int i = 0; i < Math.max(have.length, want.length); i++) {
      int h = i < have.length ? have[i] : 0;
      int w = i < want.length ? want[i] : 0;
      if (h != w) {
        return h < w;
      }
    }
    return false;
  }

  private static int @Nullable [] dotted(@Nullable String version) {
    if (version == null) {
      return null;
    }
    String v = version.strip();
    if (v.startsWith("v") || v.startsWith("V")) {
      v = v.substring(1);
    }
    int cut = v.length();
    for (char c : new char[] {'-', '+', ' '}) {
      int i = v.indexOf(c);
      if (i >= 0 && i < cut) {
        cut = i;
      }
    }
    v = v.substring(0, cut);
    if (!v.matches("[0-9]{1,6}(\\.[0-9]{1,6}){0,3}")) {
      return null;
    }
    String[] parts = v.split("\\.", -1);
    int[] out = new int[parts.length];
    for (int i = 0; i < parts.length; i++) {
      out[i] = Integer.parseInt(parts[i]);
    }
    return out;
  }

  /** The options of version {@code version} of a profile, or empty. */
  public Optional<String> versionOptions(UUID profileId, int version) {
    return repository.versionOptions(profileId, version);
  }

  // --- the settings markers of exports (the OTLP intake)
  // ------------------------------------------

  /**
   * Records the settings markers of a host's export ({@code argos.settings.version}, {@code
   * argos.settings.mode}; ADR-0011 C-342 (3)). Cheap and never blocking: the value is kept in
   * memory and {@link #flushReported} writes the changed ones. Values of a wrong form are ignored.
   *
   * @param entityId the host entity
   * @param hostName the normalised host name
   * @param version the version attribute, or null
   * @param mode the mode attribute, or null
   */
  public void observeReported(
      long entityId, String hostName, @Nullable String version, @Nullable String mode) {
    if (version == null || mode == null || !NUMBER.matcher(version).matches()) {
      return;
    }
    if (!HostAgentConfigRenderer.SETTINGS_MODES.contains(mode)) {
      return;
    }
    if (!reported.containsKey(entityId) && reported.size() >= HostAgentTracker.MAX_HOSTS) {
      return;
    }
    reported.put(
        entityId,
        new HostAgentSettingsRepository.Reported(
            entityId, hostName, Integer.parseInt(version), mode, clock.instant()));
  }

  /** Writes the settings markers that changed since the last write (every 10 s). */
  public void flushReported() {
    List<HostAgentSettingsRepository.Reported> changed = new ArrayList<>();
    for (HostAgentSettingsRepository.Reported r : reported.values()) {
      String value = r.version() + "/" + r.mode();
      if (!value.equals(reportedStored.get(r.entityId()))) {
        changed.add(r);
      }
    }
    if (changed.isEmpty()) {
      return;
    }
    try {
      repository.reported(changed);
      for (HostAgentSettingsRepository.Reported r : changed) {
        reportedStored.put(r.entityId(), r.version() + "/" + r.mode());
      }
    } catch (DataAccessException e) {
      LOG.warn("The settings versions of host agents could not be stored; retrying");
    }
    if (reportedStored.size() > HostAgentTracker.MAX_HOSTS * 2) {
      reportedStored.keySet().retainAll(reported.keySet());
    }
  }

  // --- helpers
  // ------------------------------------------------------------------------------------

  private static List<String> lines(String options) {
    return options.isEmpty()
        ? List.of()
        : List.of(options.split("\n", -1)).stream().filter(l -> !l.isEmpty()).toList();
  }

  private static String name(@Nullable String name) {
    String n = name == null ? "" : name.strip();
    if (n.isEmpty() || n.length() > MAX_NAME_CHARS || hasControl(n)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "name is 1 to 64 characters")
          .detail("name", n.isEmpty() ? "required" : "invalid");
    }
    return n;
  }

  private static String description(@Nullable String description) {
    String d = description == null ? "" : description.strip();
    if (d.length() > MAX_DESCRIPTION_CHARS || hasControl(d)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "description is at most 512 characters")
          .detail("description", "invalid");
    }
    return d;
  }

  /**
   * The normalised options, or 400 with one detail per problem ({@code options[<line>]}, the
   * problem code) and the first problem's fixed text in the message (never the option text).
   */
  static String options(@Nullable String options) {
    HostSettingsOptions.Parsed parsed = HostSettingsOptions.parse(options);
    if (!parsed.valid()) {
      HostSettingsOptions.Problem first = parsed.problems().get(0);
      int more = parsed.problems().size() - 1;
      ApiException e =
          new ApiException(
              ErrorCode.INVALID_REQUEST,
              "The options are invalid: line "
                  + first.line()
                  + ": "
                  + first.message()
                  + (more > 0 ? "; " + more + " more in the details" : ""));
      int n = 0;
      for (HostSettingsOptions.Problem p : parsed.problems()) {
        if (n++ == 50) {
          break;
        }
        e.detail("options[" + p.line() + "]", p.code());
      }
      throw e;
    }
    return parsed.normalized();
  }

  private static boolean hasControl(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x20 || c == 0x7f) {
        return true;
      }
    }
    return false;
  }

  private static Target target(Profile p) {
    return new Target("host_agent_profile", p.id().toString(), p.name());
  }

  private static Map<String, Object> profileFields(Profile p) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("name", p.name());
    m.put("description", p.description());
    m.put("version", p.version());
    String o = p.options();
    if (o.length() > MAX_AUDIT_OPTIONS_CHARS) {
      m.put("options", o.substring(0, MAX_AUDIT_OPTIONS_CHARS));
      m.put("options_truncated", true);
    } else {
      m.put("options", o);
    }
    return m;
  }

  private static ApiException notFound() {
    return new ApiException(ErrorCode.NOT_FOUND, "The collection profile does not exist");
  }

  private static ApiException nameTaken() {
    return new ApiException(ErrorCode.ALREADY_EXISTS, "A collection profile has this name")
        .detail("name", "already_exists");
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

  /**
   * A status report of a host's sync script (the shared contract of docs/27 section 3.3.11): lines
   * {@code key value}; unknown keys are ignored, the first of a repeated key counts.
   *
   * @param host the normalised host name
   * @param version the version the report names (0: none)
   * @param state {@code applied}, {@code rejected} or {@code unchanged}
   * @param reason the rejection reason, or null
   * @param agent the collector version, or null
   * @param sync the sync script version, or null
   * @param mode {@code remote} or {@code local}, or null
   * @param policy the policy summary, or null
   * @param os the distribution and version, or null
   */
  record StatusReport(
      String host,
      int version,
      String state,
      @Nullable String reason,
      @Nullable String agent,
      @Nullable String sync,
      @Nullable String mode,
      @Nullable String policy,
      @Nullable String os) {

    static final Set<String> STATES = Set.of("applied", "rejected", "unchanged");

    /** Parses a report; 400 with the field for a missing or bad value. */
    static StatusReport parse(byte @Nullable [] body) {
      if (body == null || body.length == 0) {
        throw bad("body", "required");
      }
      if (body.length > MAX_STATUS_BYTES) {
        throw bad("body", "too_large");
      }
      String text = new String(body, StandardCharsets.UTF_8);
      Map<String, String> values = new LinkedHashMap<>();
      String[] lines = text.split("\n", -1);
      if (lines.length > MAX_STATUS_LINES + 1) {
        throw bad("body", "too_many_lines");
      }
      for (String raw : lines) {
        String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
        if (line.isBlank()) {
          continue;
        }
        if (hasControl(line)) {
          throw bad("body", "control_character");
        }
        int space = line.indexOf(' ');
        String key = space < 0 ? line : line.substring(0, space);
        String value = space < 0 ? "" : line.substring(space + 1).strip();
        values.putIfAbsent(key.toLowerCase(Locale.ROOT), value);
      }
      String host = HostNames.normalize(values.get("host"));
      if (host == null) {
        throw bad("host", values.containsKey("host") ? "invalid" : "required");
      }
      String v = values.get("version");
      if (v == null || !NUMBER.matcher(v).matches()) {
        throw bad("version", v == null ? "required" : "invalid");
      }
      String state = values.get("state");
      if (state == null || !STATES.contains(state)) {
        throw bad("state", state == null ? "required" : "invalid");
      }
      String reason = values.get("reason");
      if (reason != null && reason.length() > MAX_REASON_CHARS) {
        reason = reason.substring(0, MAX_REASON_CHARS);
      }
      if ("rejected".equals(state) && (reason == null || reason.isEmpty())) {
        reason = "no reason given";
      }
      if (!"rejected".equals(state)) {
        reason = null;
      }
      String agent = optional(values.get("agent"), VERSION_TEXT, "agent");
      String sync = optional(values.get("sync"), VERSION_TEXT, "sync");
      String mode = values.get("mode");
      if (mode != null && !HostAgentConfigRenderer.SETTINGS_MODES.contains(mode)) {
        throw bad("mode", "invalid");
      }
      String policy = values.get("policy");
      if (policy != null && policy.length() > MAX_POLICY_CHARS) {
        throw bad("policy", "too_long");
      }
      String os = values.get("os");
      if (os != null && os.length() > MAX_OS_CHARS) {
        os = os.substring(0, MAX_OS_CHARS);
      }
      return new StatusReport(
          host,
          Integer.parseInt(v),
          state,
          reason,
          agent,
          sync,
          mode,
          policy == null || policy.isEmpty() ? null : policy,
          os == null || os.isEmpty() ? null : os);
    }

    private static @Nullable String optional(
        @Nullable String value, Pattern pattern, String field) {
      if (value == null || value.isEmpty()) {
        return null;
      }
      if (!pattern.matcher(value).matches()) {
        throw bad(field, "invalid");
      }
      return value;
    }

    private static ApiException bad(String field, String reason) {
      return new ApiException(ErrorCode.INVALID_REQUEST, "The status report is invalid")
          .detail(field, reason);
    }
  }
}
