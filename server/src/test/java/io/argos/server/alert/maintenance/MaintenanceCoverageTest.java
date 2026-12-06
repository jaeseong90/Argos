/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.maintenance.MaintenanceCoverage.Unit;
import io.argos.server.alert.maintenance.MaintenanceWindow.Scope;
import io.argos.server.alert.routing.Audience;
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
 * Which window covers an alert (ADR-0010 C-285 (2)): applications, groups and teams resolved at the
 * time, the narrowing lists, all_apps and the server's own rules.
 */
@Tag("req:F-S26")
class MaintenanceCoverageTest {

  private static final UUID RULE = UUID.randomUUID();
  private static final UUID TEAM = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-07T01:00:00Z");

  private static MaintenanceWindow window(Scope scope) {
    return new MaintenanceWindow(
        UUID.randomUUID(),
        "w",
        null,
        MaintenanceWindow.Origin.MAINTENANCE,
        scope,
        MaintenanceWindow.Schedule.once(NOW.minusSeconds(60), NOW.plusSeconds(60)),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        1);
  }

  private static Audience audience() {
    return new Audience(
        Map.of(
            TEAM,
            new Audience.Team(
                TEAM,
                "payments",
                Set.of(3),
                Set.of("checkout"),
                List.of(),
                List.of(),
                false,
                null,
                true)),
        List.of());
  }

  private static boolean covers(Scope scope, Unit u) {
    return MaintenanceCoverage.of(List.of(window(scope)), NOW, ZoneId.of("UTC"), audience())
            .covering(u)
        != null;
  }

  private static Scope scope(
      boolean all,
      List<Integer> apps,
      List<String> groups,
      List<UUID> teams,
      List<String> envs,
      List<Integer> instances,
      List<UUID> rules) {
    return new Scope(all, apps, groups, teams, envs, instances, rules);
  }

  @Test
  @DisplayName(
      "T-SV-080e scope: an application, an application of a group, a service of a team (its"
          + " applications and groups); other applications are not covered")
  void applicationScope() {
    Unit app1 = new Unit(RULE, 1, null, "prod", null);
    Unit retail = new Unit(RULE, 9, "retail", "prod", null);
    Unit teamApp = new Unit(RULE, 3, null, "prod", null);
    Unit teamGroup = new Unit(RULE, 11, "checkout", "prod", null);
    assertThat(
            covers(
                scope(false, List.of(1), List.of(), List.of(), List.of(), List.of(), List.of()),
                app1))
        .isTrue();
    assertThat(
            covers(
                scope(false, List.of(2), List.of(), List.of(), List.of(), List.of(), List.of()),
                app1))
        .isFalse();
    assertThat(
            covers(
                scope(
                    false,
                    List.of(),
                    List.of("retail"),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of()),
                retail))
        .isTrue();
    Scope team = scope(false, List.of(), List.of(), List.of(TEAM), List.of(), List.of(), List.of());
    assertThat(covers(team, teamApp)).isTrue();
    assertThat(covers(team, teamGroup)).isTrue();
    assertThat(covers(team, app1)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-080e narrowing: environment, instance and rule lists must each match when not empty")
  void narrowing() {
    Scope s =
        scope(false, List.of(1), List.of(), List.of(), List.of("prod"), List.of(42), List.of(RULE));
    assertThat(covers(s, new Unit(RULE, 1, null, "prod", 42))).isTrue();
    assertThat(covers(s, new Unit(RULE, 1, null, "dev", 42))).isFalse();
    assertThat(covers(s, new Unit(RULE, 1, null, "prod", 43))).isFalse();
    assertThat(covers(s, new Unit(RULE, 1, null, "prod", null))).as("an app unit").isFalse();
    assertThat(covers(s, new Unit(UUID.randomUUID(), 1, null, "prod", 42))).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-080e all_apps covers every application and the server's own rules; an application"
          + " scope never covers a server rule")
  void allApps() {
    Unit server = new Unit(RULE, null, null, null, null);
    assertThat(
            covers(
                scope(true, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()),
                server))
        .isTrue();
    assertThat(
            covers(
                scope(false, List.of(1), List.of(), List.of(), List.of(), List.of(), List.of()),
                server))
        .isFalse();
  }

  @Test
  @DisplayName("T-SV-080e the resolved applications of a scope: apps, groups and team services")
  void resolvedApps() {
    Scope s =
        scope(false, List.of(1), List.of("retail"), List.of(TEAM), List.of(), List.of(), List.of());
    Set<Integer> apps =
        MaintenanceCoverage.resolvedApps(
            s, g -> "retail".equals(g) ? List.of(9) : List.of(11), audience().teams());
    assertThat(apps).containsExactlyInAnyOrder(1, 9, 3, 11);
  }
}
