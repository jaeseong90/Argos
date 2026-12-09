/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T-SV-368 the templated webhook: formats, per-item requests, success literal, signature. */
@Tag("req:F-S06")
@Tag("req:C-318")
class TemplatedWebhookChannelTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Instant NOW = Instant.parse("2026-12-08T03:00:00Z");

  private final FakeWebhookReceiver receiver = FakeWebhookReceiver.http();
  private final TemplatedWebhookChannel channel =
      new TemplatedWebhookChannel(
          NewChannelFixtures.pinningTo(receiver),
          NewChannelFixtures.http(),
          Clock.fixed(NOW, ZoneOffset.UTC));

  @AfterEach
  void close() {
    receiver.close();
  }

  private static NotificationChannel.OpenChannel open(ChannelConfig.Template t) {
    return NewChannelFixtures.open(
        ChannelType.TEMPLATED_WEBHOOK,
        ChannelConfig.template("https://relay.example.test/send?key=abc", false, t));
  }

  private static ChannelConfig.Template template(
      String format, String body, boolean perItem, String match, boolean sign) {
    return new ChannelConfig.Template(
        "POST",
        format,
        List.of(
            new ChannelConfig.Header("Authorization", "Bearer secret-relay-token", true),
            new ChannelConfig.Header("X-Relay-Sender", "argos", false)),
        body,
        perItem,
        match,
        sign);
  }

  @Test
  @DisplayName(
      "T-SV-368a JSON: values escaped inside string literals, Content-Type with charset, headers"
          + " sent")
  void json() throws Exception {
    String body =
        "{\"to\":\"01000000000\",\"msg\":\"[{{severity}}] {{app}}/{{env}} {{text|60}}\","
            + "\"count\":\"{{items_count}}\",\"items\":\"{{items_text}}\"}";
    channel.send(
        open(template("json", body, false, null, false)),
        NewChannelFixtures.message(3, 2, Kind.FIRING, Severity.CRITICAL));
    FakeWebhookReceiver.Received r = receiver.await(1, Duration.ofSeconds(5)).get(0);
    assertThat(r.header("Content-Type")).isEqualTo("application/json; charset=utf-8");
    assertThat(r.header("Authorization")).isEqualTo("Bearer secret-relay-token");
    assertThat(r.header("X-Relay-Sender")).isEqualTo("argos");
    assertThat(r.header("X-Argos-Signature")).isNull();
    JsonNode json = JSON.readTree(r.body());
    assertThat(json.path("msg").asString()).startsWith("[critical] shop/prod ");
    assertThat(json.path("count").asString()).isEqualTo("5");
    assertThat(json.path("items").asString().split("\n")).hasSize(4);
    // > is escaped as > in the raw body
    assertThat(r.bodyText()).contains("\\u003e=").doesNotContain(">=");
  }

  @Test
  @DisplayName("T-SV-368a form: UTF-8 percent encoding; text: control characters removed")
  void formAndText() throws Exception {
    channel.send(
        open(template("form", "to=010&msg={{rule}}%20{{value}}&app={{app}}", false, null, false)),
        NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN));
    FakeWebhookReceiver.Received form = receiver.await(1, Duration.ofSeconds(5)).get(0);
    assertThat(form.header("Content-Type"))
        .isEqualTo("application/x-www-form-urlencoded; charset=utf-8");
    assertThat(form.bodyText()).isEqualTo("to=010&msg=p95%20latency%2012001%20ms&app=shop");
    assertThat(URLDecoder.decode("p95%20latency", StandardCharsets.UTF_8)).isEqualTo("p95 latency");
    receiver.clear();
    channel.send(
        open(template("text", "ALERT {{title}}", false, null, false)),
        NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN));
    FakeWebhookReceiver.Received text = receiver.await(1, Duration.ofSeconds(5)).get(0);
    assertThat(text.header("Content-Type")).isEqualTo("text/plain; charset=utf-8");
    assertThat(text.bodyText()).isEqualTo("ALERT shop/prod: p95 latency warn");
  }

  @Test
  @DisplayName(
      "T-SV-368b per_item sends one request per item; a retry resumes after the accepted ones")
  void perItem() throws Exception {
    ChannelConfig.Template t = template("text", "{{event_id}} {{state}}", true, null, false);
    ChannelMessage m = NewChannelFixtures.message(4, 0, Kind.RESOLVED, Severity.WARN);
    NotificationChannel.Progress progress = new NotificationChannel.Progress();
    receiver.then(200, "ok", Map.of()).then(200, "ok", Map.of()).then(503, "busy", Map.of());
    assertThatThrownBy(() -> channel.send(open(t), m, progress))
        .isInstanceOf(DeliveryException.class);
    assertThat(progress.accepted()).isEqualTo(2);
    channel.send(open(t), m, progress);
    List<FakeWebhookReceiver.Received> all = receiver.await(5, Duration.ofSeconds(5));
    List<String> bodies = new ArrayList<>();
    all.forEach(x -> bodies.add(x.bodyText()));
    // items 1, 2, 3 (failed), then 3 and 4: none of the accepted ones twice
    assertThat(bodies.get(2)).isEqualTo(bodies.get(3));
    assertThat(bodies.stream().distinct()).hasSize(4);
    assertThat(bodies).allMatch(b -> b.endsWith(" resolved"));
    assertThat(progress.accepted()).isEqualTo(4);
  }

  @Test
  @DisplayName("T-SV-368b per_item stops at 20 requests")
  void perItemCap() {
    BodyTemplate t = BodyTemplate.parse("{{event_id}}", BodyTemplate.Format.TEXT);
    assertThat(
            TemplatedWebhookChannel.bodies(
                t, true, NewChannelFixtures.message(20, 7, Kind.FIRING, Severity.WARN)))
        .hasSize(TemplatedWebhookChannel.MAX_PER_ITEM);
  }

  @Test
  @DisplayName(
      "T-SV-368c success_match: a 2xx without the literal fails without retry; the body is not"
          + " kept")
  void successMatch() throws Exception {
    ChannelConfig.Template t = template("text", "{{title}}", false, "\"result\":\"0000\"", false);
    ChannelMessage m = NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN);
    receiver.body("{\"result\":\"0000\",\"msg\":\"sent\"}");
    assertThat(channel.send(open(t), m).statusCode()).isEqualTo(200);
    receiver.body("{\"result\":\"E301\",\"msg\":\"invalid number\"}");
    assertThatThrownBy(() -> channel.send(open(t), m))
        .isInstanceOfSatisfying(
            DeliveryException.class,
            e -> {
              assertThat(e.code()).isEqualTo("success_match_failed");
              assertThat(e.retryable()).isFalse();
              assertThat(e.getMessage()).doesNotContain("E301");
            });
  }

  @Test
  @DisplayName("T-SV-368d sign adds X-Argos-Signature over the rendered body with the channel key")
  void signature() throws Exception {
    ChannelConfig.Template t = template("json", "{\"m\":\"{{title}}\"}", false, null, true);
    channel.send(open(t), NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN));
    FakeWebhookReceiver.Received r = receiver.await(1, Duration.ofSeconds(5)).get(0);
    assertThat(
            WebhookSignature.verify(r.header("X-Argos-Signature"), "k".repeat(43), r.body(), NOW))
        .isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-368e at most 10 headers of at most 1 KiB, never framing or signature headers; values"
          + " without variables")
  void headerRules() {
    ChannelSettings settings = new ChannelSettings(NewChannelFixtures.pinningTo(receiver));
    List<ChannelInput.HeaderInput> eleven = new ArrayList<>();
    for (int i = 0; i < 11; i++) {
      eleven.add(new ChannelInput.HeaderInput("X-H" + i, "v", false));
    }
    assertThatThrownBy(() -> settings.template(input(eleven), null))
        .hasFieldOrPropertyWithValue("details", List.of(detail("headers", "too_many")));
    assertThatThrownBy(
            () ->
                settings.template(
                    input(List.of(new ChannelInput.HeaderInput("X-Big", "v".repeat(1025), false))),
                    null))
        .hasFieldOrPropertyWithValue("details", List.of(detail("headers", "value_too_long:X-Big")));
    for (String forbidden : List.of("Host", "Content-Length", "X-Argos-Signature", "Proxy-X")) {
      assertThatThrownBy(
              () ->
                  settings.template(
                      input(List.of(new ChannelInput.HeaderInput(forbidden, "v", false))), null))
          .hasFieldOrPropertyWithValue(
              "details", List.of(detail("headers", "forbidden_name:" + forbidden)));
    }
    assertThatThrownBy(
            () ->
                settings.template(
                    input(List.of(new ChannelInput.HeaderInput("X-To", "{{app}}", false))), null))
        .hasFieldOrPropertyWithValue(
            "details", List.of(detail("headers", "variable_not_allowed:X-To")));
    assertThatThrownBy(
            () ->
                settings.template(
                    input(List.of(new ChannelInput.HeaderInput("X-Ä", "v", false))), null))
        .hasFieldOrPropertyWithValue("details", List.of(detail("headers", "invalid_name:X-?")));
    ChannelSettings.Parsed ok =
        settings.template(
            input(
                List.of(
                    new ChannelInput.HeaderInput("Authorization", "Bearer t", true),
                    new ChannelInput.HeaderInput("Accept", "application/json", false))),
            null);
    assertThat(ok.config().template().headers()).hasSize(2);
  }

  @Test
  @DisplayName("T-SV-368f a body above 16 KiB at send fails as rendered_too_long without retry")
  void renderedLimit() {
    StringBuilder body = new StringBuilder();
    for (int i = 0; i < 70; i++) {
      body.append("{{items_text}}");
    }
    ChannelConfig.Template t = template("text", body.toString(), false, null, false);
    assertThatThrownBy(
            () ->
                channel.send(
                    open(t), NewChannelFixtures.message(20, 0, Kind.FIRING, Severity.WARN)))
        .isInstanceOfSatisfying(
            DeliveryException.class,
            e -> {
              assertThat(e.code()).isEqualTo("rendered_too_long");
              assertThat(e.retryable()).isFalse();
            });
    assertThat(receiver.requests()).isEmpty();
  }

  private static io.argos.server.api.error.ErrorBody.Detail detail(String f, String r) {
    return new io.argos.server.api.error.ErrorBody.Detail(f, r);
  }

  static ChannelInput input(List<ChannelInput.HeaderInput> headers) {
    return new ChannelInput(
        "https://relay.example.test/send",
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        "POST",
        "json",
        headers,
        "{\"m\":\"{{title}}\"}",
        null,
        null,
        null);
  }
}
