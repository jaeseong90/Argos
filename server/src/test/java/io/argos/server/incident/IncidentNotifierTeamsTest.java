/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.incident.IncidentNotifier.Plan;
import io.argos.server.incident.IncidentNotifier.Reason;
import io.argos.server.incident.IncidentRules.Severity;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.TeamRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The targets of the notifications of an incident without an application (ADR-0011 C-337, docs/27
 * section 3.4.3): the incident's teams are notified with their notification settings like the teams
 * owning a linked application (C-284 (5)); their members' e-mails are checked through the team, not
 * an application.
 */
@Tag("req:C-337")
@Tag("req:SEC-144")
class IncidentNotifierTeamsTest {

  private static final Instant START = Instant.parse("2026-12-13T01:00:00Z");
  private static final UUID PICKED = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000001");
  private static final UUID PLATFORM = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");
  private static final UUID OTHER = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000003");

  private static TeamRow team(
      String name, String minSeverity, boolean resolved, List<UUID> channels) {
    return new TeamRow(
        UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)),
        name,
        true,
        minSeverity,
        resolved,
        channels,
        List.of(UUID.randomUUID()),
        Set.of(),
        Set.of());
  }

  private static IncidentRow appless(String severity, String status, List<UUID> teamIds) {
    return new IncidentRow(
        UUID.randomUUID(),
        9,
        "EC2 status check failed: host=web-1",
        severity,
        status,
        null,
        null,
        null,
        null,
        "auto",
        null,
        START,
        null,
        "resolved".equals(status) ? START.plusSeconds(600) : null,
        null,
        null,
        null,
        START,
        START,
        null,
        List.of(),
        List.of(PICKED),
        1,
        0,
        null,
        null,
        null,
        teamIds);
  }

  @Test
  @DisplayName(
      "T-SV-604 an incident without an application notifies its picked channels, then the"
          + " channels of its teams and their members (no application to check), with the teams'"
          + " minimum severity and resolved settings; other teams get nothing")
  void incidentTeams() {
    TeamRow platform = team("platform", "warn", false, List.of(PLATFORM, PICKED));
    TeamRow criticalOnly = team("db", "critical", true, List.of(OTHER));
    TeamRow unrelated = team("unrelated", "warn", true, List.of(UUID.randomUUID()));
    List<TeamRow> teams = List.of(platform, criticalOnly, unrelated);
    List<UUID> incidentTeams = List.of(platform.id(), criticalOnly.id());

    Plan declared =
        IncidentNotifier.plan(
            appless("SEV2", "active", incidentTeams),
            Reason.DECLARED,
            teams,
            Map.of(),
            Severity.SEV2);
    assertThat(declared.channelIds()).containsExactly(PICKED, PLATFORM, OTHER);
    assertThat(declared.channelTeams()).containsEntry(PLATFORM, platform.id());
    assertThat(declared.members()).hasSize(2);
    assertThat(declared.members()).allSatisfy(m -> assertThat(m.appId()).isNull());

    Plan minor =
        IncidentNotifier.plan(
            appless("SEV3", "active", incidentTeams),
            Reason.SEVERITY,
            teams,
            Map.of(),
            Severity.SEV3);
    assertThat(minor.channelIds())
        .as("critical-only team skips SEV3")
        .containsExactly(PICKED, PLATFORM);

    Plan resolved =
        IncidentNotifier.plan(
            appless("SEV2", "resolved", incidentTeams),
            Reason.STATUS,
            teams,
            Map.of(),
            Severity.SEV2);
    assertThat(resolved.channelIds())
        .as("a team without resolved notices skips the resolution")
        .containsExactly(PICKED, OTHER);
  }
}
