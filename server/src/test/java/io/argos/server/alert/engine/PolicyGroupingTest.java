/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Group;
import io.argos.server.alert.api.AlertNotification.Item;
import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.alert.channel.ChannelMessage;
import io.argos.server.alert.engine.Grouper.GroupKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Grouping of the channels a notification policy adds (ADR-0010 C-274 (2)): per policy by its
 * {@code group_by} labels, the notification names the policy (deliveries' {@code policy_id}), and
 * the webhook carries {@code alert.labels} and {@code items[].labels} (C-274 (5)).
 */
@Tag("req:F-S17")
class PolicyGroupingTest {

  private static final long T0 = 1_800_000_000_000L;
  private static final UUID CH = UUID.randomUUID();
  private static final UUID POLICY = UUID.randomUUID();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static Item item(String app, String severity, String team) {
    return new Item(
        UUID.randomUUID(),
        UUID.randomUUID(),
        Kind.FIRING,
        severity.equals("critical") ? Severity.CRITICAL : Severity.WARN,
        Instant.ofEpochMilli(T0),
        Map.of("rule", "r-" + app, "app", app),
        "message " + app,
        Map.of("app", app, "env", "prod", "severity", severity, "team", team));
  }

  @Test
  @DisplayName(
      "T-SV-060g a policy grouping by team merges alerts of two applications and both severities"
          + " in one window (common env, highest severity, no app); the leading item goes at once,"
          + " the notification names the policy")
  void groupByTeam() {
    Grouper g = new Grouper(Duration.ofSeconds(30));
    Item shop = item("shop", "warn", "payments");
    Item cart = item("cart", "critical", "payments");
    Group shopGroup = new Group(1, "shop", "prod", Severity.WARN);
    Group cartGroup = new Group(2, "cart", "prod", Severity.CRITICAL);
    GroupKey key = GroupKey.policy(POLICY, List.of("team"), shop.labels());
    assertThat(GroupKey.policy(POLICY, List.of("team"), cart.labels())).isEqualTo(key);
    assertThat(GroupKey.policy(POLICY, List.of("app"), cart.labels()))
        .isNotEqualTo(GroupKey.policy(POLICY, List.of("app"), shop.labels()));

    AlertNotification first = g.offer(key, shopGroup, shop, List.of(CH), T0);
    assertThat(first).isNotNull();
    assertThat(first.policyId()).isEqualTo(POLICY);
    assertThat(g.offer(key, shopGroup, item("shop", "warn", "payments"), List.of(CH), T0 + 1_000))
        .isNull();
    assertThat(g.offer(key, cartGroup, cart, List.of(CH), T0 + 2_000)).isNull();
    List<AlertNotification> flushed = g.flush(T0 + 30_000);
    assertThat(flushed).hasSize(1);
    AlertNotification n = flushed.get(0);
    assertThat(n.policyId()).isEqualTo(POLICY);
    assertThat(n.items()).hasSize(2);
    assertThat(n.group().appId()).as("two applications: no common app").isNull();
    assertThat(n.group().env()).isEqualTo("prod");
    assertThat(n.group().severity()).isEqualTo(Severity.CRITICAL);
    assertThat(n.title()).isEqualTo("[CRITICAL] 2 alerts - prod");
    assertThat(n.commonLabels())
        .containsEntry("env", "prod")
        .containsEntry("team", "payments")
        .doesNotContainKey("app")
        .doesNotContainKey("severity");

    AlertNotification direct =
        g.offer(shopGroup, item("shop", "warn", "payments"), List.of(CH), T0 + 31_000);
    assertThat(direct.policyId()).as("the rule's own channels have no policy").isNull();
  }

  @Test
  @DisplayName(
      "T-SV-060h the webhook body adds alert.labels (labels every item shares) and items[].labels;"
          + " schema_version stays 1")
  void webhookLabels() {
    Grouper g = new Grouper(Duration.ZERO);
    AlertNotification n =
        g.offer(
            new Group(1, "shop", "prod", Severity.WARN),
            item("shop", "warn", "payments"),
            List.of(CH),
            T0);
    JsonNode body =
        JSON.readTree(new String(ChannelMessage.of(n).webhookJson(), StandardCharsets.UTF_8));
    assertThat(body.path("schema_version").asInt()).isEqualTo(1);
    assertThat(body.path("alert").path("labels").path("team").asString()).isEqualTo("payments");
    assertThat(body.path("alert").path("labels").path("app").asString()).isEqualTo("shop");
    assertThat(body.path("alert").path("items").path(0).path("labels").path("severity").asString())
        .isEqualTo("warn");
    assertThat(body.path("alert").path("items").path(0).path("variables").has("team"))
        .as("labels are not template variables in the payload")
        .isFalse();
  }
}
