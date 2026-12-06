/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.incident.IncidentNotifier.Plan;
import io.argos.server.incident.IncidentNotifier.Reason;
import io.argos.server.incident.IncidentRules.Severity;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.TeamRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.AppRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-094a the targets and the text of incident notifications (ADR-0010 C-285 (8), C-284 (5)): the
 * picked channels then the channels of the teams owning a linked application (by application or
 * group), each channel once, team minimum severity and resolved notices respected, member e-mail
 * per team; the message holds incident fields only (SEC-39).
 */
@Tag("req:SEC-39")
@Tag("req:SEC-96")
class IncidentNotifierTest {

  private static final Instant START = Instant.parse("2026-12-06T01:00:00Z");
  private static final UUID PICKED = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
  private static final UUID OPS = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");
  private static final UUID PAY = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000003");

  private static IncidentRow incident(String severity, String status, List<UUID> channels) {
    return new IncidentRow(
        UUID.randomUUID(),
        7,
        "Checkout down",
        severity,
        status,
        null,
        null,
        null,
        null,
        "manual",
        null,
        START,
        null,
        "resolved".equals(status) ? START.plusSeconds(600) : null,
        "Payments fail",
        null,
        null,
        START,
        START,
        null,
        List.of(3, 4),
        channels,
        0,
        0,
        null,
        null,
        null);
  }

  private static TeamRow team(
      String name,
      String minSeverity,
      boolean resolved,
      boolean memberEmail,
      List<UUID> channels,
      Set<Integer> apps,
      Set<String> groups) {
    return new TeamRow(
        UUID.nameUUIDFromBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        name,
        memberEmail,
        minSeverity,
        resolved,
        channels,
        List.of(UUID.randomUUID()),
        apps,
        groups);
  }

  private static final Map<Integer, AppRef> APPS =
      Map.of(
          3,
          new AppRef(3, "shop", "prod", null, false),
          4,
          new AppRef(4, "pay", "prod", "payments", false));

  @Test
  @DisplayName(
      "T-SV-094a picked channels first, then each owning team's channels once; teams of other"
          + " applications get nothing; member e-mail per team")
  void plan() {
    List<TeamRow> teams =
        List.of(
            team("ops", "warn", true, false, List.of(OPS, PICKED), Set.of(3), Set.of()),
            team("payments", "warn", true, true, List.of(PAY, OPS), Set.of(), Set.of("payments")),
            team("other", "warn", true, true, List.of(UUID.randomUUID()), Set.of(99), Set.of()));
    Plan p =
        IncidentNotifier.plan(
            incident("SEV3", "active", List.of(PICKED)),
            Reason.DECLARED,
            teams,
            APPS,
            Severity.SEV3);
    assertThat(p.channelIds()).containsExactly(PICKED, OPS, PAY);
    assertThat(p.channelTeams()).containsOnlyKeys(OPS, PAY);
    assertThat(p.members()).hasSize(1);
    assertThat(p.members().get(0).appId()).as("the group's application").isEqualTo(4);
  }

  @Test
  @DisplayName(
      "T-SV-094b a team with minimum severity critical gets SEV1 and SEV2 only; a team without"
          + " resolved notices does not get the resolution")
  void teamSettings() {
    List<TeamRow> teams =
        List.of(
            team("critical-only", "critical", true, false, List.of(OPS), Set.of(3), Set.of()),
            team("no-resolved", "warn", false, false, List.of(PAY), Set.of(4), Set.of()));
    assertThat(
            IncidentNotifier.plan(
                    incident("SEV3", "active", List.of()),
                    Reason.DECLARED,
                    teams,
                    APPS,
                    Severity.SEV3)
                .channelIds())
        .containsExactly(PAY);
    assertThat(
            IncidentNotifier.plan(
                    incident("SEV1", "active", List.of()),
                    Reason.SEVERITY,
                    teams,
                    APPS,
                    Severity.SEV1)
                .channelIds())
        .containsExactly(OPS, PAY);
    assertThat(
            IncidentNotifier.plan(
                    incident("SEV2", "resolved", List.of()),
                    Reason.STATUS,
                    teams,
                    APPS,
                    Severity.SEV2)
                .channelIds())
        .containsExactly(OPS);
    assertThat(
            IncidentNotifier.plan(
                    incident("SEV2", "stable", List.of()),
                    Reason.STATUS,
                    teams,
                    APPS,
                    Severity.SEV2)
                .channelIds())
        .containsExactly(OPS, PAY);
  }

  @Test
  @DisplayName(
      "T-SV-094c titles name the incident and the change; the body holds incident fields only")
  void text() {
    IncidentRow active = incident("SEV2", "active", List.of());
    assertThat(IncidentNotifier.title(active, Reason.DECLARED, null))
        .isEqualTo("[INC-7] SEV2 declared: Checkout down");
    assertThat(IncidentNotifier.title(active, Reason.SEVERITY, "SEV3"))
        .isEqualTo("[INC-7] Severity SEV2 (was SEV3): Checkout down");
    assertThat(
            IncidentNotifier.title(incident("SEV2", "stable", List.of()), Reason.STATUS, "active"))
        .isEqualTo("[INC-7] Stable (mitigated): Checkout down");
    assertThat(
            IncidentNotifier.title(
                incident("SEV2", "resolved", List.of()), Reason.STATUS, "active"))
        .isEqualTo("[INC-7] Resolved: Checkout down");
    assertThat(IncidentNotifier.title(active, Reason.STATUS, "resolved"))
        .isEqualTo("[INC-7] Reopened: Checkout down");
    String body =
        IncidentNotifier.body(
            active,
            List.copyOf(APPS.values()).stream().sorted((a, b) -> a.id() - b.id()).toList(),
            ZoneId.of("UTC"),
            "https://argos.example.test/incidents/x");
    assertThat(body)
        .contains("INC-7 Checkout down")
        .contains("Severity: SEV2 (major function down)")
        .contains("Status: active")
        .contains("Commander: unassigned")
        .contains("Applications: shop (prod), pay (prod)")
        .contains("Started: 2026-12-06 01:00 +00:00")
        .contains("Impact: Payments fail")
        .contains("https://argos.example.test/incidents/x");
  }
}
