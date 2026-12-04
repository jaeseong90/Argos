/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One notification policy (ADR-0010 C-274 (2)): when every matcher holds for a notification's
 * labels, its channels are added to the rule's own; evaluation stops at the first matching policy
 * unless that policy continues.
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
    Duration renotifyInterval) {

  /** Validates and copies. */
  public NotificationPolicy {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    matchers = List.copyOf(matchers);
    channels = List.copyOf(channels);
    groupBy = groupBy == null ? null : List.copyOf(groupBy);
  }

  /** The grouping labels in effect. */
  public List<String> effectiveGroupBy() {
    return groupBy == null ? AlertLabels.DEFAULT_GROUP_BY : groupBy;
  }

  /** Whether the policy matches the labels (enabled and every matcher holds). */
  public boolean matches(java.util.Map<String, String> labels) {
    return enabled && LabelMatcher.all(matchers, labels);
  }
}
