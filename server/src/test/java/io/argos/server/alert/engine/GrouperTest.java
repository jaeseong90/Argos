/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Group;
import io.argos.server.alert.api.AlertNotification.Item;
import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Grouping per (application, environment, severity) with the leading-edge rule (12 §5.4, WO-25 plan
 * §3.3): the first item of a group is sent at once (N-23), later items within the 30 s window go
 * out together at its end, at most 20 plus "and N more".
 */
@Tag("req:F-S17")
@Tag("req:N-23")
class GrouperTest {

  private static final long T0 = 1_800_000_000_000L;
  private static final UUID CH = UUID.randomUUID();
  private static final Group SHOP_WARN = new Group(7, "shop", "prod", Severity.WARN);

  private static Item item(int n) {
    return new Item(
        UUID.randomUUID(),
        UUID.randomUUID(),
        Kind.FIRING,
        Severity.WARN,
        Instant.ofEpochMilli(T0),
        Map.of("rule", "rule-" + n, "app", "shop"),
        "message " + n);
  }

  @Test
  @DisplayName(
      "T-SV-030a leading edge: the first item of a group is a notification at once; items within"
          + " the 30 s window wait and are merged at its end")
  void leadingEdge() {
    Grouper g = new Grouper(Duration.ofSeconds(30));
    AlertNotification first = g.offer(SHOP_WARN, item(1), List.of(CH), T0);
    assertThat(first).isNotNull();
    assertThat(first.items()).hasSize(1);
    assertThat(first.title()).isEqualTo("[WARN] FIRING: rule-1 - shop prod");
    assertThat(first.recipients().channelIds()).containsExactly(CH);
    assertThat(g.offer(SHOP_WARN, item(2), List.of(CH), T0 + 5_000)).isNull();
    assertThat(g.offer(SHOP_WARN, item(3), List.of(CH), T0 + 29_000)).isNull();
    Group critical = new Group(7, "shop", "prod", Severity.CRITICAL);
    assertThat(g.offer(critical, item(4), List.of(CH), T0 + 6_000))
        .as("another severity is another group")
        .isNotNull();
    assertThat(g.flush(T0 + 29_999)).isEmpty();
    List<AlertNotification> merged = g.flush(T0 + 30_000);
    assertThat(merged).hasSize(1);
    assertThat(merged.get(0).items())
        .extracting(Item::message)
        .containsExactly("message 2", "message 3");
    assertThat(merged.get(0).title()).isEqualTo("[WARN] 2 alerts - shop prod");
    assertThat(merged.get(0).body()).isEqualTo("message 2\nmessage 3");
    assertThat(g.offer(SHOP_WARN, item(5), List.of(CH), T0 + 31_000))
        .as("window closed: at once again")
        .isNotNull();
  }

  @Test
  @DisplayName(
      "T-SV-030a a burst becomes one notification of at most 20 items plus 'and N more', with every"
          + " event id")
  void cap() {
    Grouper g = new Grouper(Duration.ofSeconds(30));
    g.offer(SHOP_WARN, item(0), List.of(CH), T0);
    for (int i = 1; i <= 25; i++) {
      g.offer(SHOP_WARN, item(i), List.of(CH), T0 + i * 100L);
    }
    AlertNotification n = g.flush(T0 + 30_000).get(0);
    assertThat(n.items()).hasSize(AlertNotification.MAX_ITEMS);
    assertThat(n.omitted()).isEqualTo(5);
    assertThat(n.eventIds()).hasSize(25);
    assertThat(n.body()).endsWith("\nand 5 more");
  }

  private static Item infra(String rule, String target) {
    return new Item(
        UUID.randomUUID(),
        UUID.randomUUID(),
        Kind.FIRING,
        Severity.CRITICAL,
        Instant.ofEpochMilli(T0),
        Map.of("rule", rule),
        rule,
        Map.of(),
        null,
        0,
        null,
        target);
  }

  @Test
  @Tag("req:C-341")
  @DisplayName(
      "T-SV-746 C-341 (3): the title of an alert of no application names its target (the host,"
          + " the Kafka cluster) instead of 'server'; several targets are named up to three then"
          + " 'and N more'; a server self alert still says 'server'")
  void titleNamesTheTarget() {
    Group none = new Group(null, null, null, Severity.CRITICAL);
    Group prod = new Group(null, null, "prod", Severity.CRITICAL);
    Item cluster = infra("Kafka cluster unreachable", "prod-kafka");
    assertThat(Grouper.title(none, Kind.FIRING, List.of(cluster)))
        .isEqualTo("[CRITICAL] FIRING: Kafka cluster unreachable - prod-kafka");
    assertThat(Grouper.title(prod, Kind.RESOLVED, List.of(infra("Host down", "web-1.example"))))
        .isEqualTo("[CRITICAL] RESOLVED: Host down - prod web-1.example");
    Item self = infra("Disk almost full", null);
    assertThat(Grouper.title(none, Kind.FIRING, List.of(self)))
        .isEqualTo("[CRITICAL] FIRING: Disk almost full - server");
    assertThat(
            Grouper.title(
                none,
                Kind.FIRING,
                List.of(
                    infra("Host down", "web-1"),
                    infra("Host down", "web-2"),
                    infra("Host down", "web-1"),
                    infra("Host down", "web-3"),
                    infra("Host down", "web-4"),
                    infra("Host down", "web-5"))))
        .isEqualTo("[CRITICAL] 6 alerts - web-1, web-2, web-3 and 2 more");
    assertThat(Grouper.title(none, Kind.FIRING, List.of(cluster, self)))
        .isEqualTo("[CRITICAL] 2 alerts - prod-kafka server");
    // An application's alert keeps its application and environment.
    assertThat(Grouper.title(SHOP_WARN, Kind.FIRING, List.of(infra("Error rate", null))))
        .isEqualTo("[WARN] FIRING: Error rate - shop prod");
    // The grouper's own windows: two hosts of no application in one window.
    Grouper g = new Grouper(Duration.ofSeconds(30));
    assertThat(g.offer(none, infra("Host down", "web-1"), List.of(CH), T0).title())
        .isEqualTo("[CRITICAL] FIRING: Host down - web-1");
    g.offer(none, infra("Host down", "web-2"), List.of(CH), T0 + 1_000);
    g.offer(none, infra("Host down", "web-3"), List.of(CH), T0 + 2_000);
    assertThat(g.flush(T0 + 30_000).get(0).title()).isEqualTo("[CRITICAL] 2 alerts - web-2, web-3");
  }

  @Test
  @Tag("req:C-341")
  @DisplayName(
      "T-SV-746 the target of a unit of no application is its group in group-by order joined by"
          + " ' / ' without env and db_entity, at most 120 characters; none for an application's"
          + " unit or a unit without a group")
  void target() {
    assertThat(Grouper.target(null, Map.of("host", "web-1"), List.of("host"))).isEqualTo("web-1");
    assertThat(
            Grouper.target(
                null,
                Map.of(
                    "topic", "payments", "kafka_cluster", "prod-kafka", "consumer_group", "orders"),
                List.of("kafka_cluster", "consumer_group", "topic")))
        .isEqualTo("prod-kafka / orders / payments");
    assertThat(
            Grouper.target(
                null,
                Map.of("env", "prod", "db_instance", "orders-db", "db_entity", "123456"),
                List.of("env", "db_instance", "db_entity")))
        .isEqualTo("orders-db");
    assertThat(Grouper.target(7, Map.of("host", "web-1"), List.of("host"))).isNull();
    assertThat(Grouper.target(null, Map.of(), List.of())).isNull();
    assertThat(Grouper.target(null, Map.of("db_entity", "1"), List.of("db_entity"))).isNull();
    Item longTarget = infra("Host down", "h".repeat(300));
    assertThat(longTarget.target()).hasSize(Item.MAX_TARGET_CHARS).endsWith("...");
    assertThat(infra("Host down", "  ").target()).isNull();
    assertThat(infra("Host down", "web-1\r\nBcc: x@example.test").target())
        .isEqualTo("web-1 Bcc: x@example.test");
  }
}
