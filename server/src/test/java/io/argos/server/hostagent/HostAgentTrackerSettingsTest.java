/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.hostagent.HostAgentTracker.Admission;
import io.argos.server.hostagent.HostAgentTracker.ReportedSettings;
import io.argos.server.storage.postgres.hostagent.HostAgentRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/**
 * The settings markers of the host agent's exports in the host tracker (ADR-0011 C-342: {@code
 * argos.settings.version}, {@code argos.settings.mode}), handed to the listener that stores them in
 * {@code host_agent_sync.reported_*}.
 */
@Tag("req:C-342")
class HostAgentTrackerSettingsTest {

  private static final UUID TOKEN = UUID.fromString("00000000-0000-4000-8000-00000000000a");

  @Test
  @DisplayName(
      "T-SV-815: the markers of an accepted report reach the listener on the writer's flush, once"
          + " per change (a new version, mode or host name) and once per host after a start;"
          + " unknown hosts are ignored; a failed store is retried at the next flush")
  void markers() {
    HostAgentTrackerBindingTest.StepClock clock = new HostAgentTrackerBindingTest.StepClock();
    HostAgentRepository repository = mock(HostAgentRepository.class);
    when(repository.all()).thenReturn(List.of());
    List<List<ReportedSettings>> calls = new ArrayList<>();
    AtomicBoolean fail = new AtomicBoolean();
    HostAgentTracker tracker =
        new HostAgentTracker(
            repository,
            mock(EntityCatalog.class),
            null,
            mock(AuditService.class),
            (entityId, tokenId) -> {},
            rows -> {
              if (fail.get()) {
                throw new IllegalStateException("PostgreSQL is down");
              }
              calls.add(List.copyOf(rows));
            },
            new ArgosProperties.HostAgent(
                20_000,
                60,
                1_000,
                500,
                20_000,
                DataSize.ofMegabytes(20),
                5_000,
                DataSize.ofMegabytes(5),
                1_000),
            clock);
    assertThat(tracker.claim("web-1", TOKEN)).isEqualTo(Admission.ACCEPTED);
    assertThat(tracker.admit(1, "web-1", TOKEN)).isEqualTo(Admission.ACCEPTED);
    tracker.reported(1, "web-1", "0.166.0", "Rocky Linux 9.4", Set.of(), null);

    // an unknown host is ignored
    tracker.settingsReported(99, "ghost", 1, "remote");
    tracker.settingsReported(1, "web-1", 3, "remote");
    assertThat(calls).as("never on the intake thread").isEmpty();
    tracker.flush();
    assertThat(calls).hasSize(1);
    assertThat(calls.get(0))
        .containsExactly(new ReportedSettings(1, "web-1", 3, "remote", clock.now));
    assertThat(tracker.reportedSettings(1)).map(ReportedSettings::version).contains(3);
    assertThat(tracker.reportedSettings(99)).isEmpty();

    // the same markers again: nothing to store
    tracker.settingsReported(1, "web-1", 3, "remote");
    tracker.flush();
    assertThat(calls).hasSize(1);

    // a change, stored with the time it was first seen; a failure is retried
    clock.now = clock.now.plusSeconds(60);
    tracker.settingsReported(1, "web-1", 0, "local");
    fail.set(true);
    tracker.flush();
    assertThat(calls).hasSize(1);
    fail.set(false);
    clock.now = clock.now.plusSeconds(60);
    tracker.flush();
    assertThat(calls).hasSize(2);
    assertThat(calls.get(1))
        .containsExactly(new ReportedSettings(1, "web-1", 0, "local", clock.now.minusSeconds(60)));
  }
}
