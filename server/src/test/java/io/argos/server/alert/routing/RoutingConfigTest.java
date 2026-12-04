/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.routing.LabelMatcher.Op;
import io.argos.server.alert.routing.RoutingConfig.ActiveAlertLabels;
import io.argos.server.alert.routing.RoutingConfig.Route;
import io.argos.server.alert.routing.RoutingConfig.Target;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Label matchers, the ordered notification policies and the inhibition rules (ADR-0010 C-274 (1) to
 * (3)) without the engine.
 */
@Tag("req:F-S17")
@Tag("req:F-S25")
class RoutingConfigTest {

  private static final UUID RULE_CH = UUID.randomUUID();
  private static final UUID OPS = UUID.randomUUID();
  private static final UUID PAY = UUID.randomUUID();
  private static final UUID DB = UUID.randomUUID();

  private static final Map<String, String> SHOP =
      labels(
          "app",
          "shop",
          "env",
          "prod",
          "severity",
          "critical",
          "rule",
          "p95",
          "metric",
          "response_time_p95",
          "target_type",
          "app",
          "team",
          "payments");

  static Map<String, String> labels(String... kv) {
    Map<String, String> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  static LabelMatcher m(String label, Op op, String... values) {
    return LabelMatcher.of(label, op, List.of(values));
  }

  static NotificationPolicy policy(
      String name, boolean cont, List<LabelMatcher> matchers, UUID... channels) {
    return new NotificationPolicy(
        UUID.randomUUID(), 0, name, true, matchers, List.of(channels), cont, null, null);
  }

  @Test
  @DisplayName(
      "T-SV-060b matchers: =, !=, in, glob; a label the notification does not have makes every"
          + " condition on it false (!= included); an empty matcher list matches everything")
  void matchers() {
    assertThat(m("team", Op.EQ, "payments").matches(SHOP)).isTrue();
    assertThat(m("team", Op.EQ, "Payments").matches(SHOP)).as("case-sensitive").isFalse();
    assertThat(m("team", Op.NE, "search").matches(SHOP)).isTrue();
    assertThat(m("team", Op.NE, "payments").matches(SHOP)).isFalse();
    assertThat(m("env", Op.IN, "stage", "prod").matches(SHOP)).isTrue();
    assertThat(m("env", Op.IN, "stage", "dev").matches(SHOP)).isFalse();
    assertThat(m("metric", Op.GLOB, "response_time_*").matches(SHOP)).isTrue();
    assertThat(m("metric", Op.GLOB, "error_*").matches(SHOP)).isFalse();
    assertThat(m("instance", Op.NE, "x").matches(SHOP))
        .as("absent label: != is false too (C-274 (7))")
        .isFalse();
    assertThat(m("app", Op.EQ, "shop").matches(labels("severity", "warn")))
        .as("a server self alert has no app")
        .isFalse();
    assertThat(LabelMatcher.all(List.of(), SHOP)).isTrue();
    assertThat(
            LabelMatcher.all(List.of(m("app", Op.EQ, "shop"), m("severity", Op.EQ, "warn")), SHOP))
        .as("AND")
        .isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-060b routing: the rule's channels first, then the policies in order; the first match"
          + " stops unless it continues; a channel counts once for its first source; disabled"
          + " policies are skipped; no policies = the rule's channels")
  void routing() {
    NotificationPolicy payments =
        policy("payments", false, List.of(m("team", Op.EQ, "payments")), PAY, RULE_CH);
    NotificationPolicy critical =
        policy("critical", true, List.of(m("severity", Op.EQ, "critical")), OPS, PAY);
    NotificationPolicy all = policy("all", false, List.of(), DB);
    RoutingConfig stop = new RoutingConfig(List.of(payments, critical, all), List.of());
    Route r = stop.route(SHOP, List.of(RULE_CH));
    assertThat(r.matched()).extracting(NotificationPolicy::name).containsExactly("payments");
    assertThat(r.targets())
        .containsExactly(new Target(RULE_CH, null), new Target(PAY, payments.id()));

    RoutingConfig cont = new RoutingConfig(List.of(critical, payments, all), List.of());
    r = cont.route(SHOP, List.of(RULE_CH));
    assertThat(r.matched())
        .extracting(NotificationPolicy::name)
        .containsExactly("critical", "payments");
    assertThat(r.targets())
        .as("PAY from the first policy that named it; RULE_CH stays the rule's")
        .containsExactly(
            new Target(RULE_CH, null),
            new Target(OPS, critical.id()),
            new Target(PAY, critical.id()));

    NotificationPolicy disabled =
        new NotificationPolicy(
            UUID.randomUUID(), 0, "off", false, List.of(), List.of(OPS), true, null, null);
    r = new RoutingConfig(List.of(disabled, all), List.of()).route(SHOP, List.of());
    assertThat(r.matched()).extracting(NotificationPolicy::name).containsExactly("all");
    assertThat(r.targets()).containsExactly(new Target(DB, all.id()));

    r = RoutingConfig.EMPTY.route(SHOP, List.of(RULE_CH, RULE_CH, OPS));
    assertThat(r.matched()).isEmpty();
    assertThat(r.targets())
        .as("without policies the result is the rule's channels (compatible)")
        .containsExactly(new Target(RULE_CH, null), new Target(OPS, null));
  }

  @Test
  @DisplayName(
      "T-SV-060b group_by defaults to app, env, severity; renotify overrides are visible to the"
          + " engine")
  void defaults() {
    NotificationPolicy p = policy("p", false, List.of(), OPS);
    assertThat(p.effectiveGroupBy()).containsExactly("app", "env", "severity");
    assertThat(new RoutingConfig(List.of(p), List.of()).hasRenotifyOverride()).isFalse();
    NotificationPolicy r =
        new NotificationPolicy(
            UUID.randomUUID(),
            0,
            "r",
            true,
            List.of(),
            List.of(OPS),
            false,
            List.of("app"),
            Duration.ofMinutes(10));
    assertThat(r.effectiveGroupBy()).containsExactly("app");
    assertThat(new RoutingConfig(List.of(p, r), List.of()).hasRenotifyOverride()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-060e inhibition: an active source matching source with the same equal labels holds"
          + " a target; another instance, a source not matching, a disabled rule or the alert"
          + " itself do not; absent in both counts as equal")
  void inhibition() {
    InhibitionRule down =
        new InhibitionRule(
            UUID.randomUUID(),
            "instance down",
            true,
            List.of(m("metric", Op.EQ, "instance_state")),
            List.of(m("metric", Op.NE, "instance_state")),
            List.of("app", "env", "instance"));
    RoutingConfig config = new RoutingConfig(List.of(), List.of(down));
    Map<String, String> source =
        labels(
            "app",
            "shop",
            "env",
            "prod",
            "metric",
            "instance_state",
            "instance",
            "shop-1",
            "severity",
            "critical");
    Map<String, String> target =
        labels(
            "app",
            "shop",
            "env",
            "prod",
            "metric",
            "error_rate",
            "instance",
            "shop-1",
            "severity",
            "warn");
    UUID event = UUID.randomUUID();
    ActiveAlertLabels active =
        new ActiveAlertLabels("r1|instance:1", event, UUID.randomUUID(), source);
    assertThat(config.inhibition(target, "r2|instance:1", List.of(active)))
        .hasValueSatisfying(i -> assertThat(i.source().eventId()).isEqualTo(event));

    Map<String, String> other = new LinkedHashMap<>(target);
    other.put("instance", "shop-2");
    assertThat(config.inhibition(other, "r2|instance:2", List.of(active)))
        .as("another instance")
        .isEmpty();
    Map<String, String> appLevel = new LinkedHashMap<>(target);
    appLevel.remove("instance");
    assertThat(config.inhibition(appLevel, "r3|app", List.of(active)))
        .as("an application-level alert has no instance: not equal")
        .isEmpty();
    assertThat(config.inhibition(source, "r1|instance:1", List.of(active)))
        .as("never its own source, and the target matcher excludes the DOWN alerts")
        .isEmpty();
    ActiveAlertLabels self = new ActiveAlertLabels("r9|app", event, UUID.randomUUID(), target);
    InhibitionRule loose =
        new InhibitionRule(
            UUID.randomUUID(),
            "loose",
            true,
            List.of(m("app", Op.EQ, "shop")),
            List.of(m("app", Op.EQ, "shop")),
            List.of("team"));
    assertThat(
            new RoutingConfig(List.of(), List.of(loose))
                .inhibition(target, "r9|app", List.of(self)))
        .as("an alert never inhibits itself")
        .isEmpty();
    assertThat(
            new RoutingConfig(List.of(), List.of(loose)).inhibition(target, "other", List.of(self)))
        .as("team absent in both counts as equal")
        .isPresent();
    InhibitionRule off =
        new InhibitionRule(
            down.id(), down.name(), false, down.source(), down.target(), down.equal());
    assertThat(
            new RoutingConfig(List.of(), List.of(off))
                .inhibition(target, "r2|instance:1", List.of(active)))
        .as("disabled")
        .isEmpty();
  }
}
