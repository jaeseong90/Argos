/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.audit.AgentAuditEvents;
import io.argos.server.collector.CollectorMetrics;
import io.argos.server.collector.auth.IpAuthFailureLimiter;
import io.argos.server.hostagent.HostAgentAudit;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Authentication failures of the host agent's OTLP intake (ADR-0011 C-339 (1)), kept apart from the
 * Java agent collector's address limiter so that rotating or revoking a host token never blocks the
 * Java agents behind the same address:
 *
 * <ul>
 *   <li>A missing, malformed, unknown or wrong-kind token counts against the client address in an
 *       OTLP-only {@link IpAuthFailureLimiter} (same thresholds as the collector's, {@code
 *       argos.collector.auth-fail.*}). A blocked address is refused on the OTLP service only, with
 *       {@code RESOURCE_EXHAUSTED} {@code auth_blocked}; the Java agent service keeps its own
 *       limiter and is never told.
 *   <li>A known token that no longer authenticates (revoked, expired) counts against that token:
 *       {@code argos_collector_rejected_total{reason}} and at most one {@code AGENT_AUTH_FAILED}
 *       record an hour per token ({@link HostAgentAudit#tokenRefused}). No address is blocked: a
 *       host that keeps reporting with a revoked token after a rotation is a configuration left
 *       behind, not a guess.
 * </ul>
 *
 * As the first interceptor of the OTLP service it also puts the caller's address and TLS state into
 * the context ({@code CollectorCalls.PEER}, {@code PLAINTEXT}).
 */
public final class HostAuthFailures implements ServerInterceptor {

  private final IpAuthFailureLimiter addresses;
  private final HostAgentAudit audit;
  private final Supplier<AgentAuditEvents> addressEvents;
  private volatile boolean wired;

  /**
   * @param failuresPerMinute failures of unknown tokens within a minute that block an address
   * @param block how long an address stays blocked
   * @param audit the hourly audit of known tokens
   * @param addressEvents the audit of the address failures ({@code AGENT_AUTH_FAILED}, {@code
   *     AGENT_AUTH_BLOCKED}), looked up at the first failure (the audit beans start after the
   *     collector's); null or {@link AgentAuditEvents#NONE} records nothing
   */
  public HostAuthFailures(
      int failuresPerMinute,
      Duration block,
      Clock clock,
      CollectorMetrics metrics,
      HostAgentAudit audit,
      Supplier<AgentAuditEvents> addressEvents) {
    this.addresses = new IpAuthFailureLimiter(failuresPerMinute, block, clock, metrics);
    this.audit = Objects.requireNonNull(audit, "audit");
    this.addressEvents = Objects.requireNonNull(addressEvents, "addressEvents");
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    return addresses.interceptCall(call, headers, next);
  }

  /** A missing, malformed, unknown or wrong-kind token from {@code peer}: counts on the address. */
  void addressFailure(String peer, String prefix, String reason) {
    if (!wired) {
      AgentAuditEvents events = addressEvents.get();
      addresses.auditEvents(events == null ? AgentAuditEvents.NONE : events);
      wired = true;
    }
    addresses.recordFailure(peer, prefix, reason);
  }

  /** A known token that no longer authenticates: counts on the token, never on the address. */
  void tokenFailure(UUID tokenId, String prefix, String peer, String reason) {
    audit.tokenRefused(tokenId, prefix, peer, reason);
  }

  /** Whether {@code peer} is blocked on the OTLP service now. */
  public boolean isBlocked(String peer) {
    return addresses.isBlocked(peer);
  }
}
