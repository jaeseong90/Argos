/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The notification policies and inhibition rules the alert engine applies (ADR-0010 C-274), an
 * immutable snapshot replaced whole after every change.
 *
 * <p>Routing ({@link #route}): the rule's own channels of the notification's severity first, then
 * the enabled policies from the first position on: a policy whose matchers all hold adds its
 * channels, and evaluation stops there unless the policy continues. A channel is notified once: it
 * counts for the first source that named it (the rule, else the first matched policy). Without
 * policies the result is the rule's channels, as before C-274.
 *
 * <p>People routing ({@link #route(Map, List, Audience, Integer, String, Severity, Kind)}, ADR-0010
 * C-284 (5)): the targets are the rule's channels, then for each matched policy its channels, its
 * teams (each by its notification settings: channels and, with member e-mail on, its members) and
 * its users, then the teams owning the application, then the personal subscriptions. Each channel
 * and each user is a target once, attributed to its first source.
 *
 * @param policies every policy in position order (disabled ones included; routing skips them)
 * @param inhibitions every inhibition rule (disabled ones included)
 */
public record RoutingConfig(List<NotificationPolicy> policies, List<InhibitionRule> inhibitions) {

  /** No policy and no inhibition rule. */
  public static final RoutingConfig EMPTY = new RoutingConfig(List.of(), List.of());

  /** Copies. */
  public RoutingConfig {
    policies = List.copyOf(policies);
    inhibitions = List.copyOf(inhibitions);
  }

  /**
   * One channel of a routed notification.
   *
   * @param channelId the channel
   * @param policyId the policy it came from, or null for the rule's own channels
   */
  public record Target(UUID channelId, UUID policyId) {}

  /**
   * The result of routing one notification.
   *
   * @param matched the matched policies, in evaluation order
   * @param targets the channels, each once, with their source
   */
  public record Route(List<NotificationPolicy> matched, List<Target> targets) {

    /** The matched policy of {@code id}, if any. */
    public Optional<NotificationPolicy> policy(UUID id) {
      for (NotificationPolicy p : matched) {
        if (p.id().equals(id)) {
          return Optional.of(p);
        }
      }
      return Optional.empty();
    }
  }

  /**
   * One target of a notification routed with people (C-284 (5)).
   *
   * @param user true: an e-mail to the user {@code id}; false: the channel {@code id}
   * @param id the channel or the user
   * @param policyId the policy it came from, or null (the rule, an owning team, a subscription)
   * @param teamId the team it was added for (a team's channel or member), or null
   */
  public record Recipient(boolean user, UUID id, UUID policyId, UUID teamId) {

    /**
     * The source kind of the preview: {@code rule}, {@code policy}, {@code team} or {@code
     * subscription}.
     */
    public String source() {
      if (policyId != null) {
        return "policy";
      }
      if (teamId != null) {
        return "team";
      }
      return user ? "subscription" : "rule";
    }
  }

  /**
   * The result of routing one notification with people.
   *
   * @param matched the matched policies, in evaluation order
   * @param recipients every channel and user, each once, with its first source
   */
  public record PeopleRoute(List<NotificationPolicy> matched, List<Recipient> recipients) {

    /** Copies. */
    public PeopleRoute {
      matched = List.copyOf(matched);
      recipients = List.copyOf(recipients);
    }

    /** The matched policy of {@code id}, if any. */
    public Optional<NotificationPolicy> policy(UUID id) {
      for (NotificationPolicy p : matched) {
        if (p.id().equals(id)) {
          return Optional.of(p);
        }
      }
      return Optional.empty();
    }

    /** Whether a recipient came from the policy {@code id}. */
    public boolean hasPolicy(UUID id) {
      for (Recipient r : recipients) {
        if (id.equals(r.policyId())) {
          return true;
        }
      }
      return false;
    }
  }

  /**
   * Routes a notification with {@code labels} whose rule names {@code ruleChannels}, with the teams
   * and subscriptions of {@code audience} (C-284 (5), (6)).
   *
   * @param appId the alert's application, or null for a server self alert (no owning team, no
   *     subscription)
   * @param appGroup the application's group, or null
   * @param severity the notification's severity
   * @param kind the notification's kind (a team or subscription without resolved notices skips a
   *     RESOLVED one)
   */
  public PeopleRoute route(
      Map<String, String> labels,
      List<UUID> ruleChannels,
      Audience audience,
      Integer appId,
      String appGroup,
      Severity severity,
      Kind kind) {
    return route(labels, ruleChannels, audience, appId, appGroup, Set.of(), severity, kind);
  }

  /**
   * {@link #route(Map, List, Audience, Integer, String, Severity, Kind)} with more owning teams:
   * the teams of the entities a {@code metric_query} unit names (ADR-0011 C-337), which receive it
   * like the teams owning an application.
   *
   * @param entityTeams the teams of the unit's entities (empty: none)
   */
  public PeopleRoute route(
      Map<String, String> labels,
      List<UUID> ruleChannels,
      Audience audience,
      Integer appId,
      String appGroup,
      Set<UUID> entityTeams,
      Severity severity,
      Kind kind) {
    Audience people = audience == null ? Audience.EMPTY : audience;
    Collector c = new Collector();
    for (UUID ch : ruleChannels) {
      c.channel(ch, null, null);
    }
    List<NotificationPolicy> matched = new ArrayList<>();
    for (NotificationPolicy p : policies) {
      if (!p.matches(labels)) {
        continue;
      }
      matched.add(p);
      for (UUID ch : p.channels()) {
        c.channel(ch, p.id(), null);
      }
      for (UUID teamId : p.teams()) {
        Audience.Team t = people.team(teamId);
        if (t != null && t.receives(severity, kind)) {
          c.team(t, p.id());
        }
      }
      for (UUID u : p.users()) {
        c.user(u, p.id(), null);
      }
      if (!p.continueMatching()) {
        break;
      }
    }
    for (Audience.Team t : people.owners(appId, appGroup)) {
      if (t.receives(severity, kind)) {
        c.team(t, null);
      }
    }
    for (UUID teamId : entityTeams) {
      Audience.Team t = people.team(teamId);
      if (t != null && t.receives(severity, kind)) {
        c.team(t, null);
      }
    }
    for (UUID u : people.subscribers(appId, appGroup, severity, kind)) {
      c.user(u, null, null);
    }
    return new PeopleRoute(matched, c.out);
  }

  /** Collects targets, each channel and user once. */
  private static final class Collector {
    private final List<Recipient> out = new ArrayList<>();
    private final Set<UUID> channels = new HashSet<>();
    private final Set<UUID> users = new HashSet<>();

    void channel(UUID id, UUID policyId, UUID teamId) {
      if (channels.add(id)) {
        out.add(new Recipient(false, id, policyId, teamId));
      }
    }

    void user(UUID id, UUID policyId, UUID teamId) {
      if (users.add(id)) {
        out.add(new Recipient(true, id, policyId, teamId));
      }
    }

    void team(Audience.Team t, UUID policyId) {
      for (UUID ch : t.channels()) {
        channel(ch, policyId, t.id());
      }
      if (t.memberEmail()) {
        for (UUID m : t.members()) {
          user(m, policyId, t.id());
        }
      }
    }
  }

  /** Routes a notification with {@code labels} whose rule names {@code ruleChannels}. */
  public Route route(Map<String, String> labels, List<UUID> ruleChannels) {
    Map<UUID, UUID> sources = new LinkedHashMap<>();
    List<UUID> order = new ArrayList<>();
    for (UUID c : ruleChannels) {
      if (!sources.containsKey(c)) {
        sources.put(c, null);
        order.add(c);
      }
    }
    List<NotificationPolicy> matched = new ArrayList<>();
    for (NotificationPolicy p : policies) {
      if (!p.matches(labels)) {
        continue;
      }
      matched.add(p);
      for (UUID c : p.channels()) {
        if (!sources.containsKey(c)) {
          sources.put(c, p.id());
          order.add(c);
        }
      }
      if (!p.continueMatching()) {
        break;
      }
    }
    List<Target> targets = new ArrayList<>(order.size());
    for (UUID c : order) {
      targets.add(new Target(c, sources.get(c)));
    }
    return new Route(List.copyOf(matched), List.copyOf(targets));
  }

  /** Whether an enabled policy overrides the renotify interval. */
  public boolean hasRenotifyOverride() {
    for (NotificationPolicy p : policies) {
      if (p.enabled() && p.renotifyInterval() != null) {
        return true;
      }
    }
    return false;
  }

  /** The enabled inhibition rules that have {@code labels} as a target. */
  public List<InhibitionRule> inhibitionsTargeting(Map<String, String> labels) {
    List<InhibitionRule> out = new ArrayList<>();
    for (InhibitionRule r : inhibitions) {
      if (r.targets(labels)) {
        out.add(r);
      }
    }
    return out;
  }

  /**
   * One active alert that may inhibit others.
   *
   * @param key the alert's identity (rule and unit), so an alert never inhibits itself
   * @param eventId its current firing's {@code alert_events.id}
   * @param ruleId its rule
   * @param labels its labels
   */
  public record ActiveAlertLabels(
      String key, UUID eventId, UUID ruleId, Map<String, String> labels) {}

  /**
   * The inhibition of one alert.
   *
   * @param source the inhibiting active alert
   * @param rule the inhibition rule that applies
   */
  public record Inhibition(ActiveAlertLabels source, InhibitionRule rule) {}

  /**
   * The first active alert that inhibits an alert with {@code labels} (rules in their order, active
   * alerts in the given order), or empty.
   *
   * @param selfKey the alert's own key (never its own source), or null for a hypothetical alert
   */
  public Optional<Inhibition> inhibition(
      Map<String, String> labels, String selfKey, List<ActiveAlertLabels> active) {
    return inhibition(labels, selfKey, active, null);
  }

  /**
   * The relation between network devices that the topology inhibition rule {@link
   * InhibitionRule#DEPENDS_ON_ID} requires (docs/24 section 10, PD-4): implemented by network
   * device monitoring from the administrator dependencies; called on the engine thread, so it
   * answers from memory.
   */
  public interface DeviceRelation {

    /**
     * Whether the device with display name {@code device} depends on the device {@code upstream},
     * directly or through at most 8 levels of administrator dependencies.
     */
    boolean dependsOn(String device, String upstream);
  }

  /**
   * As {@link #inhibition(Map, String, List)}; the rule {@link InhibitionRule#DEPENDS_ON_ID}
   * additionally needs the target's {@code device} to depend on the source's {@code device} under
   * {@code relation}, and without a relation it inhibits nothing.
   */
  public Optional<Inhibition> inhibition(
      Map<String, String> labels,
      String selfKey,
      List<ActiveAlertLabels> active,
      @Nullable DeviceRelation relation) {
    List<InhibitionRule> rules = inhibitionsTargeting(labels);
    if (rules.isEmpty()) {
      return Optional.empty();
    }
    for (InhibitionRule r : rules) {
      boolean topology = InhibitionRule.DEPENDS_ON_ID.equals(r.id());
      if (topology && relation == null) {
        continue;
      }
      for (ActiveAlertLabels a : active) {
        if (a.key().equals(selfKey) || a.eventId() == null) {
          continue;
        }
        if (r.inhibits(a.labels(), labels)
            && (!topology || dependsOn(relation, labels, a.labels()))) {
          return Optional.of(new Inhibition(a, r));
        }
      }
    }
    return Optional.empty();
  }

  private static boolean dependsOn(
      @Nullable DeviceRelation relation, Map<String, String> target, Map<String, String> source) {
    String device = target.get("device");
    String upstream = source.get("device");
    return relation != null
        && device != null
        && upstream != null
        && !device.equals(upstream)
        && relation.dependsOn(device, upstream);
  }
}
