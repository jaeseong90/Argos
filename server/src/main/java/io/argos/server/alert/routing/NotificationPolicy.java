/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One notification policy (ADR-0010 C-274 (2), C-284 (5)): when every matcher holds for a
 * notification's labels, its channels, teams and users are added to the rule's own channels;
 * evaluation stops at the first matching policy unless that policy continues.
 *
 * @param id the policy id
 * @param position its place in the ordered list (0 first)
 * @param name operator text, at most 128 characters
 * @param enabled whether the engine evaluates it
 * @param matchers the conditions (AND, at most 8; none: every notification)
 * @param channels the channels to add (at most 10)
 * @param continueMatching whether the policies after it are evaluated too
 * @param groupBy the labels its notifications are grouped by, or null for {@link
 *     AlertLabels#DEFAULT_GROUP_BY}
 * @param renotifyInterval the renotify interval for its channels instead of the rule's, or null:
 *     the rule's ({@code 0s}: never)
 * @param teams the teams to notify by their notification settings (at most 10, C-284 (5))
 * @param users the users to send an e-mail to (at most 20, C-284 (5))
 * @param escalation the escalation steps (at most 3, ADR-0010 C-285 (3))
 * @param renotifyMax renotifications of this policy's own interval per firing at most, 0: unlimited
 *     (C-285 (3))
 */
public record NotificationPolicy(
    UUID id,
    int position,
    String name,
    boolean enabled,
    List<LabelMatcher> matchers,
    List<UUID> channels,
    boolean continueMatching,
    List<String> groupBy,
    Duration renotifyInterval,
    List<UUID> teams,
    List<UUID> users,
    List<EscalationStep> escalation,
    int renotifyMax) {

  /** Validates and copies. */
  public NotificationPolicy {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    matchers = List.copyOf(matchers);
    channels = List.copyOf(channels);
    groupBy = groupBy == null ? null : List.copyOf(groupBy);
    teams = teams == null ? List.of() : List.copyOf(teams);
    users = users == null ? List.of() : List.copyOf(users);
    escalation = escalation == null ? List.of() : List.copyOf(escalation);
  }

  /** A policy without escalation steps and renotify limit (before C-285). */
  public NotificationPolicy(
      UUID id,
      int position,
      String name,
      boolean enabled,
      List<LabelMatcher> matchers,
      List<UUID> channels,
      boolean continueMatching,
      List<String> groupBy,
      Duration renotifyInterval,
      List<UUID> teams,
      List<UUID> users) {
    this(
        id,
        position,
        name,
        enabled,
        matchers,
        channels,
        continueMatching,
        groupBy,
        renotifyInterval,
        teams,
        users,
        List.of(),
        0);
  }

  /** A policy with channels only (before C-284). */
  public NotificationPolicy(
      UUID id,
      int position,
      String name,
      boolean enabled,
      List<LabelMatcher> matchers,
      List<UUID> channels,
      boolean continueMatching,
      List<String> groupBy,
      Duration renotifyInterval) {
    this(
        id,
        position,
        name,
        enabled,
        matchers,
        channels,
        continueMatching,
        groupBy,
        renotifyInterval,
        List.of(),
        List.of(),
        List.of(),
        0);
  }

  /** The grouping labels in effect. */
  public List<String> effectiveGroupBy() {
    return groupBy == null ? AlertLabels.DEFAULT_GROUP_BY : groupBy;
  }

  /** Whether the policy matches the labels (enabled and every matcher holds). */
  public boolean matches(java.util.Map<String, String> labels) {
    return enabled && LabelMatcher.all(matchers, labels);
  }

  /** Whether the policy names {@code teamId} as a target. */
  public boolean targetsTeam(UUID teamId) {
    return teams.contains(teamId);
  }

  /** Whether the policy names {@code userId} as a target. */
  public boolean targetsUser(UUID userId) {
    return users.contains(userId);
  }
}
