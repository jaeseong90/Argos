/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T-SV-365 Microsoft Teams: the Adaptive Card 1.4 envelope, its limits and success statuses. */
@Tag("req:F-S06")
@Tag("req:C-315")
class TeamsChannelTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final FakeWebhookReceiver receiver = FakeWebhookReceiver.http();
  private final TeamsChannel teams =
      new TeamsChannel(NewChannelFixtures.pinningTo(receiver), NewChannelFixtures.http());
  private final NotificationChannel.OpenChannel open =
      NewChannelFixtures.open(
          ChannelType.TEAMS,
          ChannelConfig.url("https://example.webhook.office.test/workflows/abc?sig=secret", false));

  @AfterEach
  void close() {
    receiver.close();
  }

  private static JsonNode content(byte[] body) {
    JsonNode root = JSON.readTree(body);
    assertThat(root.path("type").asString()).isEqualTo("message");
    JsonNode attachment = root.path("attachments").get(0);
    assertThat(attachment.path("contentType").asString())
        .isEqualTo("application/vnd.microsoft.card.adaptive");
    return attachment.path("content");
  }

  @Test
  @DisplayName("T-SV-365a the message envelope carries one Adaptive Card 1.4, posted as JSON")
  void envelope() throws Exception {
    NotificationChannel.Outcome outcome =
        teams.send(open, NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.CRITICAL));
    assertThat(outcome.statusCode()).isEqualTo(200);
    FakeWebhookReceiver.Received r = receiver.await(1, Duration.ofSeconds(5)).get(0);
    assertThat(r.method()).isEqualTo("POST");
    assertThat(r.path()).isEqualTo("/workflows/abc?sig=secret");
    assertThat(r.header("Content-Type")).isEqualTo("application/json");
    JsonNode card = content(r.body());
    assertThat(card.path("type").asString()).isEqualTo("AdaptiveCard");
    assertThat(card.path("version").asString()).isEqualTo("1.4");
    JsonNode title = card.path("body").get(0);
    assertThat(title.path("type").asString()).isEqualTo("TextBlock");
    assertThat(title.path("color").asString()).isEqualTo("Attention");
  }

  @Test
  @DisplayName(
      "T-SV-365b FactSet of application, environment, target, metric, value, threshold, start and"
          + " severity; at most 10 item lines then 'and N more'; links only as Action.OpenUrl")
  void factsItemsActions() {
    JsonNode card =
        content(TeamsChannel.card(NewChannelFixtures.message(14, 3, Kind.FIRING, Severity.WARN)));
    JsonNode facts = card.path("body").get(1).path("facts");
    List<String> titles = new ArrayList<>();
    facts.forEach(f -> titles.add(f.path("title").asString()));
    assertThat(titles)
        .containsExactly(
            "Application",
            "Environment",
            "Target",
            "Metric",
            "Value",
            "Threshold",
            "Started",
            "Severity");
    List<String> lines = new ArrayList<>();
    card.path("body")
        .forEach(
            b -> {
              if ("TextBlock".equals(b.path("type").asString())) {
                lines.add(b.path("text").asString());
              }
            });
    // title + 10 item lines + "and N more"
    assertThat(lines).hasSize(12);
    assertThat(lines.get(11)).isEqualTo("... and 7 more");
    assertThat(lines.subList(1, 11)).allMatch(l -> l.startsWith("\\[WARN\\] "));
    JsonNode actions = card.path("actions");
    assertThat(actions).hasSize(2);
    actions.forEach(a -> assertThat(a.path("type").asString()).isEqualTo("Action.OpenUrl"));
    assertThat(actions.get(0).path("url").asString()).startsWith("https://argos.example.test/");
    assertThat(card.path("body").get(0).path("color").asString()).isEqualTo("Warning");
  }

  @Test
  @DisplayName("T-SV-365b Markdown characters of collected names are escaped (16 §8.8)")
  void markdownEscaped() {
    assertThat(TeamsChannel.escape("**[x](https://evil.test)** _a_ `c` #h > q | t\u0007"))
        .isEqualTo("\\*\\*\\[x\\]\\(https://evil.test\\)\\*\\* \\_a\\_ \\`c\\` \\#h \\> q \\| t");
  }

  @Test
  @DisplayName("T-SV-365c above 28 KB the item lines are dropped first and counted as 'and N more'")
  void sizeLimit() {
    ChannelMessage big = NewChannelFixtures.message(10, 0, Kind.FIRING, Severity.CRITICAL);
    List<io.argos.server.alert.api.AlertNotification.Item> items = new ArrayList<>();
    for (io.argos.server.alert.api.AlertNotification.Item i : big.items()) {
      items.add(
          new io.argos.server.alert.api.AlertNotification.Item(
              i.eventId(),
              i.ruleId(),
              i.kind(),
              i.severity(),
              i.at(),
              i.variables(),
              "x".repeat(5000),
              i.labels()));
    }
    ChannelMessage heavy =
        new ChannelMessage(
            big.kind(),
            big.severity(),
            big.appId(),
            big.appName(),
            big.env(),
            big.title(),
            big.text(),
            items,
            0,
            big.link(),
            big.labels(),
            big.ackLink(),
            null);
    byte[] body = TeamsChannel.card(heavy);
    assertThat(body.length).isLessThanOrEqualTo(TeamsChannel.MAX_BODY_BYTES);
    // Item lines are cut at 200 characters (ChannelMessage.oneLine), so ten of them stay far
    // below 28 KB; the dropping itself is exercised with a limit the full card exceeds.
    int full = body.length;
    int limit = full - 1200;
    byte[] cut = TeamsChannel.card(heavy, limit);
    assertThat(cut.length).isLessThanOrEqualTo(limit);
    JsonNode card = content(cut);
    JsonNode blocks = card.path("body");
    String last = blocks.get(blocks.size() - 1).path("text").asString();
    assertThat(last).matches("\\.\\.\\. and [0-9]+ more");
    int kept = 0;
    for (JsonNode b : blocks) {
      if (b.path("text").asString("").startsWith("\\[CRITICAL\\]")) {
        kept++;
      }
    }
    assertThat(kept).isBetween(1, TeamsChannel.MAX_ITEM_LINES - 1);
    assertThat(last).isEqualTo("... and " + (heavy.items().size() - kept) + " more");
    // The title and the facts stay whole while item lines can still be dropped.
    assertThat(blocks.get(0).path("text").asString())
        .isEqualTo(content(body).path("body").get(0).path("text").asString());
  }

  @Test
  @DisplayName("T-SV-365d 200 and 202 are success; 204 fails, 5xx is retryable, 4xx is not")
  void statuses() throws Exception {
    ChannelMessage m = NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN);
    receiver.respond(202);
    assertThat(teams.send(open, m).statusCode()).isEqualTo(202);
    receiver.respond(204);
    assertThatThrownBy(() -> teams.send(open, m))
        .isInstanceOfSatisfying(
            DeliveryException.class,
            e -> {
              assertThat(e.code()).isEqualTo("unexpected_status");
              assertThat(e.retryable()).isFalse();
            });
    receiver.respond(503);
    assertThatThrownBy(() -> teams.send(open, m))
        .isInstanceOfSatisfying(DeliveryException.class, e -> assertThat(e.retryable()).isTrue());
    receiver.respond(400);
    assertThatThrownBy(() -> teams.send(open, m))
        .isInstanceOfSatisfying(
            DeliveryException.class,
            e -> {
              assertThat(e.code()).isEqualTo("http_status");
              assertThat(e.statusCode()).isEqualTo(400);
              assertThat(e.retryable()).isFalse();
            });
    receiver.responseHeaders(Map.of("Retry-After", "7")).respond(429);
    assertThatThrownBy(() -> teams.send(open, m))
        .isInstanceOfSatisfying(
            DeliveryException.class,
            e -> {
              assertThat(e.retryable()).isTrue();
              assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(7));
            });
  }
}
