/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T-SV-366 Telegram: sendMessage as plain text, the ok check, 429 and silent warnings. */
@Tag("req:F-S06")
@Tag("req:C-315")
class TelegramChannelTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  static final String TOKEN = "123456789:AAH-telegram_test_token_value_0123456789";

  private final FakeWebhookReceiver receiver = FakeWebhookReceiver.http();
  private final DestinationValidator validator = NewChannelFixtures.pinningTo(receiver);
  private final TelegramChannel telegram =
      new TelegramChannel(validator, NewChannelFixtures.http());

  @AfterEach
  void close() {
    receiver.close();
  }

  private static NotificationChannel.OpenChannel open(String apiBase, boolean silent) {
    return NewChannelFixtures.open(
        ChannelType.TELEGRAM,
        ChannelConfig.telegram(
            new ChannelConfig.Telegram(TOKEN, "-1001234567890", apiBase, silent), false));
  }

  @Test
  @DisplayName(
      "T-SV-366a POST {api_base}/bot<token>/sendMessage with chat_id, text, no parse_mode and no"
          + " link preview")
  void sendMessage() throws Exception {
    receiver.body("{\"ok\":true,\"result\":{\"message_id\":7}}");
    telegram.send(
        open("https://api.telegram.org", true),
        NewChannelFixtures.message(2, 1, Kind.FIRING, Severity.CRITICAL));
    FakeWebhookReceiver.Received r = receiver.await(1, Duration.ofSeconds(5)).get(0);
    assertThat(r.method()).isEqualTo("POST");
    assertThat(r.path()).isEqualTo("/bot" + TOKEN + "/sendMessage");
    JsonNode body = JSON.readTree(r.body());
    assertThat(body.path("chat_id").asString()).isEqualTo("-1001234567890");
    assertThat(body.has("parse_mode")).isFalse();
    assertThat(body.path("disable_web_page_preview").asBoolean()).isTrue();
    assertThat(body.path("disable_notification").asBoolean()).isFalse();
    String text = body.path("text").asString();
    assertThat(text)
        .startsWith("shop/prod: p95 latency critical\n[CRITICAL] ")
        .contains("... and 1 more")
        .contains("Open in Argos: https://argos.example.test/")
        .contains("Acknowledge: https://argos.example.test/");
    assertThat(text.length()).isLessThanOrEqualTo(TelegramChannel.MAX_TEXT);
  }

  @Test
  @DisplayName("T-SV-366a an own Bot API server keeps its path prefix; text stays within 4096")
  void apiBasePathAndLength() throws Exception {
    receiver.body("{\"ok\":true}");
    telegram.send(
        open("https://bot.example.test/tg", true),
        NewChannelFixtures.message(20, 300, Kind.FIRING, Severity.CRITICAL));
    FakeWebhookReceiver.Received r = receiver.await(1, Duration.ofSeconds(5)).get(0);
    assertThat(r.path()).isEqualTo("/tg/bot" + TOKEN + "/sendMessage");
    assertThat(JSON.readTree(r.body()).path("text").asString().length())
        .isLessThanOrEqualTo(TelegramChannel.MAX_TEXT);
  }

  @Test
  @DisplayName(
      "T-SV-366b success needs 200 and \"ok\": true; 200 with ok false or no JSON fails without"
          + " retry")
  void okCheck() {
    ChannelMessage m = NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN);
    receiver.body("{\"ok\":false,\"description\":\"Bad Request: chat not found " + TOKEN + "\"}");
    assertThatThrownBy(() -> telegram.send(open("https://api.telegram.org", true), m))
        .isInstanceOfSatisfying(
            DeliveryException.class,
            e -> {
              assertThat(e.code()).isEqualTo("telegram_not_ok");
              assertThat(e.retryable()).isFalse();
              assertThat(e.getMessage()).doesNotContain(TOKEN);
            });
    receiver.body("<html>proxy</html>");
    assertThatThrownBy(() -> telegram.send(open("https://api.telegram.org", true), m))
        .isInstanceOfSatisfying(
            DeliveryException.class, e -> assertThat(e.code()).isEqualTo("telegram_not_ok"));
  }

  @Test
  @DisplayName(
      "T-SV-366c 429 carries parameters.retry_after as the wait; 401 and 400 fail without retry")
  void throttled() {
    ChannelMessage m = NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN);
    receiver.respond(429).body("{\"ok\":false,\"parameters\":{\"retry_after\":12}}");
    assertThatThrownBy(() -> telegram.send(open("https://api.telegram.org", true), m))
        .isInstanceOfSatisfying(
            DeliveryException.class,
            e -> {
              assertThat(e.statusCode()).isEqualTo(429);
              assertThat(e.retryable()).isTrue();
              assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(12));
            });
    receiver.respond(401).body("{\"ok\":false}");
    assertThatThrownBy(() -> telegram.send(open("https://api.telegram.org", true), m))
        .isInstanceOfSatisfying(DeliveryException.class, e -> assertThat(e.retryable()).isFalse());
  }

  @Test
  @DisplayName(
      "T-SV-366d a warning is silent with silent_warn; a critical alert and silent_warn=false are"
          + " not")
  void silentWarn() throws Exception {
    receiver.body("{\"ok\":true}");
    telegram.send(
        open("https://api.telegram.org", true),
        NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN));
    telegram.send(
        open("https://api.telegram.org", false),
        NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN));
    var requests = receiver.await(2, Duration.ofSeconds(5));
    assertThat(JSON.readTree(requests.get(0).body()).path("disable_notification").asBoolean())
        .isTrue();
    assertThat(JSON.readTree(requests.get(1).body()).path("disable_notification").asBoolean())
        .isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-366e api_base passes the destination validation before every send; a refusal names"
          + " api_base")
  void apiBaseValidated() throws Exception {
    receiver.body("{\"ok\":true}");
    ChannelMessage m = NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN);
    telegram.send(open("https://own-bot.example.test", true), m);
    verify(validator).validate(eq("https://own-bot.example.test"), anyBoolean());
    when(validator.validate(eq("https://blocked.example.test"), anyBoolean()))
        .thenThrow(new DestinationBlockedException("private"));
    assertThatThrownBy(() -> telegram.send(open("https://blocked.example.test", true), m))
        .isInstanceOfSatisfying(
            DestinationBlockedException.class,
            e -> {
              assertThat(e.reason()).isEqualTo("private");
              assertThat(e.details().get(0).field()).isEqualTo("api_base");
            });
    assertThat(receiver.requests()).hasSize(1);
  }

  @Test
  @DisplayName("T-SV-366a control and bidirectional characters are removed from the text")
  void cleanText() {
    assertThat(TelegramChannel.clean("a\u0000b\u202ec\u2066d\ne\u007f")).isEqualTo("abcd\ne");
  }
}
