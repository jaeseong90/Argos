/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.alert.api.AlertNotification;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Telegram (12 §5.14.2, 16 §8.6, ADR-0011 C-315): {@code POST {api_base}/bot<token>/sendMessage}
 * with {@code {chat_id, text, disable_web_page_preview: true, disable_notification}}, plain text
 * (no {@code parse_mode}: nothing in the text is markup). A warning is sent silently when the
 * channel's {@code silent_warn} is set.
 *
 * <p>The bot token is part of the request path: the path is built only here, for the request line,
 * and never appears in a log line, an exception or a delivery record (16 §8.6). The API address
 * ({@code api_base}, the official server or an own Bot API server) passes the destination
 * validation before every send.
 *
 * <p>Success is HTTP 200 with {@code "ok": true}; the answer is read up to 64 KB, only {@code ok}
 * and on 429 {@code parameters.retry_after} are looked at, then it is dropped.
 */
public final class TelegramChannel implements NotificationChannel {

  /** Longest message text, UTF-16 code units (Telegram's limit). */
  public static final int MAX_TEXT = 4096;

  /** A bot token: {@code <bot id>:<secret>}. */
  public static final Pattern TOKEN = Pattern.compile("[0-9]{1,20}:[A-Za-z0-9_-]{20,128}");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final DestinationValidator validator;
  private final PinnedHttpClient http;

  public TelegramChannel(DestinationValidator validator, PinnedHttpClient http) {
    this.validator = Objects.requireNonNull(validator, "validator");
    this.http = Objects.requireNonNull(http, "http");
  }

  @Override
  public ChannelType type() {
    return ChannelType.TELEGRAM;
  }

  @Override
  public Outcome send(OpenChannel channel, ChannelMessage message) throws DeliveryException {
    ChannelConfig.Telegram t = channel.config().telegram();
    if (t == null || !TOKEN.matcher(t.botToken()).matches()) {
      throw DeliveryException.permanent("secret_unavailable", null);
    }
    Destination destination;
    try {
      destination = validator.validate(t.apiBase(), channel.config().allowHttp());
    } catch (DestinationBlockedException e) {
      throw e.about("api_base");
    }
    String path = destination.uri().getRawPath();
    if (path == null) {
      path = "";
    }
    while (path.endsWith("/")) {
      path = path.substring(0, path.length() - 1);
    }
    String requestTarget = path + "/bot" + t.botToken() + "/sendMessage";
    PinnedHttpClient.HttpResponse response =
        http.exchange(
            destination,
            new PinnedHttpClient.HttpRequest(
                "POST", requestTarget, Map.of(), "application/json", body(t, message), true));
    int status = response.status();
    JsonNode answer = parse(response.body());
    if (status == 200) {
      if (answer != null && answer.path("ok").asBoolean(false)) {
        return new Outcome(status, response.durationMs());
      }
      throw DeliveryException.permanent("telegram_not_ok", status);
    }
    if (status >= 300 && status < 400) {
      throw DeliveryException.permanent("redirect", status);
    }
    Duration retryAfter = response.retryAfter();
    if (status == 429 && answer != null) {
      JsonNode seconds = answer.path("parameters").path("retry_after");
      if (seconds.isIntegralNumber() && seconds.asLong() >= 0) {
        retryAfter = Duration.ofSeconds(Math.min(seconds.asLong(), 86_400L));
      }
    }
    throw DeliveryException.ofStatus("http_status", status, retryAfter);
  }

  /** The {@code sendMessage} JSON of {@code message} (UTF-8). */
  static byte[] body(ChannelConfig.Telegram t, ChannelMessage message) {
    ObjectNode root = JSON.createObjectNode();
    root.put("chat_id", t.chatId());
    root.put("text", text(message));
    root.put("disable_web_page_preview", true);
    root.put("disable_notification", t.silentWarn() && "warn".equals(message.severity()));
    return JSON.writeValueAsString(root).getBytes(StandardCharsets.UTF_8);
  }

  /**
   * The plain text: the title, one line per item (or the text of a message without items), "and N
   * more", the deep link and the acknowledgement link; control characters except line feeds
   * removed; at most {@link #MAX_TEXT} UTF-16 units.
   */
  static String text(ChannelMessage message) {
    StringBuilder sb = new StringBuilder();
    sb.append(clean(ChannelMessage.oneLine(message.title())));
    if (message.items().isEmpty()) {
      sb.append('\n').append(clean(message.text()));
    }
    for (AlertNotification.Item item : message.items()) {
      sb.append('\n')
          .append('[')
          .append(item.severity().wire().toUpperCase(Locale.ROOT))
          .append("] ")
          .append(clean(ChannelMessage.oneLine(item.message())));
    }
    if (message.omitted() > 0) {
      sb.append("\n... and ").append(message.omitted()).append(" more");
    }
    StringBuilder tail = new StringBuilder();
    if (message.link() != null) {
      tail.append("\nOpen in Argos: ").append(clean(message.link()));
    }
    if (message.ackLink() != null) {
      tail.append("\nAcknowledge: ").append(clean(message.ackLink()));
    }
    int room = MAX_TEXT - tail.length();
    String head = sb.toString();
    if (head.length() > room) {
      int end = Math.max(0, room - 4);
      if (end > 0 && Character.isHighSurrogate(head.charAt(end - 1))) {
        end--;
      }
      head = head.substring(0, end) + " ...";
    }
    String out = head + tail;
    return out.length() <= MAX_TEXT ? out : out.substring(0, MAX_TEXT);
  }

  /** Control characters except line feeds removed (16 §8.8: Telegram is plain text). */
  static String clean(String s) {
    if (s == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if ((c < 0x20 && c != '\n')
          || c == 0x7f
          || (c >= '\u202a' && c <= '\u202e')
          || (c >= '\u2066' && c <= '\u2069')) {
        continue;
      }
      sb.append(c);
    }
    return sb.toString();
  }

  private static JsonNode parse(byte[] body) {
    if (body == null || body.length == 0) {
      return null;
    }
    try {
      return JSON.readTree(body);
    } catch (RuntimeException e) {
      return null;
    }
  }
}
