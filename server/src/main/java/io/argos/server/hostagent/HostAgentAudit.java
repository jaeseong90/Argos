/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AsyncAuditDispatcher;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.Target;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The audit records of the host agent's OTLP intake that collector threads raise (ADR-0011 C-339
 * (1), (2)): queued through {@link AsyncAuditDispatcher} (never blocking), at most one record an
 * hour per key by the server clock.
 *
 * <ul>
 *   <li>{@code AGENT_AUTH_FAILED} for a known host token that no longer authenticates (revoked,
 *       expired): one an hour per token, whichever address presents it. No address is blocked for
 *       it (a host that keeps reporting with a revoked token is not an attack on the address).
 *   <li>{@code HOST_AGENT_BINDING_REFUSED}: a report of a host bound to another host token, one an
 *       hour per host and presenting token.
 * </ul>
 *
 * Never the token: actor id and name are the display prefix.
 */
public class HostAgentAudit {

  /** At most one record of a key within this time. */
  public static final Duration PERIOD = Duration.ofHours(1);

  /** Keys remembered at most (the oldest are forgotten first). */
  static final long MAX_KEYS = 100_000;

  /** Records nothing (unit tests). */
  public static final HostAgentAudit NONE = new HostAgentAudit(null, Clock.systemUTC());

  private final @Nullable AsyncAuditDispatcher dispatcher;
  private final Clock clock;
  private final Cache<String, Long> last =
      Caffeine.newBuilder().maximumSize(MAX_KEYS).expireAfterAccess(PERIOD.multipliedBy(2)).build();

  public HostAgentAudit(@Nullable AsyncAuditDispatcher dispatcher, Clock clock) {
    this.dispatcher = dispatcher;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * A known host token that does not authenticate any more was presented.
   *
   * @param tokenId the token
   * @param prefix its display prefix
   * @param peer the client address
   * @param reason {@code host_token_revoked} or {@code host_token_expired}
   * @return whether a record was queued (the first within the hour)
   */
  public boolean tokenRefused(UUID tokenId, String prefix, String peer, String reason) {
    if (!due("token/" + tokenId)) {
      return false;
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("at_most", "one record per token and hour");
    submit(
        AuditEvent.AGENT_AUTH_FAILED,
        prefix,
        new Actor(Actor.Type.AGENT, prefix, prefix, peer, null),
        new Target("token", prefix, null),
        AuditResult.failure(reason),
        after);
    return true;
  }

  /**
   * A report of a host bound to another host token was refused.
   *
   * @param host the normalised host name
   * @param prefix the presenting token's display prefix
   * @param tokenId the presenting token
   * @param boundTokenId the token the host is bound to, or null when unknown
   * @param peer the client address
   * @return whether a record was queued (the first within the hour)
   */
  public boolean bindingRefused(
      String host, String prefix, UUID tokenId, @Nullable UUID boundTokenId, String peer) {
    if (!due("binding/" + host + "/" + tokenId)) {
      return false;
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("host", host);
    after.put("bound_token_id", boundTokenId == null ? "unknown" : boundTokenId.toString());
    after.put("at_most", "one record per host, token and hour");
    submit(
        AuditEvent.HOST_AGENT_BINDING_REFUSED,
        prefix + "/" + host,
        new Actor(Actor.Type.AGENT, prefix, prefix, peer, null),
        new Target("host", host, host),
        AuditResult.rejected(HostAgentReasons.BOUND_TO_OTHER_TOKEN),
        after);
    return true;
  }

  private boolean due(String key) {
    long now = clock.millis();
    boolean[] due = {false};
    last.asMap()
        .compute(
            key,
            (k, before) -> {
              if (before == null || now - before >= PERIOD.toMillis() || now < before) {
                due[0] = true;
                return now;
              }
              return before;
            });
    return due[0];
  }

  private void submit(
      AuditEvent event,
      String key,
      Actor actor,
      Target target,
      AuditResult result,
      Map<String, Object> after) {
    if (dispatcher != null) {
      dispatcher.submit(event, key, actor, target, result, after);
    }
  }
}
