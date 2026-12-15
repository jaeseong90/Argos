/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.api;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * One notification the alert engine hands to the delivery side (12 §5.4 grouping, §5.5; WO-25 plan
 * §3.2): the items of one group ({@code app}, {@code env}, {@code severity}), at most {@link
 * #MAX_ITEMS} of them plus the count of the ones left out ("and N more"), with their template
 * variables, the rendered title and body, and the channels to deliver to.
 *
 * <p>Only the allowed template variables ({@link #VARIABLES}, SEC-39, 14 §4.13) are in an item's
 * map; collected raw text (SQL, exception messages, URLs, user ids) is never a variable. The values
 * are plain text: a channel escapes them for its format (JSON, Slack mrkdwn, mail).
 *
 * @param group the group key
 * @param kind why the notification is sent
 * @param items the items, at most {@link #MAX_ITEMS}, oldest first
 * @param omitted how many further items of the group window were left out ("and N more")
 * @param title rendered one-line title (mail subject, Slack header)
 * @param body rendered body (one rendered message per item, then "and N more")
 * @param recipients the channels to deliver to
 * @param eventIds the {@code alert_events.id} of every item, the left-out ones included
 * @param policyId the notification policy whose channels these are (ADR-0010 C-274 (5), {@code
 *     notification_deliveries.policy_id}), or null for the rule's own channels
 * @param escalationStep the escalation step 1 to 3 this notification delivers (ADR-0010 C-285 (3),
 *     {@code notification_deliveries.escalation_step}), or null for every other notification
 */
public record AlertNotification(
    Group group,
    Kind kind,
    List<Item> items,
    int omitted,
    String title,
    String body,
    Recipients recipients,
    List<UUID> eventIds,
    UUID policyId,
    Integer escalationStep) {

  /** Items per notification (12 §5.4). */
  public static final int MAX_ITEMS = 20;

  /**
   * The allowed template variables, in the order of 12 §5.5 (SEC-39). {@code started_at} is in
   * {@code argos.server.timezone} with its UTC offset; {@code link} is the 14 §6 deep link; {@code
   * ack_link} opens the alert's acknowledgement dialog ({@code /alerts?alert=<id>&action=ack},
   * ADR-0010 C-285 (3)), absent on a RESOLVED notice. {@code group} is the group of a {@code
   * metric_query} alert ({@code key=value, ...}, ADR-0011 C-295 (3)), absent for every other alert;
   * for such an alert {@code metric} is the queried metric's name.
   */
  public static final Set<String> VARIABLES =
      Set.of(
          "app",
          "env",
          "instance",
          "service",
          "host",
          "metric",
          "value",
          "threshold",
          "severity",
          "duration",
          "started_at",
          "link",
          "runbook",
          "rule",
          "ack_link",
          "group");

  /** Validates and copies. */
  public AlertNotification {
    Objects.requireNonNull(group, "group");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(recipients, "recipients");
    items = List.copyOf(items);
    if (items.isEmpty() || items.size() > MAX_ITEMS) {
      throw new IllegalArgumentException("1.." + MAX_ITEMS + " items, got " + items.size());
    }
    if (omitted < 0) {
      throw new IllegalArgumentException("omitted < 0");
    }
    Objects.requireNonNull(title, "title");
    Objects.requireNonNull(body, "body");
    eventIds = List.copyOf(eventIds);
  }

  /** A notification to the rule's own channels (no policy). */
  public AlertNotification(
      Group group,
      Kind kind,
      List<Item> items,
      int omitted,
      String title,
      String body,
      Recipients recipients,
      List<UUID> eventIds) {
    this(group, kind, items, omitted, title, body, recipients, eventIds, null, null);
  }

  /** A notification that is not an escalation step. */
  public AlertNotification(
      Group group,
      Kind kind,
      List<Item> items,
      int omitted,
      String title,
      String body,
      Recipients recipients,
      List<UUID> eventIds,
      UUID policyId) {
    this(group, kind, items, omitted, title, body, recipients, eventIds, policyId, null);
  }

  /**
   * The labels every item has with the same value (ADR-0010 C-274 (5), webhook {@code
   * alert.labels}), in the order of the first item.
   */
  public Map<String, String> commonLabels() {
    Map<String, String> out = new LinkedHashMap<>(items.get(0).labels());
    for (Item i : items) {
      out.entrySet().removeIf(e -> !e.getValue().equals(i.labels().get(e.getKey())));
    }
    return Collections.unmodifiableMap(out);
  }

  /** Why a notification is sent. */
  public enum Kind {
    /** A rule started firing (PENDING or OK to FIRING). */
    FIRING,
    /** A firing (or acknowledged) alert resolved: always sent (12 §5.4). */
    RESOLVED,
    /** Still firing after {@code renotify_interval} (never while acknowledged). */
    RENOTIFY,
    /** The severity of a firing alert rose (warn to critical): sent at once. */
    ESCALATED,
    /**
     * A server self alert ({@code channel_failure}, 12 §5.5): goes to every enabled channel except
     * the failing one ({@link Recipients#allEnabledExcept}).
     */
    SELF
  }

  /** Severity of an alert (two levels, 12 §5.4). */
  public enum Severity {
    /** Warning level. */
    WARN,
    /** Critical level. */
    CRITICAL;

    /** The API and stored value ({@code warn}, {@code critical}). */
    public String wire() {
      return this == WARN ? "warn" : "critical";
    }
  }

  /**
   * The group key: one application environment and severity (12 §5.4).
   *
   * @param appId {@code apps.id}, or null for a server self alert
   * @param appName the application's name (untrusted text), or null for a server self alert
   * @param env the environment, or null when the rule applies to every environment
   * @param severity the severity
   */
  public record Group(Integer appId, String appName, String env, Severity severity) {

    /** Validates. */
    public Group {
      Objects.requireNonNull(severity, "severity");
    }
  }

  /**
   * One alert of a notification.
   *
   * @param eventId the {@code alert_events.id} of the transition
   * @param ruleId the rule ({@code alert_rules.id})
   * @param kind the transition of this item
   * @param severity the item's severity
   * @param at server time of the transition
   * @param variables the allowed template variables ({@link #VARIABLES}) with their values; a
   *     variable without a value is absent
   * @param message the rule's rendered message template for this item
   * @param labels the item's labels (ADR-0010 C-274 (1): built-in labels and the rule's own), empty
   *     when unknown
   * @param notice what kind of notice this item is beyond its transition (ADR-0010 C-285): {@link
   *     #NOTICE_AFTER_MAINTENANCE}, {@link #NOTICE_ACK_EXPIRED}, {@link #NOTICE_ESCALATION}, or
   *     null
   * @param repeat the renotification number of a RENOTIFY item ("repeat #n", C-285 (3)), 0 for
   *     every other item
   * @param escalationStep the escalation step (1 to 3) of an escalation notice, or null
   * @param target what an alert of no application is about, for the title (ADR-0011 C-341 (3)): the
   *     group values of a metric query unit such as a host or a Kafka cluster, at most {@value
   *     #MAX_TARGET_CHARS} characters; null for an application's alert and a server self alert
   */
  public record Item(
      UUID eventId,
      UUID ruleId,
      Kind kind,
      Severity severity,
      Instant at,
      Map<String, String> variables,
      String message,
      Map<String, String> labels,
      String notice,
      int repeat,
      Integer escalationStep,
      String target) {

    /** The longest {@link #target}. */
    public static final int MAX_TARGET_CHARS = 120;

    private static final java.util.regex.Pattern CONTROL =
        java.util.regex.Pattern.compile("[\\p{Cntrl}\\u2028\\u2029]+");

    /** A still firing alert after its maintenance window ended (C-285 (2)). */
    public static final String NOTICE_AFTER_MAINTENANCE = "after_maintenance";

    /** An acknowledgement expired while the alert was still firing (C-285 (4)). */
    public static final String NOTICE_ACK_EXPIRED = "ack_expired";

    /** An escalation step: nobody acknowledged or resolved the alert in time (C-285 (3)). */
    public static final String NOTICE_ESCALATION = "escalation";

    /**
     * RESOLVED of an instance alert: the recovering heartbeat reported a GC pause covering the gap
     * (12 §4.2 {@code confirmed_cause gc_pause}, ADR-0011 C-320).
     */
    public static final String NOTICE_CONFIRMED_GC_PAUSE = "confirmed_gc_pause";

    /** RESOLVED of an instance alert: a stall of the agent's watch tick covered the gap. */
    public static final String NOTICE_CONFIRMED_STALL = "confirmed_stall";

    /** RESOLVED of an instance alert: the agent came back with a new session. */
    public static final String NOTICE_CONFIRMED_RECONNECT = "confirmed_reconnect";

    /**
     * The notice of a RESOLVED instance alert for a recovery's {@code confirmed_cause} ({@code
     * gc_pause}, {@code stall}, {@code reconnect}); null for {@code unknown} or none.
     */
    public static String confirmedNotice(String confirmedCause) {
      if (confirmedCause == null) {
        return null;
      }
      return switch (confirmedCause) {
        case "gc_pause" -> NOTICE_CONFIRMED_GC_PAUSE;
        case "stall" -> NOTICE_CONFIRMED_STALL;
        case "reconnect" -> NOTICE_CONFIRMED_RECONNECT;
        default -> null;
      };
    }

    /** Validates and copies; refuses a variable outside {@link #VARIABLES}. */
    public Item {
      Objects.requireNonNull(eventId, "eventId");
      Objects.requireNonNull(ruleId, "ruleId");
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(severity, "severity");
      Objects.requireNonNull(at, "at");
      Map<String, String> copy = new LinkedHashMap<>();
      for (Map.Entry<String, String> e : variables.entrySet()) {
        if (!VARIABLES.contains(e.getKey())) {
          throw new IllegalArgumentException("not an allowed template variable: " + e.getKey());
        }
        if (e.getValue() != null) {
          copy.put(e.getKey(), e.getValue());
        }
      }
      variables = Collections.unmodifiableMap(copy);
      Objects.requireNonNull(message, "message");
      labels = labels == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(labels));
      if (repeat < 0) {
        throw new IllegalArgumentException("repeat < 0");
      }
      if (target != null) {
        // Collected values (host, topic names): one line, no control characters (mail subjects).
        target = CONTROL.matcher(target).replaceAll(" ").strip();
        if (target.isEmpty()) {
          target = null;
        } else if (target.length() > MAX_TARGET_CHARS) {
          target = target.substring(0, MAX_TARGET_CHARS - 3) + "...";
        }
      }
    }

    /** An item without a target (an application's alert or a server self alert). */
    public Item(
        UUID eventId,
        UUID ruleId,
        Kind kind,
        Severity severity,
        Instant at,
        Map<String, String> variables,
        String message,
        Map<String, String> labels,
        String notice,
        int repeat,
        Integer escalationStep) {
      this(
          eventId,
          ruleId,
          kind,
          severity,
          at,
          variables,
          message,
          labels,
          notice,
          repeat,
          escalationStep,
          null);
    }

    /** An item without labels. */
    public Item(
        UUID eventId,
        UUID ruleId,
        Kind kind,
        Severity severity,
        Instant at,
        Map<String, String> variables,
        String message) {
      this(eventId, ruleId, kind, severity, at, variables, message, Map.of());
    }

    /** An item of a plain transition (no notice). */
    public Item(
        UUID eventId,
        UUID ruleId,
        Kind kind,
        Severity severity,
        Instant at,
        Map<String, String> variables,
        String message,
        Map<String, String> labels) {
      this(eventId, ruleId, kind, severity, at, variables, message, labels, null, 0, null);
    }
  }

  /**
   * The targets of a notification: either the listed channel ids and user e-mails, or every enabled
   * channel except one (a server self alert about that channel, 12 §5.5).
   *
   * <p>A channel or a user is listed once; its attribution is the first one given (ADR-0010 C-284
   * (5): the final targets are the rule's channels, the policy targets, the owning teams' targets
   * and the personal subscriptions, each channel and each user once).
   *
   * @param channelIds the channels ({@code notification_channels.id}), deduplicated, in order
   * @param allEnabledExcept when not null: every enabled channel except this one ({@code
   *     channelIds} and {@code users} are then empty)
   * @param channelTeams the team a listed channel was added for (a team's notification settings),
   *     absent for the channel of a rule or a policy
   * @param users the users to send an e-mail to, deduplicated by user, in order
   */
  public record Recipients(
      List<UUID> channelIds,
      UUID allEnabledExcept,
      Map<UUID, UUID> channelTeams,
      List<UserTarget> users) {

    /** Validates and copies. */
    public Recipients {
      List<UUID> distinct = new ArrayList<>();
      for (UUID id : channelIds) {
        if (!distinct.contains(Objects.requireNonNull(id, "channel id"))) {
          distinct.add(id);
        }
      }
      channelIds = List.copyOf(distinct);
      Map<UUID, UUID> teams = new LinkedHashMap<>();
      if (channelTeams != null) {
        channelTeams.forEach(
            (channel, team) -> {
              if (channel != null && team != null && distinct.contains(channel)) {
                teams.put(channel, team);
              }
            });
      }
      channelTeams = Collections.unmodifiableMap(teams);
      List<UserTarget> people = new ArrayList<>();
      if (users != null) {
        for (UserTarget u : users) {
          Objects.requireNonNull(u, "user target");
          if (people.stream().noneMatch(p -> p.userId().equals(u.userId()))) {
            people.add(u);
          }
        }
      }
      users = List.copyOf(people);
      if (allEnabledExcept != null && (!channelIds.isEmpty() || !users.isEmpty())) {
        throw new IllegalArgumentException("channelIds must be empty with allEnabledExcept");
      }
    }

    /** Channels only. */
    public Recipients(List<UUID> channelIds, UUID allEnabledExcept) {
      this(channelIds, allEnabledExcept, Map.of(), List.of());
    }

    /** The listed channels. */
    public static Recipients of(List<UUID> channelIds) {
      return new Recipients(channelIds, null);
    }

    /** The listed channels (with the teams some were added for) and users. */
    public static Recipients of(
        List<UUID> channelIds, Map<UUID, UUID> channelTeams, List<UserTarget> users) {
      return new Recipients(channelIds, null, channelTeams, users);
    }

    /** Every enabled channel except {@code channelId}. */
    public static Recipients allEnabledExcept(UUID channelId) {
      return new Recipients(List.of(), Objects.requireNonNull(channelId, "channelId"));
    }

    /** Whether nothing would be delivered (no channel or user listed and no "all except"). */
    public boolean isEmpty() {
      return channelIds.isEmpty() && users.isEmpty() && allEnabledExcept == null;
    }

    /**
     * These targets followed by those of {@code other} that are not here yet (the first attribution
     * of a channel or a user stays).
     */
    public Recipients plus(Recipients other) {
      if (other == null || other.isEmpty()) {
        return this;
      }
      if (allEnabledExcept != null || other.allEnabledExcept != null) {
        throw new IllegalArgumentException("an \"all except\" recipient set cannot be merged");
      }
      List<UUID> ch = new ArrayList<>(channelIds);
      Map<UUID, UUID> teams = new LinkedHashMap<>(channelTeams);
      for (UUID c : other.channelIds) {
        if (!ch.contains(c)) {
          ch.add(c);
          UUID team = other.channelTeams.get(c);
          if (team != null) {
            teams.put(c, team);
          }
        }
      }
      List<UserTarget> people = new ArrayList<>(users);
      people.addAll(other.users);
      return new Recipients(ch, null, teams, people);
    }
  }

  /**
   * One user to send an e-mail to (ADR-0010 C-284 (5), (6)). The address is not here: the delivery
   * side reads it at the send and checks again that the user may see the alert's application.
   *
   * @param userId the user ({@code users.id})
   * @param teamId the team the user is notified as a member of (a team's member e-mail), or null
   *     for the user itself (a policy's user target or a personal subscription)
   */
  public record UserTarget(UUID userId, UUID teamId) {

    /** Validates. */
    public UserTarget {
      Objects.requireNonNull(userId, "userId");
    }

    /** {@code notification_deliveries.target_kind}: {@code team} or {@code user}. */
    public String targetKind() {
      return teamId == null ? "user" : "team";
    }

    /** {@code notification_deliveries.target_id}: the team or the user. */
    public UUID targetId() {
      return teamId == null ? userId : teamId;
    }
  }
}
