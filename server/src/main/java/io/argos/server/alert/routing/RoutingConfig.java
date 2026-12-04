/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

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
    List<InhibitionRule> rules = inhibitionsTargeting(labels);
    if (rules.isEmpty()) {
      return Optional.empty();
    }
    for (InhibitionRule r : rules) {
      for (ActiveAlertLabels a : active) {
        if (a.key().equals(selfKey) || a.eventId() == null) {
          continue;
        }
        if (r.inhibits(a.labels(), labels)) {
          return Optional.of(new Inhibition(a, r));
        }
      }
    }
    return Optional.empty();
  }
}
