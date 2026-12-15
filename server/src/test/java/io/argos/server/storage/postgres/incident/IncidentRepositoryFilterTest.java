/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.incident;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.storage.postgres.incident.IncidentRepository.Filter;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The visibility part of an incident filter that the statistics and the shell count use (ADR-0011
 * C-337): it keeps the teams that make incidents without an application visible, so a team member
 * of listed applications counts the incidents the list shows.
 */
class IncidentRepositoryFilterTest {

  @Test
  @DisplayName(
      "T-SV-603 the statistics and the shell count keep the caller's applications, the appless"
          + " flag and the teams of incidents without an application, and drop the list's"
          + " statuses, severity, application, dates and event")
  void visibilityOnlyKeepsTeams() {
    UUID team = UUID.randomUUID();
    Filter f =
        new Filter(
            Set.of(3),
            false,
            Set.of("active"),
            "SEV2",
            3,
            Instant.parse("2026-12-14T00:00:00Z"),
            Instant.parse("2026-12-14T01:00:00Z"),
            UUID.randomUUID(),
            Set.of(team));

    Filter v = IncidentRepository.visibilityOnly(f);

    assertThat(v.onlyApps()).containsExactly(3);
    assertThat(v.includeAppless()).isFalse();
    assertThat(v.applessTeams()).containsExactly(team);
    assertThat(v.statuses()).isEmpty();
    assertThat(v.severity()).isNull();
    assertThat(v.appId()).isNull();
    assertThat(v.startedFrom()).isNull();
    assertThat(v.startedTo()).isNull();
    assertThat(v.eventId()).isNull();
  }
}
