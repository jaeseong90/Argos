/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.auth.Sensitive;
import io.argos.server.collector.CollectorCalls;
import io.argos.server.collector.CollectorMetrics;
import io.argos.server.collector.api.TokenHash;
import io.argos.server.collector.api.TokenStoreUnavailableException;
import io.argos.server.hostagent.HostTokenService;
import io.argos.server.hostagent.HostTokens;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.StoredHostToken;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authentication of the OTLP metrics intake (docs/27 section 3.3.2, SEC-142, ADR-0011 C-336): every
 * call needs {@code authorization: Bearer argos_h_...}, a host token that is neither revoked nor
 * expired. A missing or malformed header, an agent token ({@code argos_...}, refused by its shape:
 * a host token is never an agent token), an unknown, revoked or expired host token is refused with
 * {@code UNAUTHENTICATED} before the request is read and counted as {@code
 * argos_collector_rejected_total{reason="host_token_*"}}. Failures are kept apart from the Java
 * agent collector's ({@link HostAuthFailures}, ADR-0011 C-339 (1)): a missing, malformed, unknown
 * or wrong-kind token counts against the address in the OTLP-only limiter (which runs first and
 * blocks the address on this service only after repeated failures); a revoked or expired token
 * counts against that token (an hourly audit record) and never blocks the address. A PostgreSQL
 * failure gives {@code UNAVAILABLE} (the collector retries).
 *
 * <p>The token exists only in locals of {@link #authenticate}; logs name the display prefix.
 */
public final class HostTokenAuthInterceptor implements ServerInterceptor {

  private static final Logger LOG = LoggerFactory.getLogger(HostTokenAuthInterceptor.class);

  /** The authenticated host token of the call. */
  public static final Context.Key<StoredHostToken> TOKEN = Context.key("argos-host-token");

  /** Reason of a missing or malformed header. */
  public static final String MISSING = "host_token_missing";

  /** Reason of an agent (application) token on the host intake. */
  public static final String WRONG_KIND = "host_token_wrong_kind";

  /** Reason of an unknown host token. */
  public static final String UNKNOWN = "host_token_unknown";

  /** Reason of a revoked host token. */
  public static final String REVOKED = "host_token_revoked";

  /** Reason of an expired host token. */
  public static final String EXPIRED = "host_token_expired";

  /** Reason of an unreadable token store. */
  public static final String UNAVAILABLE = "host_token_store_unavailable";

  private static final long LOG_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final HostTokenService tokens;
  private final HostAuthFailures failures;
  private final CollectorMetrics metrics;
  private final Clock clock;
  private final Map<String, Long> lastLog = new ConcurrentHashMap<>();

  public HostTokenAuthInterceptor(
      HostTokenService tokens, HostAuthFailures failures, CollectorMetrics metrics, Clock clock) {
    this.tokens = Objects.requireNonNull(tokens, "tokens");
    this.failures = Objects.requireNonNull(failures, "failures");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * The outcome of a check.
   *
   * @param token the accepted token, or null
   * @param reason the refusal reason, or null when accepted
   * @param prefix the display prefix of what was presented
   * @param known the presented token when it exists but no longer authenticates (revoked, expired),
   *     else null
   */
  record Outcome(
      @Nullable StoredHostToken token,
      @Nullable String reason,
      String prefix,
      @Nullable UUID known) {

    Outcome(@Nullable StoredHostToken token, @Nullable String reason, String prefix) {
      this(token, reason, prefix, null);
    }
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    Outcome outcome = authenticate(headers.get(CollectorCalls.AUTHORIZATION));
    if (outcome.token() != null) {
      tokens.used(outcome.token());
      Context context = Context.current().withValue(TOKEN, outcome.token());
      return Contexts.interceptCall(context, call, headers, next);
    }
    String reason = Objects.requireNonNull(outcome.reason());
    String peer = Objects.requireNonNullElse(CollectorCalls.PEER.get(), "unknown");
    metrics.rejected(reason);
    log(reason, outcome.prefix(), peer);
    if (UNAVAILABLE.equals(reason)) {
      return CollectorCalls.reject(
          call,
          Status.UNAVAILABLE.withDescription("The host token store is unavailable; retry"),
          CollectorCalls.trailers(reason, 30_000));
    }
    if (outcome.known() != null) {
      failures.tokenFailure(outcome.known(), outcome.prefix(), peer, reason);
    } else {
      failures.addressFailure(peer, outcome.prefix(), reason);
    }
    return CollectorCalls.reject(
        call,
        Status.UNAUTHENTICATED.withDescription("Host token rejected"),
        CollectorCalls.trailers(reason, 0));
  }

  /** The check of an {@code authorization} header value; never logs. */
  Outcome authenticate(@Sensitive @Nullable String authorization) {
    String token = bearer(authorization);
    if (token == null) {
      return new Outcome(null, MISSING, HostTokens.MASKED);
    }
    if (TokenHash.isWellFormed(token)) {
      return new Outcome(null, WRONG_KIND, TokenHash.displayPrefix(token));
    }
    if (!HostTokens.isWellFormed(token)) {
      return new Outcome(null, UNKNOWN, HostTokens.MASKED);
    }
    String prefix = HostTokens.displayPrefix(token);
    Optional<StoredHostToken> row;
    try {
      row = tokens.find(HostTokens.hash(token));
    } catch (TokenStoreUnavailableException e) {
      return new Outcome(null, UNAVAILABLE, prefix);
    }
    if (row.isEmpty()) {
      return new Outcome(null, UNKNOWN, prefix);
    }
    StoredHostToken t = row.get();
    if (t.revokedAt() != null) {
      return new Outcome(null, REVOKED, prefix, t.id());
    }
    if (!t.authenticates(clock.instant())) {
      return new Outcome(null, EXPIRED, prefix, t.id());
    }
    return new Outcome(t, null, prefix);
  }

  /** The token of {@code Bearer <token>} (scheme case-insensitive), or null. */
  static @Nullable String bearer(@Sensitive @Nullable String authorization) {
    if (authorization == null) {
      return null;
    }
    String value = authorization.strip();
    if (value.length() < 7 || !value.substring(0, 7).toLowerCase(Locale.ROOT).equals("bearer ")) {
      return null;
    }
    String token = value.substring(7).strip();
    return token.isEmpty() ? null : token;
  }

  /** At most one INFO line per reason a minute. */
  private void log(String reason, String prefix, String peer) {
    long now = System.nanoTime();
    boolean[] due = {false};
    lastLog.compute(
        reason,
        (k, last) -> {
          if (last == null || now - last >= LOG_INTERVAL_NANOS) {
            due[0] = true;
            return now;
          }
          return last;
        });
    if (due[0]) {
      LOG.info("Host agent call refused ({}), token {}, from {}", reason, prefix, peer);
    }
  }
}
