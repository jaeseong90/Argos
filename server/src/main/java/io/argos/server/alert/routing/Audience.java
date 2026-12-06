/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The people side of alert routing (ADR-0010 C-284 (5), (6)): the teams with their services,
 * members and notification settings, and the personal alert subscriptions. An immutable snapshot
 * the alert engine reads on its thread and replaces whole after a change (or when it is older than
 * the engine's reload interval).
 *
 * <p>The snapshot only decides who is a target. Whether a target user really gets a mail (enabled,
 * not deleted, has an address, may see the application, is still a member of the team) is checked
 * again by the delivery side at the send.
 *
 * @param teams every team by id
 * @param subscriptions every personal subscription, in user and position order
 */
public record Audience(Map<UUID, Team> teams, List<Subscription> subscriptions) {

  /** No team and no subscription. */
  public static final Audience EMPTY = new Audience(Map.of(), List.of());

  /** Copies. */
  public Audience {
    teams = Collections.unmodifiableMap(new LinkedHashMap<>(teams));
    subscriptions = List.copyOf(subscriptions);
  }

  /**
   * One team with its notification settings.
   *
   * @param id the team
   * @param name its name (operator text)
   * @param appIds the applications of its services ({@code team_apps} kind {@code app})
   * @param appGroups the application groups of its services (kind {@code group})
   * @param members its members' user ids
   * @param channels its alert channels, in order
   * @param memberEmail whether every member gets an e-mail
   * @param minSeverity the lowest severity it receives
   * @param includeResolved whether it receives RESOLVED notices
   * @param escalation its escalation steps (at most 2, ADR-0010 C-285 (3))
   */
  public record Team(
      UUID id,
      String name,
      Set<Integer> appIds,
      Set<String> appGroups,
      List<UUID> members,
      List<UUID> channels,
      boolean memberEmail,
      Severity minSeverity,
      boolean includeResolved,
      List<EscalationStep> escalation) {

    /** Validates and copies. */
    public Team {
      Objects.requireNonNull(id, "id");
      appIds = Set.copyOf(appIds);
      appGroups = Set.copyOf(appGroups);
      members = List.copyOf(members);
      channels = List.copyOf(channels);
      minSeverity = minSeverity == null ? Severity.WARN : minSeverity;
      escalation = escalation == null ? List.of() : List.copyOf(escalation);
    }

    /** A team without escalation steps (before C-285). */
    public Team(
        UUID id,
        String name,
        Set<Integer> appIds,
        Set<String> appGroups,
        List<UUID> members,
        List<UUID> channels,
        boolean memberEmail,
        Severity minSeverity,
        boolean includeResolved) {
      this(
          id,
          name,
          appIds,
          appGroups,
          members,
          channels,
          memberEmail,
          minSeverity,
          includeResolved,
          List.of());
    }

    /** Whether the application ({@code appGroup} its group, or null) is one of its services. */
    public boolean owns(Integer appId, String appGroup) {
      if (appId == null) {
        return false;
      }
      return appIds.contains(appId) || (appGroup != null && appGroups.contains(appGroup));
    }

    /** Whether a notification of {@code severity} and {@code kind} reaches the team. */
    public boolean receives(Severity severity, Kind kind) {
      return passes(minSeverity, includeResolved, severity, kind);
    }

    /** Whether the team would reach anyone (a channel, or members with member e-mail on). */
    public boolean reachesAnyone() {
      return !channels.isEmpty() || (memberEmail && !members.isEmpty());
    }
  }

  /** What a personal subscription names. */
  public enum SubscriptionKind {
    /** One application. */
    APP,
    /** Every application of a group. */
    GROUP,
    /** The services of every team of the user. */
    MY_TEAMS;

    /** The stored value. */
    public String wire() {
      return switch (this) {
        case APP -> "app";
        case GROUP -> "group";
        case MY_TEAMS -> "my_teams";
      };
    }

    /** The kind of a stored value, or null. */
    public static SubscriptionKind of(String wire) {
      if (wire == null) {
        return null;
      }
      return switch (wire) {
        case "app" -> APP;
        case "group" -> GROUP;
        case "my_teams" -> MY_TEAMS;
        default -> null;
      };
    }
  }

  /**
   * One personal subscription ("My notifications").
   *
   * @param userId the user
   * @param kind what it names
   * @param appId the application of {@link SubscriptionKind#APP}, else null
   * @param appGroup the group of {@link SubscriptionKind#GROUP}, else null
   * @param minSeverity the lowest severity
   * @param includeResolved whether RESOLVED notices are included
   */
  public record Subscription(
      UUID userId,
      SubscriptionKind kind,
      Integer appId,
      String appGroup,
      Severity minSeverity,
      boolean includeResolved) {

    /** Validates. */
    public Subscription {
      Objects.requireNonNull(userId, "userId");
      Objects.requireNonNull(kind, "kind");
      minSeverity = minSeverity == null ? Severity.WARN : minSeverity;
    }
  }

  /** The teams whose services include the application, by name (then id). */
  public List<Team> owners(Integer appId, String appGroup) {
    if (appId == null || teams.isEmpty()) {
      return List.of();
    }
    List<Team> out = new ArrayList<>();
    for (Team t : teams.values()) {
      if (t.owns(appId, appGroup)) {
        out.add(t);
      }
    }
    out.sort(
        Comparator.comparing(
                (Team t) -> Objects.toString(t.name(), ""), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(Team::id));
    return out;
  }

  /**
   * The users whose subscriptions take a notification of the application ({@code appGroup} its
   * group) with {@code severity} and {@code kind}, each once, in subscription order. A server self
   * alert ({@code appId} null) matches no subscription.
   */
  public List<UUID> subscribers(Integer appId, String appGroup, Severity severity, Kind kind) {
    if (appId == null || subscriptions.isEmpty()) {
      return List.of();
    }
    Set<UUID> out = new LinkedHashSet<>();
    for (Subscription s : subscriptions) {
      if (out.contains(s.userId())
          || !passes(s.minSeverity(), s.includeResolved(), severity, kind)) {
        continue;
      }
      boolean match =
          switch (s.kind()) {
            case APP -> appId.equals(s.appId());
            case GROUP -> appGroup != null && appGroup.equals(s.appGroup());
            case MY_TEAMS -> memberOfOwner(s.userId(), appId, appGroup);
          };
      if (match) {
        out.add(s.userId());
      }
    }
    return List.copyOf(out);
  }

  /** The team of {@code id}, or null. */
  public Team team(UUID id) {
    return id == null ? null : teams.get(id);
  }

  private boolean memberOfOwner(UUID userId, Integer appId, String appGroup) {
    for (Team t : teams.values()) {
      if (t.owns(appId, appGroup) && t.members().contains(userId)) {
        return true;
      }
    }
    return false;
  }

  /** Whether a notification passes a minimum severity and the resolved flag. */
  static boolean passes(Severity min, boolean resolved, Severity severity, Kind kind) {
    if (kind == Kind.RESOLVED && !resolved) {
      return false;
    }
    Severity sev = severity == null ? Severity.WARN : severity;
    return min != Severity.CRITICAL || sev == Severity.CRITICAL;
  }
}
