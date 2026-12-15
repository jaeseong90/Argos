/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Group;
import io.argos.server.alert.api.AlertNotification.Item;
import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Recipients;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.alert.metric.MetricQueries;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Groups notifications with the leading-edge rule of the WO-25 plan §3.3 (PM question 1): when the
 * group has no open window, an item is sent at once and a window of {@code
 * argos.alert.group-window} (30 s) opens; items that arrive while it is open are sent together when
 * it closes, at most {@value AlertNotification#MAX_ITEMS} items plus "and N more". So a condition
 * met at an evaluation is requested within the evaluation interval (N-23: 30 s), and a burst
 * becomes one message.
 *
 * <p>The group of the rule's own channels is (application, environment, severity) (12 §5.4, F-S17
 * S). The channels a notification policy adds are grouped per policy by its {@code group_by} labels
 * (ADR-0010 C-274 (2); default app, env, severity): {@link GroupKey}. A window whose items differ
 * in application, environment or severity carries the common values only (the highest severity).
 *
 * <p>User e-mails (ADR-0010 C-284 (5), (6)) always go to windows of one application, so the
 * delivery side checks one application per recipient: the users of the owning teams and the
 * personal subscriptions share the rule's own window (application, environment, severity); a
 * policy's users get a window of the policy's {@code group_by} values plus the application ({@link
 * GroupKey#people}).
 *
 * <p>Not thread-safe: the alert engine's thread only.
 */
public final class Grouper {

  private final long windowMs;
  private final Map<GroupKey, Window> windows = new LinkedHashMap<>();

  public Grouper(Duration window) {
    this.windowMs = Math.max(0, window.toMillis());
  }

  /**
   * The key of a group window.
   *
   * @param policyId the policy whose channels the window collects, or null for the rules' own
   * @param values the group values (application id, environment and severity for the rules' own;
   *     the {@code group_by} label values of a policy, empty text for an absent label)
   */
  public record GroupKey(UUID policyId, List<String> values) {

    /** Copies. */
    public GroupKey {
      values = Collections.unmodifiableList(new ArrayList<>(values));
    }

    /** The key of the rules' own channels: (application, environment, severity). */
    public static GroupKey direct(Group group) {
      return new GroupKey(
          null,
          List.of(
              Objects.toString(group.appId(), ""),
              Objects.toString(group.env(), ""),
              group.severity().wire()));
    }

    /** The key of a policy grouping by {@code groupBy} over {@code labels}. */
    public static GroupKey policy(UUID policyId, List<String> groupBy, Map<String, String> labels) {
      List<String> v = new ArrayList<>(groupBy.size());
      for (String label : groupBy) {
        v.add(Objects.toString(labels.get(label), ""));
      }
      return new GroupKey(Objects.requireNonNull(policyId, "policyId"), v);
    }

    /**
     * The key of a policy's user e-mails (C-284 (5)): its {@code group_by} values plus the
     * application, so such a window never mixes applications.
     */
    public static GroupKey people(
        UUID policyId, List<String> groupBy, Map<String, String> labels, Integer appId) {
      List<String> v = new ArrayList<>(policy(policyId, groupBy, labels).values());
      v.add("people");
      v.add(Objects.toString(appId, ""));
      return new GroupKey(policyId, v);
    }
  }

  /**
   * Offers one item to the group of the rules' own channels.
   *
   * @param channels the item's channels (its severity's channels of the rule)
   * @return the notification to send now (leading edge), or null when the item waits for the
   *     window's end
   */
  public AlertNotification offer(Group group, Item item, List<UUID> channels, long nowMs) {
    return offer(GroupKey.direct(group), group, item, channels, nowMs);
  }

  /**
   * Offers one item to the window of {@code key}.
   *
   * @param group the item's application, environment and severity (title and webhook fields)
   * @param channels the channels of this window for the item
   * @return the notification to send now (leading edge), or null when the item waits
   */
  public AlertNotification offer(
      GroupKey key, Group group, Item item, List<UUID> channels, long nowMs) {
    return offer(key, group, item, Recipients.of(channels), nowMs);
  }

  /**
   * Offers one item with its channels and users (C-284 (5)) to the window of {@code key}.
   *
   * @param recipients the targets of this window for the item
   * @return the notification to send now (leading edge), or null when the item waits
   */
  public AlertNotification offer(
      GroupKey key, Group group, Item item, Recipients recipients, long nowMs) {
    Window w = windows.get(key);
    if (w != null && w.endsMs > nowMs) {
      w.add(group, item, recipients);
      return null;
    }
    windows.put(key, new Window(nowMs + windowMs));
    return build(group, key.policyId(), List.of(item), recipients, server(group));
  }

  /** The notifications of the windows that closed at {@code nowMs}, in group order. */
  public List<AlertNotification> flush(long nowMs) {
    List<AlertNotification> out = new ArrayList<>();
    for (Iterator<Map.Entry<GroupKey, Window>> it = windows.entrySet().iterator(); it.hasNext(); ) {
      Map.Entry<GroupKey, Window> e = it.next();
      Window w = e.getValue();
      if (w.endsMs > nowMs) {
        continue;
      }
      it.remove();
      if (!w.items.isEmpty()) {
        out.add(build(w.group, e.getKey().policyId(), w.items, w.recipients, w.server));
      }
    }
    return out;
  }

  /** Groups with an open window. */
  public int openWindows() {
    return windows.size();
  }

  /**
   * The notification of {@code items} (oldest first): at most 20 of them plus the count left out.
   */
  static AlertNotification build(Group group, List<Item> items, List<UUID> channels) {
    return build(group, null, items, Recipients.of(channels), server(group));
  }

  private static AlertNotification build(
      Group group, UUID policyId, List<Item> items, Recipients recipients, boolean server) {
    List<Item> shown =
        items.size() > AlertNotification.MAX_ITEMS
            ? items.subList(0, AlertNotification.MAX_ITEMS)
            : items;
    int omitted = items.size() - shown.size();
    Kind kind = shown.get(0).kind();
    for (Item i : items) {
      if (rank(i.kind()) > rank(kind)) {
        kind = i.kind();
      }
    }
    StringBuilder body = new StringBuilder();
    for (Item i : shown) {
      if (body.length() > 0) {
        body.append('\n');
      }
      body.append(i.message());
    }
    if (omitted > 0) {
      body.append('\n').append("and ").append(omitted).append(" more");
    }
    List<UUID> eventIds = new ArrayList<>();
    for (Item i : items) {
      eventIds.add(i.eventId());
    }
    return new AlertNotification(
        group,
        kind,
        shown,
        omitted,
        title(group, kind, shown, items.size(), server),
        body.toString(),
        recipients,
        eventIds,
        policyId);
  }

  /** The one-line title of a notification of {@code items} (all shown). */
  public static String title(Group group, Kind kind, List<Item> items) {
    return title(group, kind, items, items.size());
  }

  static String title(Group group, Kind kind, List<Item> shown, int total) {
    return title(group, kind, shown, total, server(group));
  }

  /**
   * The one-line title.
   *
   * @param server whether every item is of no application: the title names what the items are about
   *     ({@link Item#target}, at most {@value #TITLE_TARGETS} then "and N more", ADR-0011 C-341
   *     (3)), and "server" for a server self alert (an item without a target)
   */
  static String title(Group group, Kind kind, List<Item> shown, int total, boolean server) {
    StringBuilder t = new StringBuilder("[").append(group.severity().name()).append("] ");
    if (total == 1) {
      Item i = shown.get(0);
      t.append(label(kind, i))
          .append(": ")
          .append(Objects.toString(i.variables().get("rule"), "alert"));
      if (i.repeat() > 0) {
        t.append(" (repeat #").append(i.repeat()).append(')');
      }
    } else {
      t.append(total).append(" alerts");
    }
    Set<String> where = new LinkedHashSet<>();
    if (group.appName() != null) {
      where.add(group.appName());
    }
    if (group.env() != null) {
      where.add(group.env());
    }
    if (server) {
      where.addAll(targets(shown));
    }
    if (!where.isEmpty()) {
      t.append(" - ").append(String.join(" ", where));
    }
    return t.toString();
  }

  /** The most targets a title names. */
  static final int TITLE_TARGETS = 3;

  /**
   * The words of a title of no application (ADR-0011 C-341 (3)): the distinct targets of the shown
   * items, at most {@value #TITLE_TARGETS} then "and N more", and "server" when an item is a server
   * self alert. An infrastructure alert (a host, a Kafka cluster) is not read as a problem of the
   * Argos server.
   */
  static List<String> targets(List<Item> shown) {
    Set<String> names = new LinkedHashSet<>();
    boolean self = false;
    for (Item i : shown) {
      if (i.target() == null) {
        self = true;
      } else {
        names.add(i.target());
      }
    }
    List<String> out = new ArrayList<>(2);
    if (!names.isEmpty()) {
      List<String> named = new ArrayList<>(names);
      int more = named.size() - TITLE_TARGETS;
      if (more > 0) {
        named = named.subList(0, TITLE_TARGETS);
      }
      String text = String.join(", ", named);
      out.add(more > 0 ? text + " and " + more + " more" : text);
    }
    if (self) {
      out.add("server");
    }
    return out;
  }

  /**
   * The target of an alert unit of no application (ADR-0011 C-341 (3), {@link Item#target}): the
   * values of its group in the rule's group-by order joined by " / " (a host, a Kafka cluster, a
   * cluster's consumer group and topic), without the environment (already in the title) and the
   * internal {@code db_entity} id; null for an application's unit and a unit without a group.
   */
  public static String target(Integer appId, Map<String, String> group, List<String> groupBy) {
    if (appId != null || group == null || group.isEmpty()) {
      return null;
    }
    List<String> parts = new ArrayList<>();
    for (Map.Entry<String, String> e : MetricQueries.ordered(group, groupBy).entrySet()) {
      String v = e.getValue();
      if ("env".equals(e.getKey()) || "db_entity".equals(e.getKey()) || v == null || v.isBlank()) {
        continue;
      }
      parts.add(v.strip());
    }
    return parts.isEmpty() ? null : String.join(" / ", parts);
  }

  /**
   * The title word of one item: its notice (ADR-0010 C-285: still firing after maintenance, ACK
   * expired, escalation step n) or its kind.
   */
  static String label(Kind kind, Item i) {
    if (i.notice() == null) {
      return kind.name();
    }
    return switch (i.notice()) {
      case Item.NOTICE_AFTER_MAINTENANCE -> "STILL FIRING AFTER MAINTENANCE";
      case Item.NOTICE_ACK_EXPIRED -> "ACK EXPIRED";
      case Item.NOTICE_ESCALATION ->
          "ESCALATION" + (i.escalationStep() == null ? "" : " " + i.escalationStep());
      // ADR-0011 C-320: the confirmed cause of an instance recovery
      case Item.NOTICE_CONFIRMED_GC_PAUSE -> "RESOLVED (GC PAUSE CONFIRMED)";
      case Item.NOTICE_CONFIRMED_STALL -> "RESOLVED (STALL CONFIRMED)";
      case Item.NOTICE_CONFIRMED_RECONNECT -> "RESOLVED (RECONNECTED)";
      default -> kind.name();
    };
  }

  private static boolean server(Group group) {
    return group.appId() == null;
  }

  /** The common application, environment and the highest severity of two groups. */
  static Group merge(Group a, Group b) {
    boolean sameApp = Objects.equals(a.appId(), b.appId());
    return new Group(
        sameApp ? a.appId() : null,
        sameApp ? a.appName() : null,
        Objects.equals(a.env(), b.env()) ? a.env() : null,
        a.severity() == Severity.CRITICAL || b.severity() == Severity.CRITICAL
            ? Severity.CRITICAL
            : Severity.WARN);
  }

  private static int rank(Kind k) {
    return switch (k) {
      case RESOLVED -> 0;
      case RENOTIFY -> 1;
      case FIRING -> 2;
      case ESCALATED -> 3;
      case SELF -> 4;
    };
  }

  private static final class Window {
    final long endsMs;
    final List<Item> items = new ArrayList<>();
    Recipients recipients = Recipients.of(List.of());
    Group group;
    boolean server = true;

    Window(long endsMs) {
      this.endsMs = endsMs;
    }

    void add(Group g, Item item, Recipients itemRecipients) {
      group = group == null ? g : merge(group, g);
      server &= Grouper.server(g);
      items.add(item);
      recipients = recipients.plus(itemRecipients);
    }
  }
}
