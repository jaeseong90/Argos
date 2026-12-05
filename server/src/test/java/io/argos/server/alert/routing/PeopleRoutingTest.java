/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.alert.routing.Audience.Subscription;
import io.argos.server.alert.routing.Audience.SubscriptionKind;
import io.argos.server.alert.routing.Audience.Team;
import io.argos.server.alert.routing.RoutingConfig.PeopleRoute;
import io.argos.server.alert.routing.RoutingConfig.Recipient;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * People routing without the engine (ADR-0010 C-284 (5), (6)): the final targets are the rule's
 * channels, the policy targets (channels, teams by their settings, users), the teams owning the
 * application and the personal subscriptions, each channel and each user once with its first
 * source.
 */
@Tag("req:F-S27")
@Tag("req:SEC-96")
class PeopleRoutingTest {

  private static final int APP = 7;
  private static final String GROUP = "payments";

  private static final UUID RULE_CH = UUID.randomUUID();
  private static final UUID POLICY_CH = UUID.randomUUID();
  private static final UUID TEAM_CH = UUID.randomUUID();
  private static final UUID OWNER_CH = UUID.randomUUID();

  private static final UUID ALICE = UUID.randomUUID();
  private static final UUID BOB = UUID.randomUUID();
  private static final UUID CAROL = UUID.randomUUID();
  private static final UUID DAVE = UUID.randomUUID();

  private static final Map<String, String> LABELS =
      Map.of("app", "shop", "env", "prod", "severity", "warn", "team", "payments");

  private static Team team(
      String name,
      Set<Integer> apps,
      Set<String> groups,
      List<UUID> members,
      List<UUID> channels,
      boolean memberEmail,
      Severity min,
      boolean resolved) {
    return new Team(
        UUID.randomUUID(), name, apps, groups, members, channels, memberEmail, min, resolved);
  }

  private static Audience audience(List<Team> teams, List<Subscription> subscriptions) {
    Map<UUID, Team> byId = new LinkedHashMap<>();
    teams.forEach(t -> byId.put(t.id(), t));
    return new Audience(byId, subscriptions);
  }

  private static NotificationPolicy policy(
      List<UUID> channels, List<UUID> teams, List<UUID> users, boolean cont) {
    return new NotificationPolicy(
        UUID.randomUUID(),
        0,
        "p",
        true,
        List.of(LabelMatcher.of("team", LabelMatcher.Op.EQ, List.of("payments"))),
        channels,
        cont,
        null,
        null,
        teams,
        users);
  }

  @Test
  @DisplayName(
      "T-SV-071a targets = rule channels ∪ policy targets ∪ owning teams ∪ subscriptions, each"
          + " channel and user once, attributed to its first source in that order")
  void unionInOrderWithFirstSource() {
    Team policyTeam =
        team(
            "db",
            Set.of(),
            Set.of(),
            List.of(BOB, CAROL),
            List.of(TEAM_CH, POLICY_CH),
            true,
            Severity.WARN,
            true);
    Team owner =
        team(
            "shop",
            Set.of(APP),
            Set.of(),
            List.of(CAROL, DAVE),
            List.of(OWNER_CH, RULE_CH),
            true,
            Severity.WARN,
            true);
    NotificationPolicy p =
        policy(List.of(POLICY_CH, RULE_CH), List.of(policyTeam.id()), List.of(ALICE, BOB), false);
    Audience a =
        audience(
            List.of(policyTeam, owner),
            List.of(
                new Subscription(DAVE, SubscriptionKind.APP, APP, null, Severity.WARN, true),
                new Subscription(ALICE, SubscriptionKind.APP, APP, null, Severity.WARN, true)));
    RoutingConfig config = new RoutingConfig(List.of(p), List.of());

    PeopleRoute r =
        config.route(LABELS, List.of(RULE_CH), a, APP, null, Severity.WARN, Kind.FIRING);

    assertThat(r.matched()).containsExactly(p);
    assertThat(r.recipients())
        .containsExactly(
            new Recipient(false, RULE_CH, null, null),
            new Recipient(false, POLICY_CH, p.id(), null),
            new Recipient(false, TEAM_CH, p.id(), policyTeam.id()),
            new Recipient(true, BOB, p.id(), policyTeam.id()),
            new Recipient(true, CAROL, p.id(), policyTeam.id()),
            new Recipient(true, ALICE, p.id(), null),
            new Recipient(false, OWNER_CH, null, owner.id()),
            new Recipient(true, DAVE, null, owner.id()));
    assertThat(r.recipients().stream().map(Recipient::source))
        .containsExactly("rule", "policy", "policy", "policy", "policy", "policy", "team", "team");
  }

  @Test
  @DisplayName(
      "T-SV-071b a team's settings filter what reaches it: minimum severity, resolved notices,"
          + " member e-mail off sends to its channels only; a policy names the team the same way")
  void teamSettingsFilter() {
    Team critical =
        team(
            "ops",
            Set.of(APP),
            Set.of(),
            List.of(ALICE),
            List.of(OWNER_CH),
            true,
            Severity.CRITICAL,
            true);
    Team quiet =
        team(
            "db",
            Set.of(),
            Set.of(GROUP),
            List.of(BOB),
            List.of(TEAM_CH),
            false,
            Severity.WARN,
            false);
    NotificationPolicy p = policy(List.of(), List.of(critical.id()), List.of(), false);
    Audience a = audience(List.of(critical, quiet), List.of());
    RoutingConfig config = new RoutingConfig(List.of(p), List.of());

    PeopleRoute warn = config.route(LABELS, List.of(), a, APP, GROUP, Severity.WARN, Kind.FIRING);
    assertThat(warn.recipients())
        .as("warn: ops (critical only) skipped twice; db's channel only (member e-mail off)")
        .containsExactly(new Recipient(false, TEAM_CH, null, quiet.id()));

    PeopleRoute crit =
        config.route(LABELS, List.of(), a, APP, GROUP, Severity.CRITICAL, Kind.FIRING);
    assertThat(crit.recipients())
        .containsExactly(
            new Recipient(false, OWNER_CH, p.id(), critical.id()),
            new Recipient(true, ALICE, p.id(), critical.id()),
            new Recipient(false, TEAM_CH, null, quiet.id()));

    PeopleRoute resolved =
        config.route(LABELS, List.of(), a, APP, GROUP, Severity.CRITICAL, Kind.RESOLVED);
    assertThat(resolved.recipients())
        .as("db sends no resolved notices")
        .containsExactly(
            new Recipient(false, OWNER_CH, p.id(), critical.id()),
            new Recipient(true, ALICE, p.id(), critical.id()));
  }

  @Test
  @DisplayName(
      "T-SV-071c subscriptions: application, group and my teams' services, each with its minimum"
          + " severity and resolved flag; a server self alert reaches no owning team or"
          + " subscription")
  void subscriptions() {
    Team owner =
        team("shop", Set.of(APP), Set.of(), List.of(CAROL), List.of(), false, Severity.WARN, true);
    Audience a =
        audience(
            List.of(owner),
            List.of(
                new Subscription(ALICE, SubscriptionKind.APP, APP, null, Severity.WARN, false),
                new Subscription(BOB, SubscriptionKind.GROUP, null, GROUP, Severity.CRITICAL, true),
                new Subscription(CAROL, SubscriptionKind.MY_TEAMS, null, null, Severity.WARN, true),
                new Subscription(DAVE, SubscriptionKind.APP, APP + 1, null, Severity.WARN, true)));

    assertThat(a.subscribers(APP, GROUP, Severity.WARN, Kind.FIRING)).containsExactly(ALICE, CAROL);
    assertThat(a.subscribers(APP, GROUP, Severity.CRITICAL, Kind.FIRING))
        .containsExactly(ALICE, BOB, CAROL);
    assertThat(a.subscribers(APP, GROUP, Severity.CRITICAL, Kind.RESOLVED))
        .as("alice excludes resolved notices")
        .containsExactly(BOB, CAROL);
    assertThat(a.subscribers(APP, null, Severity.CRITICAL, Kind.FIRING))
        .as("the group no longer matches")
        .containsExactly(ALICE, CAROL);

    RoutingConfig config = new RoutingConfig(List.of(), List.of());
    assertThat(
            config
                .route(LABELS, List.of(RULE_CH), a, null, null, Severity.CRITICAL, Kind.FIRING)
                .recipients())
        .as("server self alert")
        .containsExactly(new Recipient(false, RULE_CH, null, null));
  }

  @Test
  @DisplayName(
      "T-SV-071d a policy that does not match adds nothing; continue lets the next policy add its"
          + " users; unknown teams are skipped")
  void policyMatchingAndContinue() {
    NotificationPolicy first = policy(List.of(), List.of(UUID.randomUUID()), List.of(ALICE), true);
    NotificationPolicy second = policy(List.of(), List.of(), List.of(ALICE, BOB), false);
    NotificationPolicy never = policy(List.of(), List.of(), List.of(CAROL), false);
    RoutingConfig config = new RoutingConfig(List.of(first, second, never), List.of());

    PeopleRoute r =
        config.route(LABELS, List.of(), Audience.EMPTY, APP, null, Severity.WARN, Kind.FIRING);
    assertThat(r.matched()).containsExactly(first, second);
    assertThat(r.recipients())
        .containsExactly(
            new Recipient(true, ALICE, first.id(), null),
            new Recipient(true, BOB, second.id(), null));
    assertThat(r.hasPolicy(second.id())).isTrue();
    assertThat(r.hasPolicy(never.id())).isFalse();

    PeopleRoute other =
        config.route(
            Map.of("team", "web"),
            List.of(),
            Audience.EMPTY,
            APP,
            null,
            Severity.WARN,
            Kind.FIRING);
    assertThat(other.recipients()).isEmpty();
  }
}
