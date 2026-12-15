/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.collector.api.TokenHash;
import io.argos.server.collector.api.TokenStoreUnavailableException;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.StoredHostToken;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Host agent tokens (docs/27 sections 3.3 and 4, ADR-0011 C-336, SEC-142): issuance by an
 * administrator, the list, revocation, and the lookup of the OTLP intake with its cache.
 *
 * <ul>
 *   <li>The token text exists only in {@link Issued} (the issuance response) and in locals of the
 *       intake's authentication; PostgreSQL holds the SHA-256 hex and the display prefix.
 *   <li>A token expires after {@value #DEFAULT_EXPIRES_IN_DAYS} days unless the administrator
 *       chooses 1 to {@value #MAX_EXPIRES_IN_DAYS} days or explicitly no expiry (ADR-0011 C-339
 *       (5)); the token expiry gauges include host tokens ({@code TokenExpiryJob}).
 *   <li>A token may give its hosts teams (0 or more, chosen at issuance, ADR-0011 C-341 (1)): a
 *       host bound to the token gets them when it is bound.
 *   <li>The lookup caches a found token for 60 s and an unknown hash for 10 s. A revocation through
 *       this service drops the token from the cache at once; a revocation in another process (or an
 *       expiry) is picked up by {@link #watchRevocations} within 2 s, so a revoked token is refused
 *       within 5 s (the agent token rule of 16 §2.2).
 * </ul>
 */
@Service
public class HostTokenService {

  private static final Logger LOG = LoggerFactory.getLogger(HostTokenService.class);

  /** Longest expiry an administrator may choose. */
  public static final int MAX_EXPIRES_IN_DAYS = 3650;

  /** Expiry of a token issued without a choice (ADR-0011 C-339 (5)). */
  public static final int DEFAULT_EXPIRES_IN_DAYS = 365;

  /** Most teams of one token. */
  public static final int MAX_TEAMS = 20;

  /** Longest token name. */
  public static final int MAX_NAME_CHARS = 64;

  /** Longest revocation reason. */
  public static final int MAX_REASON_CHARS = 512;

  /** Period of the revocation watcher. */
  public static final long WATCH_PERIOD_MILLIS = 2_000;

  /** How far back the watcher looks for revocations and expiries. */
  static final Duration RECENT = Duration.ofMinutes(5);

  private static final Duration POSITIVE_TTL = Duration.ofSeconds(60);
  private static final Duration NEGATIVE_TTL = Duration.ofSeconds(10);
  private static final long MAX_CACHED = 10_000;
  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final HostTokenRepository repository;
  private final AuditService audit;
  private final Clock clock;
  private final Cache<TokenHash, StoredHostToken> found =
      Caffeine.newBuilder().maximumSize(MAX_CACHED).expireAfterWrite(POSITIVE_TTL).build();
  private final Cache<TokenHash, Boolean> unknown =
      Caffeine.newBuilder().maximumSize(MAX_CACHED).expireAfterWrite(NEGATIVE_TTL).build();
  private final Map<UUID, Long> touched = new ConcurrentHashMap<>();
  private final AtomicLong lastWatchWarn = new AtomicLong();

  public HostTokenService(HostTokenRepository repository, AuditService audit, Clock clock) {
    this.repository = repository;
    this.audit = audit;
    this.clock = clock;
  }

  /**
   * A newly issued token: the only time its text is available.
   *
   * @param token the token text
   * @param stored the stored row
   */
  public record Issued(String token, StoredHostToken stored) {
    @Override
    public String toString() {
      return "Issued[prefix=" + stored.prefix() + "]";
    }
  }

  /**
   * Issues a token that expires after {@value #DEFAULT_EXPIRES_IN_DAYS} days, without teams.
   *
   * @param expiresInDays 1 to {@value #MAX_EXPIRES_IN_DAYS}, or null for the default
   */
  public Issued issue(Actor actor, String name, @Nullable Integer expiresInDays) {
    return issue(actor, name, expiresInDays, false, List.of());
  }

  /**
   * Issues a token.
   *
   * @param name the administrator's label, 1 to {@value #MAX_NAME_CHARS} characters
   * @param expiresInDays 1 to {@value #MAX_EXPIRES_IN_DAYS}, or null for the default ({@value
   *     #DEFAULT_EXPIRES_IN_DAYS}) unless {@code noExpiry}
   * @param noExpiry the explicit choice of a token that never expires (no {@code expiresInDays})
   * @param teams the teams the token gives its hosts (at most {@value #MAX_TEAMS})
   * @throws ApiException 400 {@code invalid_request} for a bad name, expiry or team
   */
  public Issued issue(
      Actor actor,
      String name,
      @Nullable Integer expiresInDays,
      boolean noExpiry,
      List<UUID> teams) {
    String label = name == null ? "" : name.strip();
    if (label.isEmpty() || label.length() > MAX_NAME_CHARS || hasControl(label)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "name must be 1 to 64 characters")
          .detail("name", "invalid");
    }
    if (expiresInDays != null && (expiresInDays < 1 || expiresInDays > MAX_EXPIRES_IN_DAYS)) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST, "expires_in_days must be from 1 to 3650 days")
          .detail("expires_in_days", "out_of_range");
    }
    if (noExpiry && expiresInDays != null) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST, "expires_in_days and no_expiry exclude each other")
          .detail("expires_in_days", "conflict");
    }
    Set<UUID> teamIds = new LinkedHashSet<>(teams == null ? List.of() : teams);
    if (teamIds.contains(null)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "A team id is missing")
          .detail("teams", "invalid");
    }
    if (teamIds.size() > MAX_TEAMS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "At most " + MAX_TEAMS + " teams")
          .detail("teams", "too_many");
    }
    Instant now = clock.instant();
    String token = HostTokens.generate();
    UUID id = UUID.randomUUID();
    String prefix = HostTokens.displayPrefix(token);
    Instant expiresAt =
        noExpiry
            ? null
            : now.plus(
                Duration.ofDays(expiresInDays == null ? DEFAULT_EXPIRES_IN_DAYS : expiresInDays));
    Set<UUID> missing =
        repository.insert(
            id, label, HostTokens.hash(token), prefix, userId(actor), now, expiresAt, teamIds);
    if (!missing.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "A team does not exist")
          .detail("teams", "not_found");
    }
    unknown.invalidateAll();
    StoredHostToken stored = repository.find(id).orElseThrow();
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("name", label);
    after.put("token_prefix", prefix);
    after.put("expires_at", expiresAt == null ? "never" : expiresAt.toString());
    List<String> teamTexts = new ArrayList<>();
    teamIds.forEach(t -> teamTexts.add(t.toString()));
    after.put("teams", teamTexts);
    audit.record(
        AuditEvent.HOST_TOKEN_ISSUED,
        actor,
        target(id, prefix),
        AuditResult.success(),
        null,
        after);
    LOG.info("Host agent token {} issued", prefix);
    return new Issued(token, stored);
  }

  /** The tokens, newest first. */
  public List<StoredHostToken> list() {
    return repository.list();
  }

  /** The teams of every token, by token (the token list). */
  public Map<UUID, List<HostTokenRepository.TokenTeam>> teams() {
    return repository.allTeams();
  }

  /** The teams of one token. */
  public Set<UUID> teams(UUID tokenId) {
    return repository.teams(tokenId);
  }

  /** The token {@code id} (not the cache). */
  public Optional<StoredHostToken> get(UUID id) {
    return repository.find(id);
  }

  /**
   * Revokes a token; the intake refuses it from now on.
   *
   * @throws ApiException 404 when the token does not exist, 409 {@code invalid_state} when it is
   *     revoked already, 400 for a bad reason
   */
  public StoredHostToken revoke(Actor actor, UUID id, @Nullable String reason) {
    String why = reason == null ? "" : reason.strip();
    if (why.length() > MAX_REASON_CHARS || hasControl(why)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "reason must be at most 512 characters")
          .detail("reason", "invalid");
    }
    StoredHostToken before =
        repository
            .find(id)
            .orElseThrow(
                () -> new ApiException(ErrorCode.NOT_FOUND, "The host token does not exist"));
    if (before.revokedAt() != null) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The host token is revoked already")
          .detail("id", "revoked");
    }
    StoredHostToken after =
        repository
            .revoke(id, userId(actor), why, clock.instant())
            .orElseThrow(
                () ->
                    new ApiException(ErrorCode.INVALID_STATE, "The host token is revoked already")
                        .detail("id", "revoked"));
    found.invalidate(after.hash());
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("state", "revoked");
    details.put("reason_length", why.length());
    audit.record(
        AuditEvent.HOST_TOKEN_REVOKED,
        actor,
        target(id, after.prefix()),
        AuditResult.success(),
        Map.of("state", "active"),
        details);
    LOG.info("Host agent token {} revoked", after.prefix());
    return after;
  }

  /**
   * The token of {@code hash} as the intake needs it.
   *
   * @return the stored token, or empty when unknown
   * @throws TokenStoreUnavailableException when PostgreSQL cannot be read
   */
  public Optional<StoredHostToken> find(TokenHash hash) {
    StoredHostToken cached = found.getIfPresent(hash);
    if (cached != null) {
      return Optional.of(cached);
    }
    if (unknown.getIfPresent(hash) != null) {
      return Optional.empty();
    }
    Optional<StoredHostToken> row;
    try {
      row = repository.findByHash(hash);
    } catch (DataAccessException e) {
      throw new TokenStoreUnavailableException("The host token store is unavailable", e);
    }
    if (row.isPresent()) {
      found.put(hash, row.get());
    } else {
      unknown.put(hash, Boolean.TRUE);
    }
    return row;
  }

  /** Records a use of {@code token} (at most once a minute per token; failures are ignored). */
  public void used(StoredHostToken token) {
    long now = clock.millis();
    Long last = touched.get(token.id());
    if (last != null && now - last < 60_000) {
      return;
    }
    touched.put(token.id(), now);
    if (touched.size() > MAX_CACHED) {
      touched.clear();
    }
    try {
      repository.touch(token.id(), Instant.ofEpochMilli(now));
    } catch (DataAccessException e) {
      LOG.debug("last_used_at of a host token not written: {}", e.getClass().getSimpleName());
    }
  }

  /**
   * Drops revoked and expired tokens of the last {@link #RECENT} from the cache (every 2 s), so a
   * revocation by another process (or {@code argos-admin}) takes effect within 5 s.
   */
  @Scheduled(fixedDelay = WATCH_PERIOD_MILLIS, initialDelay = WATCH_PERIOD_MILLIS)
  public void watchRevocations() {
    try {
      for (TokenHash hash : repository.endedSince(clock.instant(), RECENT)) {
        found.invalidate(hash);
      }
    } catch (DataAccessException e) {
      long now = System.nanoTime();
      long last = lastWatchWarn.get();
      if ((last == 0 || now - last >= WARN_INTERVAL_NANOS)
          && lastWatchWarn.compareAndSet(last, now)) {
        LOG.warn(
            "Host token revocations could not be read; cached tokens expire within 60 s: {}",
            e.getClass().getSimpleName());
      }
    }
  }

  private static Target target(UUID id, String prefix) {
    return new Target("host_token", id.toString(), prefix);
  }

  private static boolean hasControl(String s) {
    for (int i = 0; i < s.length(); i++) {
      if (Character.isISOControl(s.charAt(i))) {
        return true;
      }
    }
    return false;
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
