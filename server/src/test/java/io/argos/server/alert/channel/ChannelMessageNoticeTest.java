/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Group;
import io.argos.server.alert.api.AlertNotification.Item;
import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Recipients;
import io.argos.server.alert.api.AlertNotification.Severity;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The notices of ADR-0010 C-285 in the channel formats: the acknowledgement link (mail, Slack,
 * webhook {@code ack_link}), the repeat number and notice of an item, the escalation step, all
 * additive to webhook schema version 1; a RESOLVED notice has no acknowledgement link.
 */
@Tag("req:SEC-39")
@Tag("req:F-S17")
class ChannelMessageNoticeTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final UUID EVENT = UUID.fromString("6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b");

  private static AlertNotification notice(
      Kind kind, String notice, int repeat, Integer step, String ackLink) {
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("rule", "p95 latency");
    vars.put("link", "https://argos.example.test/apps/3/dashboard?alert=" + EVENT);
    if (ackLink != null) {
      vars.put("ack_link", ackLink);
    }
    Item item =
        new Item(
            EVENT,
            UUID.randomUUID(),
            kind,
            Severity.CRITICAL,
            Instant.parse("2026-12-07T01:02:03Z"),
            vars,
            "p95 is high",
            Map.of(),
            notice,
            repeat,
            step);
    Group group = new Group(3, "shop", "prod", Severity.CRITICAL);
    return new AlertNotification(
        group,
        kind,
        List.of(item),
        0,
        io.argos.server.alert.engine.Grouper.title(group, kind, List.of(item)),
        "p95 is high",
        Recipients.of(List.of(UUID.randomUUID())),
        List.of(EVENT),
        null,
        step);
  }

  @Test
  @DisplayName(
      "T-SV-081b an escalation notice: title 'ESCALATION 2', webhook items[].notice escalation,"
          + " alert.escalation_step 2, ack_link; mail and Slack carry the acknowledgement link")
  void escalation() {
    String ack = "https://argos.example.test/alerts?alert=" + EVENT + "&action=ack";
    ChannelMessage m = ChannelMessage.of(notice(Kind.RENOTIFY, Item.NOTICE_ESCALATION, 0, 2, ack));
    assertThat(m.title()).startsWith("[CRITICAL] ESCALATION 2: p95 latency");
    JsonNode body = JSON.readTree(new String(m.webhookJson(), StandardCharsets.UTF_8));
    assertThat(body.path("schema_version").asInt()).isEqualTo(1);
    assertThat(body.path("ack_link").asString()).isEqualTo(ack);
    assertThat(body.path("alert").path("escalation_step").asInt()).isEqualTo(2);
    assertThat(body.path("alert").path("items").get(0).path("notice").asString())
        .isEqualTo("escalation");
    assertThat(m.mailBody()).contains("Acknowledge: " + ack);
    assertThat(new String(m.slackJson(), StandardCharsets.UTF_8)).contains("|Acknowledge>");
  }

  @Test
  @DisplayName(
      "T-SV-082c a renotification shows 'repeat #3' and items[].repeat 3; a RESOLVED notice has no"
          + " ack_link; a plain notification has no notice, repeat or escalation_step")
  void repeatAndResolved() {
    String ack = "/alerts?alert=" + EVENT + "&action=ack";
    ChannelMessage r = ChannelMessage.of(notice(Kind.RENOTIFY, null, 3, null, ack));
    assertThat(r.title()).endsWith("(repeat #3) - shop prod");
    JsonNode body = JSON.readTree(new String(r.webhookJson(), StandardCharsets.UTF_8));
    assertThat(body.path("alert").path("items").get(0).path("repeat").asInt()).isEqualTo(3);
    assertThat(body.path("alert").path("items").get(0).has("notice")).isFalse();
    assertThat(body.path("alert").has("escalation_step")).isFalse();

    ChannelMessage resolved = ChannelMessage.of(notice(Kind.RESOLVED, null, 0, null, ack));
    JsonNode rb = JSON.readTree(new String(resolved.webhookJson(), StandardCharsets.UTF_8));
    assertThat(rb.has("ack_link")).isFalse();
    assertThat(resolved.mailBody()).doesNotContain("Acknowledge:");
  }

  @Test
  @DisplayName(
      "T-SV-080f the 'still firing after maintenance' and 'ACK expired' notices name themselves in"
          + " the title")
  void titles() {
    assertThat(
            ChannelMessage.of(notice(Kind.FIRING, Item.NOTICE_AFTER_MAINTENANCE, 0, null, null))
                .title())
        .startsWith("[CRITICAL] STILL FIRING AFTER MAINTENANCE: p95 latency");
    assertThat(
            ChannelMessage.of(notice(Kind.RENOTIFY, Item.NOTICE_ACK_EXPIRED, 0, null, null))
                .title())
        .startsWith("[CRITICAL] ACK EXPIRED: p95 latency");
  }
}
