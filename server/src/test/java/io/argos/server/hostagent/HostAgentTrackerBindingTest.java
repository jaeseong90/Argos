/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.hostagent.HostAgentTracker.Admission;
import io.argos.server.storage.postgres.hostagent.HostAgentRepository;
import io.argos.server.storage.postgres.hostagent.HostAgentRepository.HostAgentRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.util.unit.DataSize;

/**
 * Host bindings and the per-token host limits of the host tracker (ADR-0011 C-339 (2), (3), C-341
 * (1)), without PostgreSQL: the repository is a mock, writes go through {@link
 * HostAgentTracker#flush}.
 */
@Tag("req:C-339")
@Tag("req:SEC-142")
class HostAgentTrackerBindingTest {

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

  private static final UUID A = UUID.fromString("00000000-0000-4000-8000-00000000000a");
  private static final UUID B = UUID.fromString("00000000-0000-4000-8000-00000000000b");

  private StepClock clock;
  private HostAgentRepository repository;
  private AuditService audit;
  private List<String> bound;
  private HostAgentTracker tracker;

  @BeforeEach
  void setUp() {
    clock = new StepClock();
    repository = mock(HostAgentRepository.class);
    when(repository.all()).thenReturn(List.of());
    audit = mock(AuditService.class);
    bound = new ArrayList<>();
    tracker =
        new HostAgentTracker(
            repository,
            mock(EntityCatalog.class),
            null,
            audit,
            (entityId, tokenId) -> bound.add(entityId + " " + tokenId),
            new ArgosProperties.HostAgent(
                20_000,
                3,
                5,
                500,
                20_000,
                DataSize.ofMegabytes(20),
                5_000,
                DataSize.ofMegabytes(5),
                1_000),
            clock);
  }

  /** The intake's sequence for one host: claim, admit, reported. */
  private Admission report(long entityId, String host, UUID token) {
    Admission claim = tracker.claim(host, token);
    if (claim != Admission.ACCEPTED) {
      return claim;
    }
    Admission admission = tracker.admit(entityId, host, token);
    if (admission == Admission.ACCEPTED) {
      tracker.reported(entityId, host, "0.166.0", "Rocky Linux 9.4", Set.of(), null);
    }
    return admission;
  }

  @Test
  @DisplayName(
      "T-SV-706: the first token binds the host; another token is refused"
          + " (host_bound_to_other_token); a retired host comes back only through its token;"
          + " the binding and the token's teams are written by the writer, not the caller")
  void bindsToTheFirstToken() {
    assertThat(report(1, "web-1", A)).isEqualTo(Admission.ACCEPTED);
    verify(repository, never()).save(anyList());
    assertThat(tracker.boundToken("web-1")).contains(A);
    assertThat(report(1, "web-1", B)).isEqualTo(Admission.BOUND_TO_OTHER_TOKEN);
    assertThat(Admission.BOUND_TO_OTHER_TOKEN.reason()).isEqualTo("host_bound_to_other_token");
    // the entity resolved by another name (an alias) is still bound to A
    assertThat(tracker.admit(1, "web-1-alias", B)).isEqualTo(Admission.BOUND_TO_OTHER_TOKEN);
    tracker.flush();
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<HostAgentRow>> rows = ArgumentCaptor.forClass(List.class);
    verify(repository, atLeastOnce()).save(rows.capture());
    HostAgentRow row = rows.getValue().get(0);
    assertThat(row.tokenId()).isEqualTo(A);
    assertThat(row.boundAt()).isEqualTo(clock.now);
    assertThat(bound).containsExactly("1 " + A);

    Actor admin = new Actor(Actor.Type.USER, UUID.randomUUID().toString(), "admin", null, null);
    tracker.state(admin, 1, true);
    assertThat(report(1, "web-1", B)).isEqualTo(Admission.BOUND_TO_OTHER_TOKEN);
    assertThat(tracker.find(1).orElseThrow().state()).isEqualTo("retired");
    assertThat(report(1, "web-1", A)).isEqualTo(Admission.ACCEPTED);
    assertThat(tracker.find(1).orElseThrow().state()).isEqualTo("active");
    tracker.flush();
    assertThat(bound).containsExactly("1 " + A);
  }

  @Test
  @DisplayName(
      "T-SV-709: rebind without a token unbinds (the next token binds and gives its teams);"
          + " with a token binds at once; both audited HOST_AGENT_REBOUND and stored at once")
  void rebind() {
    report(1, "web-1", A);
    tracker.flush();
    Actor admin = new Actor(Actor.Type.USER, UUID.randomUUID().toString(), "admin", null, null);
    assertThat(tracker.rebind(admin, 1, null, t -> "argos_h_x").orElseThrow().tokenId()).isNull();
    verify(repository).bind(1, null, null);
    assertThat(report(1, "web-1", B)).isEqualTo(Admission.ACCEPTED);
    assertThat(tracker.boundToken("web-1")).contains(B);
    assertThat(report(1, "web-1", A)).isEqualTo(Admission.BOUND_TO_OTHER_TOKEN);
    tracker.flush();
    assertThat(bound).containsExactly("1 " + A, "1 " + B);
    assertThat(tracker.rebind(admin, 1, A, t -> "argos_h_x").orElseThrow().tokenId()).isEqualTo(A);
    verify(repository).bind(eq(1L), eq(A), any());
    tracker.flush();
    assertThat(bound).containsExactly("1 " + A, "1 " + B, "1 " + A);
    verify(audit, atLeastOnce())
        .record(eq(AuditEvent.HOST_AGENT_REBOUND), any(), any(), any(), any(), any());
    assertThat(tracker.rebind(admin, 99, null, t -> "x")).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-707: a token adds at most new-hosts-per-minute new hosts a minute and keeps at most"
          + " max-hosts-per-token active hosts; a retired host frees its place, reactivating or"
          + " rebinding takes one")
  void tokenLimits() {
    assertThat(report(1, "h1", A)).isEqualTo(Admission.ACCEPTED);
    assertThat(report(2, "h2", A)).isEqualTo(Admission.ACCEPTED);
    assertThat(report(3, "h3", A)).isEqualTo(Admission.ACCEPTED);
    assertThat(report(4, "h4", A)).isEqualTo(Admission.NEW_HOSTS);
    assertThat(Admission.NEW_HOSTS.reason()).isEqualTo("host_new_hosts");
    // another token has its own minute
    assertThat(report(10, "b1", B)).isEqualTo(Admission.ACCEPTED);
    // known hosts report on
    assertThat(report(1, "h1", A)).isEqualTo(Admission.ACCEPTED);
    clock.now = clock.now.plus(Duration.ofSeconds(61));
    assertThat(report(4, "h4", A)).isEqualTo(Admission.ACCEPTED);
    assertThat(report(5, "h5", A)).isEqualTo(Admission.ACCEPTED);
    assertThat(report(6, "h6", A)).isEqualTo(Admission.TOKEN_HOSTS);
    assertThat(Admission.TOKEN_HOSTS.reason()).isEqualTo("host_token_hosts");
    assertThat(tracker.activeHosts(A)).isEqualTo(5);
    Actor admin = new Actor(Actor.Type.USER, UUID.randomUUID().toString(), "admin", null, null);
    tracker.state(admin, 5, true);
    assertThat(report(6, "h6", A)).isEqualTo(Admission.ACCEPTED);
    // the retired host cannot come back while the token is full
    assertThat(report(5, "h5", A)).isEqualTo(Admission.TOKEN_HOSTS);
    // nor can another token's host be rebound into it
    tracker.rebind(admin, 10, null, t -> "x");
    assertThat(report(10, "b1", A)).isEqualTo(Admission.TOKEN_HOSTS);
    assertThat(tracker.list()).hasSize(7);
  }

  @Test
  @DisplayName(
      "T-SV-715: a failed write keeps the hosts for the next flush; the listener is told only"
          + " after the binding is stored")
  void failedWriteRetries() {
    org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("x"))
        .doNothing()
        .when(repository)
        .save(anyList());
    report(1, "web-1", A);
    tracker.flush();
    assertThat(bound).isEmpty();
    tracker.flush();
    assertThat(bound).containsExactly("1 " + A);
    assertThat(tracker.find(1).orElseThrow().nginx()).isEqualTo(Map.of());
  }
}
