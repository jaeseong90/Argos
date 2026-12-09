/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.alert.api.AlertNotification;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Microsoft Teams (12 §5.14.2, ADR-0011 C-315): a Teams Workflows webhook (or a former connector
 * URL) receives one Adaptive Card 1.4 per notification in the message envelope
 *
 * <pre>{@code
 * {"type": "message",
 *  "attachments": [{"contentType": "application/vnd.microsoft.card.adaptive",
 *                   "content": {"type": "AdaptiveCard", "version": "1.4", "body": [...],
 *                               "actions": [...]}}]}
 * }</pre>
 *
 * The card: a title TextBlock colored by severity, a FactSet (application, environment, target,
 * metric, value, threshold, start, severity), at most {@link #MAX_ITEM_LINES} item lines and an
 * "and N more" line, and {@code Action.OpenUrl} buttons for the deep link and the acknowledgement
 * link. Every text is plain: the Markdown characters Teams interprets are escaped with a backslash
 * (16 §8.8); links are buttons only. The body stays within {@link #MAX_BODY_BYTES}: item lines are
 * dropped first, then long texts cut. Only 200 and 202 are success.
 */
public final class TeamsChannel implements NotificationChannel {

  /** Largest body, bytes (Teams accepts 28 KB per message). */
  public static final int MAX_BODY_BYTES = 28 * 1024;

  /** Item lines on a card at most. */
  public static final int MAX_ITEM_LINES = 10;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final DestinationValidator validator;
  private final PinnedHttpClient http;

  public TeamsChannel(DestinationValidator validator, PinnedHttpClient http) {
    this.validator = Objects.requireNonNull(validator, "validator");
    this.http = Objects.requireNonNull(http, "http");
  }

  @Override
  public ChannelType type() {
    return ChannelType.TEAMS;
  }

  @Override
  public Outcome send(OpenChannel channel, ChannelMessage message) throws DeliveryException {
    Destination destination = validator.validate(channel.config().url(), false);
    PinnedHttpClient.HttpResponse response =
        http.exchange(
            destination,
            new PinnedHttpClient.HttpRequest(
                "POST", null, Map.of(), "application/json", card(message), false));
    int status = response.status();
    if (status == 200 || status == 202) {
      return new Outcome(status, response.durationMs());
    }
    if (status >= 200 && status < 300) {
      throw DeliveryException.permanent("unexpected_status", status);
    }
    if (status >= 300 && status < 400) {
      throw DeliveryException.permanent("redirect", status);
    }
    throw DeliveryException.ofStatus("http_status", status, response.retryAfter());
  }

  /** The message envelope with the Adaptive Card of {@code message}, UTF-8, within 28 KB. */
  public static byte[] card(ChannelMessage message) {
    return card(message, MAX_BODY_BYTES);
  }

  /**
   * The card within {@code maxBytes}: item lines are dropped first (counted in the "and N more"
   * line), then long texts cut. Item lines are at most 200 characters each ({@link
   * ChannelMessage#oneLine}), so the 28 KB of {@link #card(ChannelMessage)} is a guard that the
   * unit test exercises with a smaller limit.
   */
  static byte[] card(ChannelMessage message, int maxBytes) {
    int lines = Math.min(MAX_ITEM_LINES, message.items().size());
    byte[] body = card(message, lines, Integer.MAX_VALUE);
    while (body.length > maxBytes && lines > 0) {
      lines--;
      body = card(message, lines, Integer.MAX_VALUE);
    }
    int textCap = 2000;
    while (body.length > maxBytes && textCap > 50) {
      body = card(message, 0, textCap);
      textCap /= 2;
    }
    return body;
  }

  private static byte[] card(ChannelMessage message, int itemLines, int textCap) {
    ObjectNode content = JSON.createObjectNode();
    content.put("type", "AdaptiveCard");
    content.put("version", "1.4");
    ArrayNode body = content.putArray("body");
    ObjectNode title = body.addObject();
    title.put("type", "TextBlock");
    title.put("text", escape(cut(message.title(), Math.min(textCap, 300))));
    title.put("weight", "Bolder");
    title.put("size", "Medium");
    title.put("wrap", true);
    title.put("color", color(message));
    AlertNotification.Item first = message.items().isEmpty() ? null : message.items().get(0);
    if (first != null) {
      ArrayNode facts = body.addObject().put("type", "FactSet").putArray("facts");
      Map<String, String> v = first.variables();
      fact(facts, "Application", v.get("app"), textCap);
      fact(facts, "Environment", v.get("env"), textCap);
      fact(facts, "Target", target(v), textCap);
      fact(facts, "Metric", v.get("metric"), textCap);
      fact(facts, "Value", v.get("value"), textCap);
      fact(facts, "Threshold", v.get("threshold"), textCap);
      fact(facts, "Started", v.get("started_at"), textCap);
      fact(facts, "Severity", first.severity().wire(), textCap);
    } else {
      ObjectNode text = body.addObject();
      text.put("type", "TextBlock");
      text.put("text", escape(cut(message.text(), textCap)));
      text.put("wrap", true);
    }
    for (int i = 0; i < itemLines; i++) {
      AlertNotification.Item item = message.items().get(i);
      ObjectNode line = body.addObject();
      line.put("type", "TextBlock");
      line.put(
          "text",
          escape(
              cut(
                  "["
                      + item.severity().wire().toUpperCase(Locale.ROOT)
                      + "] "
                      + ChannelMessage.oneLine(item.message()),
                  textCap)));
      line.put("wrap", true);
      line.put("spacing", "Small");
    }
    int more = message.items().size() - itemLines + message.omitted();
    if (more > 0 && !message.items().isEmpty()) {
      ObjectNode line = body.addObject();
      line.put("type", "TextBlock");
      line.put("text", "... and " + more + " more");
      line.put("isSubtle", true);
      line.put("wrap", true);
    }
    List<String[]> buttons = new ArrayList<>();
    if (httpUrl(message.link())) {
      buttons.add(new String[] {"Open in Argos", message.link()});
    }
    if (httpUrl(message.ackLink())) {
      buttons.add(new String[] {"Acknowledge", message.ackLink()});
    }
    if (!buttons.isEmpty()) {
      ArrayNode actions = content.putArray("actions");
      for (String[] b : buttons) {
        ObjectNode a = actions.addObject();
        a.put("type", "Action.OpenUrl");
        a.put("title", b[0]);
        a.put("url", b[1]);
      }
    }
    ObjectNode root = JSON.createObjectNode();
    root.put("type", "message");
    ObjectNode attachment = root.putArray("attachments").addObject();
    attachment.put("contentType", "application/vnd.microsoft.card.adaptive");
    attachment.set("content", content);
    return JSON.writeValueAsString(root).getBytes(StandardCharsets.UTF_8);
  }

  private static void fact(ArrayNode facts, String title, String value, int textCap) {
    if (value == null || value.isBlank()) {
      return;
    }
    ObjectNode f = facts.addObject();
    f.put("title", title);
    f.put("value", escape(cut(ChannelMessage.oneLine(value), textCap)));
  }

  private static String target(Map<String, String> v) {
    for (String key : List.of("instance", "service", "host", "group")) {
      String value = v.get(key);
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return null;
  }

  /**
   * {@code Attention} (critical), {@code Warning}, {@code Good} (resolved), {@code Accent} (test).
   */
  static String color(ChannelMessage message) {
    if ("resolved".equals(message.kind())) {
      return "Good";
    }
    if ("test".equals(message.kind()) || "report".equals(message.kind())) {
      return "Accent";
    }
    return "critical".equals(message.severity()) ? "Attention" : "Warning";
  }

  /**
   * Plain text for a TextBlock (16 §8.8): control characters (except line feed) removed and the
   * Markdown characters {@code \ * _ ~ [ ] ( ) # > - + ! | `} escaped with a backslash.
   */
  static String escape(String s) {
    if (s == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(s.length() + 16);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if ((c < 0x20 && c != '\n') || c == 0x7f) {
        continue;
      }
      if ("\\*_~[]()#>-+!|`".indexOf(c) >= 0) {
        sb.append('\\');
      }
      sb.append(c);
    }
    return sb.toString();
  }

  private static String cut(String s, int max) {
    if (s == null) {
      return "";
    }
    return s.codePointCount(0, s.length()) <= max ? s : BodyTemplate.cut(s, max) + "...";
  }

  private static boolean httpUrl(String url) {
    return url != null
        && (url.startsWith("https://") || url.startsWith("http://"))
        && url.length() <= 2048;
  }
}
