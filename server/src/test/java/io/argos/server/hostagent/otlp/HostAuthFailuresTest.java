/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.audit.AgentAuditEvents;
import io.argos.server.collector.CollectorMetrics;
import io.argos.server.hostagent.HostAgentAudit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The OTLP intake's authentication failures (ADR-0011 C-339 (1)): a known token that no longer
 * authenticates counts on the token (an hourly audit record), never on the address; unknown tokens
 * count on the address in a limiter of the OTLP service alone.
 */
@Tag("req:C-339")
@Tag("req:SEC-142")
class HostAuthFailuresTest {

  /** A clock the test moves. */
  static final class StepClock extends Clock {
    Instant now = Instant.parse("2026-12-14T00:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** Records the address audit events. */
  static final class Events implements AgentAuditEvents {
    final List<String> failed = new ArrayList<>();
    final List<String> blocked = new ArrayList<>();

    @Override
    public void authFailed(String ip, String tokenPrefix, String reason) {
      failed.add(ip + " " + reason);
    }

    @Override
    public void authBlocked(String ip, long blockMinutes) {
      blocked.add(ip);
    }
  }

  @Test
  @DisplayName(
      "T-SV-702: 100 failures of a revoked or expired host token from one address never block"
          + " it; 20 unknown-token failures within a minute block it on the OTLP limiter, which"
          + " is not the Java agent collector's; the block ends after its minutes")
  void knownTokensNeverBlockTheAddress() {
    StepClock clock = new StepClock();
    Events events = new Events();
    HostAgentAudit audit = new HostAgentAudit(null, clock);
    HostAuthFailures failures =
        new HostAuthFailures(
            20,
            Duration.ofMinutes(10),
            clock,
            new CollectorMetrics(new SimpleMeterRegistry()),
            audit,
            () -> events);
    UUID revoked = UUID.randomUUID();
    for (int i = 0; i < 100; i++) {
      failures.tokenFailure(revoked, "argos_h_AbCdEfGh", "10.0.0.7", "host_token_revoked");
    }
    assertThat(failures.isBlocked("10.0.0.7")).isFalse();
    assertThat(events.failed).isEmpty();
    for (int i = 0; i < 19; i++) {
      failures.addressFailure("10.0.0.7", "argos_h_********", "host_token_unknown");
    }
    assertThat(failures.isBlocked("10.0.0.7")).isFalse();
    failures.addressFailure("10.0.0.7", "argos_h_********", "host_token_unknown");
    assertThat(failures.isBlocked("10.0.0.7")).isTrue();
    assertThat(failures.isBlocked("10.0.0.8")).isFalse();
    assertThat(events.failed).hasSize(20).allMatch(e -> e.endsWith("host_token_unknown"));
    assertThat(events.blocked).containsExactly("10.0.0.7");
    // a known token's failure during the block still does not extend or add anything
    failures.tokenFailure(revoked, "argos_h_AbCdEfGh", "10.0.0.8", "host_token_revoked");
    assertThat(failures.isBlocked("10.0.0.8")).isFalse();
    clock.now = clock.now.plus(Duration.ofMinutes(10)).plusSeconds(1);
    assertThat(failures.isBlocked("10.0.0.7")).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-703: the intake's audit records are at most one an hour per token (AGENT_AUTH_FAILED)"
          + " and per host and presenting token (HOST_AGENT_BINDING_REFUSED)")
  void hourlyAudit() {
    StepClock clock = new StepClock();
    HostAgentAudit audit = new HostAgentAudit(null, clock);
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    assertThat(audit.tokenRefused(a, "argos_h_aaaaaaaa", "10.0.0.1", "host_token_revoked"))
        .isTrue();
    assertThat(audit.tokenRefused(a, "argos_h_aaaaaaaa", "10.0.0.2", "host_token_revoked"))
        .isFalse();
    assertThat(audit.tokenRefused(b, "argos_h_bbbbbbbb", "10.0.0.1", "host_token_expired"))
        .isTrue();
    assertThat(audit.bindingRefused("web-1", "argos_h_bbbbbbbb", b, a, "10.0.0.1")).isTrue();
    assertThat(audit.bindingRefused("web-1", "argos_h_bbbbbbbb", b, a, "10.0.0.1")).isFalse();
    assertThat(audit.bindingRefused("web-2", "argos_h_bbbbbbbb", b, a, "10.0.0.1")).isTrue();
    clock.now = clock.now.plus(Duration.ofMinutes(59));
    assertThat(audit.tokenRefused(a, "argos_h_aaaaaaaa", "10.0.0.1", "host_token_revoked"))
        .isFalse();
    clock.now = clock.now.plus(Duration.ofMinutes(1));
    assertThat(audit.tokenRefused(a, "argos_h_aaaaaaaa", "10.0.0.1", "host_token_revoked"))
        .isTrue();
    assertThat(audit.bindingRefused("web-1", "argos_h_bbbbbbbb", b, a, "10.0.0.1")).isTrue();
  }
}
