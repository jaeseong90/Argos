/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.health;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.maintenance.MaintenanceWindow;
import io.argos.server.alert.routing.Audience;
import io.argos.server.alert.routing.EscalationStep;
import io.argos.server.alert.routing.NotificationPolicy;
import io.argos.server.alert.routing.RoutingConfig;
import io.argos.server.storage.postgres.alert.channel.ChannelRow;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository.AlertRuleRow;
import io.argos.server.storage.query.lookup.AppDirectory.AppInfo;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The alert setup health check (ADR-0010 C-285 (5)): one finding per kind from a fixed snapshot,
 * global objects marked global, most severe first.
 */
@Tag("req:F-S17")
class AlertHealthServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-07T01:00:00Z");
  private static final UUID CH_FAILING = UUID.randomUUID();
  private static final UUID CH_NEVER = UUID.randomUUID();
  private static final UUID CH_OK = UUID.randomUUID();
  private static final UUID TEAM = UUID.randomUUID();

  private static AlertRuleRow rule(UUID id, int app, String channels, Instant created) {
    String spec =
        "{\"name\":\"rule "
            + id.toString().substring(0, 4)
            + "\",\"target\":{\"app_id\":"
            + app
            + ",\"type\":\"app\"},\"metric\":\"error_rate\",\"condition\":{\"operator\":\">=\","
            + "\"critical\":0.2},\"channels\":{\"warn\":[],\"critical\":["
            + channels
            + "]}}";
    return new AlertRuleRow(
        id, app, "prod", "r", null, true, spec, null, created, created, 1, null);
  }

  private static ChannelRow channel(UUID id, String status, Instant lastSuccess) {
    return new ChannelRow(
        id, "ch-" + status, "webhook", "", "{}", true, status, 0, lastSuccess, null, NOW, NOW, 0);
  }

  @Test
  @DisplayName(
      "T-SV-085a findings: a rule without recipients, a rule without data after an hour, an"
          + " alert FIRING over 24 h without ACK, failing / never successful / unused channels, a"
          + " team that reaches nobody, e-mail targets without SMTP, a maintenance window over 7"
          + " days, an application without rules, an empty escalation step; global objects marked")
  void findings() {
    UUID silent = UUID.randomUUID();
    UUID routed = UUID.randomUUID();
    AlertRuleRow silentRule = rule(silent, 1, "", NOW.minus(Duration.ofHours(2)));
    AlertRuleRow routedRule = rule(routed, 1, "\"" + CH_OK + "\"", NOW.minusSeconds(60));
    NotificationPolicy policy =
        new NotificationPolicy(
            UUID.randomUUID(),
            0,
            "night",
            true,
            List.of(),
            List.of(),
            false,
            null,
            null,
            List.of(),
            List.of(UUID.randomUUID()),
            List.of(new EscalationStep(5, false, List.of(), List.of(), List.of())),
            0);
    // A policy that matches nothing for rule "silent": no recipient at all (it names only a user,
    // and it does match every alert, so silent gets that user: use a matcher that never holds).
    NotificationPolicy never =
        new NotificationPolicy(
            policy.id(),
            0,
            "night",
            true,
            List.of(
                io.argos.server.alert.routing.LabelMatcher.of(
                    "app", io.argos.server.alert.routing.LabelMatcher.Op.EQ, List.of("nope"))),
            List.of(),
            false,
            null,
            null,
            List.of(),
            List.of(UUID.randomUUID()),
            policy.escalation(),
            0);
    Audience audience =
        new Audience(
            Map.of(
                TEAM,
                new Audience.Team(
                    TEAM, "ops", Set.of(2), Set.of(), List.of(), List.of(), false, null, true)),
            List.of());
    ActiveAlert old =
        new ActiveAlert(
            UUID.randomUUID(),
            NOW.minus(Duration.ofHours(25)),
            1,
            "shop",
            "prod",
            "app",
            null,
            "shop",
            routed,
            "routed",
            "error_rate",
            "critical",
            "FIRING",
            0.3,
            0.2,
            90_000,
            null,
            null,
            null,
            null,
            "/x");
    MaintenanceWindow longWindow =
        new MaintenanceWindow(
            UUID.randomUUID(),
            "freeze",
            null,
            MaintenanceWindow.Origin.MAINTENANCE,
            new MaintenanceWindow.Scope(
                false, List.of(1), List.of(), List.of(), List.of(), List.of(), List.of()),
            MaintenanceWindow.Schedule.once(NOW.minusSeconds(60), NOW.plus(Duration.ofDays(8))),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            1);
    AlertHealthService service =
        new AlertHealthService(
            new AlertHealthService.Sources(
                () -> List.of(silentRule, routedRule),
                () ->
                    Map.of(
                        silent, new AlertEngine.RuleHealth(silent, 1, false, -1),
                        routed, new AlertEngine.RuleHealth(routed, 1, true, -1)),
                () -> List.of(old),
                () -> new RoutingConfig(List.of(never), List.of()),
                () -> audience,
                () ->
                    List.of(
                        channel(CH_FAILING, "failing", NOW),
                        channel(CH_NEVER, "ok", null),
                        channel(CH_OK, "ok", NOW)),
                id -> id.equals(CH_OK),
                () -> false,
                () -> List.of(longWindow),
                () ->
                    List.of(
                        new AppInfo(1, "shop", "prod", 1000, 500, null),
                        new AppInfo(2, "billing", "prod", 1000, 500, null)),
                id -> new int[] {0, 0}),
            Clock.fixed(NOW, ZoneOffset.UTC),
            ZoneId.of("UTC"));
    List<AlertHealthService.Finding> f = service.check();
    assertThat(f)
        .extracting(AlertHealthService.Finding::kind)
        .contains(
            "rule_no_recipients",
            "rule_no_data",
            "alert_unacked",
            "channel_failing",
            "channel_never_succeeded",
            "channel_unused",
            "team_no_recipients",
            "smtp_missing",
            "maintenance_long",
            "app_no_rules",
            "escalation_step_empty");
    assertThat(f.get(0).severity()).as("most severe first").isEqualTo("critical");
    assertThat(f)
        .filteredOn(x -> x.kind().equals("rule_no_recipients"))
        .singleElement()
        .satisfies(
            x -> {
              assertThat(x.targetId()).isEqualTo(silent.toString());
              assertThat(x.global()).isFalse();
              assertThat(x.appId()).isEqualTo(1);
              assertThat(x.link()).isEqualTo("/alerts/rules/" + silent);
            });
    assertThat(f)
        .filteredOn(x -> x.kind().equals("rule_no_data"))
        .singleElement()
        .satisfies(x -> assertThat(x.targetId()).isEqualTo(silent.toString()));
    assertThat(f)
        .filteredOn(x -> x.kind().startsWith("channel_"))
        .allSatisfy(x -> assertThat(x.global()).isTrue());
    assertThat(f)
        .filteredOn(x -> x.kind().equals("app_no_rules"))
        .singleElement()
        .satisfies(x -> assertThat(x.appId()).isEqualTo(2));
  }
}
