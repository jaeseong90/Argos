/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.alert.api.AlertNotification;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The values of the body template variables (16 §8.8, {@link BodyTemplate#VARIABLES}) for one
 * notification or one of its items ({@code per_item}). Only the allowed template variables of an
 * item (SEC-39) and texts the engine rendered are used; collected raw text never is.
 *
 * <ul>
 *   <li>The SEC-39 variables and {@code labels.<key>}: the item's (the first item's for a whole
 *       notification, with the labels every item shares).
 *   <li>{@code title}: the notification title. {@code text}: a one-line summary (the item's
 *       message; for a notification of several items its title).
 *   <li>{@code kind}: {@code firing}, {@code resolved}, {@code renotify} or {@code test} (an
 *       escalation and a self alert are {@code firing}). {@code state}: {@code firing} or {@code
 *       resolved}. {@code event_id}: the item's event.
 *   <li>{@code items_count}: the items of the notification with the ones left out; {@code omitted}:
 *       the ones left out; {@code items_text}: one line per item ({@code [WARN] <message>}), at
 *       most 2 KiB.
 * </ul>
 */
final class TemplateValues {

  /** Longest {@code items_text}, bytes of UTF-8 (16 §8.8). */
  static final int MAX_ITEMS_TEXT = 2048;

  private TemplateValues() {}

  /** The values of a whole notification. */
  static Map<String, String> of(ChannelMessage message) {
    AlertNotification.Item first = message.items().isEmpty() ? null : message.items().get(0);
    Map<String, String> v = new LinkedHashMap<>();
    if (first != null) {
      v.putAll(first.variables());
      v.put("event_id", first.eventId().toString());
      v.put("state", state(first));
    } else {
      v.put("state", "firing");
    }
    message.labels().forEach((k, value) -> v.put("labels." + k.toLowerCase(Locale.ROOT), value));
    v.put("title", ChannelMessage.oneLine(message.title()));
    v.put(
        "text",
        message.items().size() == 1
            ? ChannelMessage.oneLine(first.message())
            : ChannelMessage.oneLine(message.title()));
    v.put("kind", kind(message.kind()));
    common(message, v);
    return v;
  }

  /** The values of one item of a notification ({@code per_item}). */
  static Map<String, String> of(ChannelMessage message, AlertNotification.Item item) {
    Map<String, String> v = new LinkedHashMap<>(item.variables());
    item.labels().forEach((k, value) -> v.put("labels." + k.toLowerCase(Locale.ROOT), value));
    v.put("event_id", item.eventId().toString());
    v.put("state", state(item));
    v.put("title", ChannelMessage.oneLine(message.title()));
    v.put("text", ChannelMessage.oneLine(item.message()));
    v.put(
        "kind",
        "test".equals(message.kind()) ? "test" : kind(item.kind().name().toLowerCase(Locale.ROOT)));
    common(message, v);
    return v;
  }

  private static void common(ChannelMessage message, Map<String, String> v) {
    v.put("items_count", Integer.toString(message.items().size() + message.omitted()));
    v.put("omitted", Integer.toString(message.omitted()));
    v.put("items_text", itemsText(message.items(), message.omitted()));
  }

  private static String state(AlertNotification.Item item) {
    return item.kind() == AlertNotification.Kind.RESOLVED ? "resolved" : "firing";
  }

  /** The template kind of a message or item kind. */
  static String kind(String kind) {
    return switch (kind) {
      case "resolved", "renotify", "test" -> kind;
      default -> "firing";
    };
  }

  /** One line per item, at most {@link #MAX_ITEMS_TEXT} bytes; the rest as "... and N more". */
  static String itemsText(List<AlertNotification.Item> items, int omitted) {
    StringBuilder sb = new StringBuilder();
    int shown = 0;
    for (AlertNotification.Item item : items) {
      String line =
          "["
              + item.severity().wire().toUpperCase(Locale.ROOT)
              + "] "
              + ChannelMessage.oneLine(item.message());
      int bytes = utf8(sb) + (sb.length() == 0 ? 0 : 1) + utf8(line);
      if (bytes > MAX_ITEMS_TEXT - 32) {
        break;
      }
      if (sb.length() > 0) {
        sb.append('\n');
      }
      sb.append(line);
      shown++;
    }
    int rest = items.size() - shown + omitted;
    if (rest > 0) {
      if (sb.length() > 0) {
        sb.append('\n');
      }
      sb.append("... and ").append(rest).append(" more");
    }
    return sb.toString();
  }

  private static int utf8(CharSequence s) {
    return s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
  }
}
