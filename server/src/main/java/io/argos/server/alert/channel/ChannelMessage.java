/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.alert.api.AlertNotification;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What a channel sends, independent of its format: a notification of the engine ({@link
 * #of(AlertNotification)}) or a test message ({@link #test}). Only allowed template variables
 * (SEC-39, {@link AlertNotification#VARIABLES}) and rendered texts are in it; collected raw text
 * never is.
 *
 * <p>The webhook payload ({@link #webhookJson()}, 12 §5.5, 16 §8.4, T-API-008) is:
 *
 * <pre>{@code
 * {"schema_version": 1,
 *  "alert": {"kind": "firing|resolved|renotify|escalated|self|test", "severity": "warn|critical",
 *            "app": {"id": 3, "name": "shop"} | null, "env": "prod" | null,
 *            "title": "...", "text": "...",
 *            "items": [{"event_id", "rule_id", "kind", "severity", "at", "message",
 *                       "variables": {<allowed template variables>},
 *                       "labels": {<the item's labels>}}],
 *            "omitted": 0,
 *            "labels": {<the labels every item shares>}},
 *  "link": "<deep link of the first item>" | null}
 * }</pre>
 *
 * <p>{@code alert.labels} and {@code items[].labels} (ADR-0010 C-274 (5)) are additive: the schema
 * version stays 1. A test message has empty labels. ADR-0010 C-285 adds, also additively, {@code
 * items[].notice} ({@code after_maintenance}, {@code ack_expired}, {@code escalation}; ADR-0011
 * C-320 adds {@code confirmed_gc_pause}, {@code confirmed_stall}, {@code confirmed_reconnect} on
 * the RESOLVED of an instance alert; or absent), {@code items[].repeat} (the renotification number,
 * absent for 0), {@code alert.escalation_step} (absent for anything but an escalation step) and
 * {@code ack_link} (the acknowledgement dialog, absent for a RESOLVED notice).
 *
 * @param kind lower-case kind
 * @param severity {@code warn} or {@code critical}
 * @param appId the application id, or null
 * @param appName the application name, or null
 * @param env the environment, or null
 * @param title one-line title
 * @param text rendered body
 * @param items the items
 * @param omitted items left out
 * @param link the deep link, or null
 * @param labels the labels every item shares (empty for a test message)
 * @param ackLink the link that opens the acknowledgement dialog of the first item (ADR-0010 C-285
 *     (3)), or null (a RESOLVED notice, a test message)
 * @param escalationStep the escalation step of an escalation notice (C-285 (3)), or null
 */
public record ChannelMessage(
    String kind,
    String severity,
    Integer appId,
    String appName,
    String env,
    String title,
    String text,
    List<AlertNotification.Item> items,
    int omitted,
    String link,
    Map<String, String> labels,
    String ackLink,
    Integer escalationStep) {

  /** The payload schema version (16 §8.4). */
  public static final int SCHEMA_VERSION = 1;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  public ChannelMessage {
    Objects.requireNonNull(kind, "kind");
    items = List.copyOf(items);
    labels = labels == null ? Map.of() : Map.copyOf(labels);
  }

  /** A message without labels. */
  public ChannelMessage(
      String kind,
      String severity,
      Integer appId,
      String appName,
      String env,
      String title,
      String text,
      List<AlertNotification.Item> items,
      int omitted,
      String link) {
    this(kind, severity, appId, appName, env, title, text, items, omitted, link, Map.of());
  }

  /** A message without an acknowledgement link (before ADR-0010 C-285). */
  public ChannelMessage(
      String kind,
      String severity,
      Integer appId,
      String appName,
      String env,
      String title,
      String text,
      List<AlertNotification.Item> items,
      int omitted,
      String link,
      Map<String, String> labels) {
    this(
        kind, severity, appId, appName, env, title, text, items, omitted, link, labels, null, null);
  }

  /** The message of an engine notification. */
  public static ChannelMessage of(AlertNotification n) {
    String link = n.items().isEmpty() ? null : n.items().get(0).variables().get("link");
    String ack =
        n.kind() == AlertNotification.Kind.RESOLVED || n.items().isEmpty()
            ? null
            : n.items().get(0).variables().get("ack_link");
    return new ChannelMessage(
        n.kind().name().toLowerCase(Locale.ROOT),
        n.group().severity().wire(),
        n.group().appId(),
        n.group().appName(),
        n.group().env(),
        n.title(),
        n.body(),
        n.items(),
        n.omitted(),
        link,
        n.commonLabels(),
        ack,
        n.escalationStep());
  }

  /** The message of a test send ({@code POST /alerts/channels/{id}/test}). */
  public static ChannelMessage test(String channelName, String link) {
    return new ChannelMessage(
        "test",
        "warn",
        null,
        null,
        null,
        "Argos test notification",
        "This is a test notification of the channel \"" + channelName + "\". No alert is firing.",
        List.of(),
        0,
        link,
        Map.of());
  }

  /** The event id of the sample item ({@link #sample}). */
  public static final UUID SAMPLE_EVENT_ID =
      UUID.fromString("00000000-0000-4000-8000-000000000001");

  /** The rule id of the sample item ({@link #sample}). */
  public static final UUID SAMPLE_RULE_ID = UUID.fromString("00000000-0000-4000-8000-000000000002");

  /** The time of the sample item ({@link #sample}). */
  public static final Instant SAMPLE_AT = Instant.parse("2026-01-01T00:00:00Z");

  /**
   * The test message of the channel types of ADR-0011 C-315 (12 §5.14.2 "시험 전송은 고정 견본 값"): kind
   * {@code test} with one item of fixed sample values, so that a Teams card, a Telegram text, an
   * SNMP trap and a templated body look as a real notification does. Also the values of {@code POST
   * /alerts/channels/template-preview}.
   *
   * @param channelName the channel's name, or null (preview)
   * @param publicUrl {@code argos.web.public-url}, or null: the links are left out
   */
  public static ChannelMessage sample(String channelName, String publicUrl) {
    String base = publicUrl == null ? null : publicUrl.replaceAll("/+$", "");
    String link = base == null ? null : base + "/alerts";
    String ack = base == null ? null : base + "/alerts?alert=" + SAMPLE_EVENT_ID + "&action=ack";
    Map<String, String> v = new LinkedHashMap<>();
    v.put("app", "sample-app");
    v.put("env", "prod");
    v.put("instance", "sample-app-1");
    v.put("service", "GET /api/orders");
    v.put("host", "app-host-1");
    v.put("metric", "response_time_p95");
    v.put("value", "1520 ms");
    v.put("threshold", "1000 ms");
    v.put("severity", "warn");
    v.put("duration", "5m");
    v.put("started_at", "2026-01-01 00:00:00 +00:00");
    v.put("rule", "Sample alert rule");
    if (link != null) {
      v.put("link", link);
      v.put("ack_link", ack);
    }
    AlertNotification.Item item =
        new AlertNotification.Item(
            SAMPLE_EVENT_ID,
            SAMPLE_RULE_ID,
            AlertNotification.Kind.FIRING,
            AlertNotification.Severity.WARN,
            SAMPLE_AT,
            v,
            "Sample alert rule: response_time_p95 1520 ms above 1000 ms on sample-app-1"
                + " (test notification)",
            Map.of("team", "sample"));
    String text =
        channelName == null
            ? "This is a sample notification. No alert is firing."
            : "This is a test notification of the channel \""
                + channelName
                + "\". No alert is firing.";
    return new ChannelMessage(
        "test",
        "warn",
        null,
        "sample-app",
        "prod",
        "Argos test notification",
        text,
        List.of(item),
        0,
        link,
        Map.of("team", "sample"),
        ack,
        null);
  }

  /** The webhook JSON body (UTF-8). */
  public byte[] webhookJson() {
    ObjectNode root = JSON.createObjectNode();
    root.put("schema_version", SCHEMA_VERSION);
    ObjectNode alert = root.putObject("alert");
    alert.put("kind", kind);
    alert.put("severity", severity);
    if (appId == null) {
      alert.putNull("app");
    } else {
      ObjectNode app = alert.putObject("app");
      app.put("id", appId);
      app.put("name", appName);
    }
    if (env == null) {
      alert.putNull("env");
    } else {
      alert.put("env", env);
    }
    alert.put("title", title);
    alert.put("text", text);
    ArrayNode array = alert.putArray("items");
    for (AlertNotification.Item item : items) {
      ObjectNode i = array.addObject();
      i.put("event_id", item.eventId().toString());
      i.put("rule_id", item.ruleId().toString());
      i.put("kind", item.kind().name().toLowerCase(Locale.ROOT));
      i.put("severity", item.severity().wire());
      i.put("at", iso(item.at()));
      i.put("message", item.message());
      ObjectNode variables = i.putObject("variables");
      for (Map.Entry<String, String> v : item.variables().entrySet()) {
        if (AlertNotification.VARIABLES.contains(v.getKey())) {
          variables.put(v.getKey(), v.getValue());
        }
      }
      ObjectNode itemLabels = i.putObject("labels");
      new TreeMap<>(item.labels()).forEach(itemLabels::put);
      if (item.notice() != null) {
        i.put("notice", item.notice());
      }
      if (item.repeat() > 0) {
        i.put("repeat", item.repeat());
      }
    }
    if (escalationStep != null) {
      alert.put("escalation_step", escalationStep.intValue());
    }
    alert.put("omitted", omitted);
    ObjectNode common = alert.putObject("labels");
    new TreeMap<>(labels).forEach(common::put);
    if (link == null) {
      root.putNull("link");
    } else {
      root.put("link", link);
    }
    if (ackLink != null) {
      root.put("ack_link", ackLink);
    }
    return JSON.writeValueAsString(root).getBytes(StandardCharsets.UTF_8);
  }

  /**
   * The Slack incoming webhook body: {@code {"text": ...}} with {@code &}, {@code <} and {@code >}
   * escaped as Slack requires, the link as {@code <url|Open in Argos>}.
   */
  public byte[] slackJson() {
    StringBuilder sb = new StringBuilder();
    sb.append('*').append(slackEscape(title)).append("*\n").append(slackEscape(text));
    if (link != null && link.indexOf('|') < 0 && link.indexOf('>') < 0) {
      sb.append("\n<").append(slackEscape(link)).append("|Open in Argos>");
    }
    if (ackLink != null && ackLink.indexOf('|') < 0 && ackLink.indexOf('>') < 0) {
      sb.append("  <").append(slackEscape(ackLink)).append("|Acknowledge>");
    }
    ObjectNode root = JSON.createObjectNode();
    root.put("text", sb.toString());
    return JSON.writeValueAsString(root).getBytes(StandardCharsets.UTF_8);
  }

  /** The mail subject: {@code [Argos] <title>}, one line. */
  public String mailSubject() {
    return "[Argos] " + oneLine(title);
  }

  /** The mail body (plain text). */
  public String mailBody() {
    StringBuilder sb = new StringBuilder(text);
    if (omitted > 0 && !text.contains("more")) {
      sb.append("\n\n... and ").append(omitted).append(" more");
    }
    if (link != null) {
      sb.append("\n\n").append(link);
    }
    if (ackLink != null) {
      sb.append("\n\nAcknowledge: ").append(ackLink);
    }
    sb.append("\n\n-- \nSent by Argos APM\n");
    return sb.toString();
  }

  private static String slackEscape(String s) {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  static String oneLine(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      sb.append(Character.isISOControl(c) ? ' ' : c);
    }
    String out = sb.toString().strip();
    return out.length() > 200 ? out.substring(0, 200) : out;
  }

  private static String iso(Instant at) {
    return at.truncatedTo(ChronoUnit.MILLIS).toString();
  }
}
