/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One inhibition rule (ADR-0010 C-274 (3)): while an alert whose labels meet {@code source} is
 * FIRING or ACKED, the notifications of the alerts whose labels meet {@code target} and that have
 * the same value of every {@code equal} label (absent in both counts as the same) are held. An
 * alert never inhibits itself.
 *
 * @param id the rule id
 * @param name operator text, at most 128 characters
 * @param enabled whether the engine applies it
 * @param source the conditions on the inhibiting alert (1 to 8)
 * @param target the conditions on the inhibited alert (1 to 8)
 * @param equal the labels both alerts must share (at most 10)
 */
public record InhibitionRule(
    UUID id,
    String name,
    boolean enabled,
    List<LabelMatcher> source,
    List<LabelMatcher> target,
    List<String> equal) {

  /**
   * The default topology inhibition rule of network device monitoring (docs/24 section 10, PD-4,
   * inserted by PG V036 with this fixed id): on top of its matchers, the target's {@code device}
   * must depend on the source's {@code device} through administrator dependencies (at most 8
   * levels, {@link RoutingConfig.DeviceRelation}). Operators may disable or change it like any
   * rule.
   */
  public static final UUID DEPENDS_ON_ID = UUID.fromString("6e646d00-0000-4000-8000-000000000004");

  /** Validates and copies. */
  public InhibitionRule {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    source = List.copyOf(source);
    target = List.copyOf(target);
    equal = List.copyOf(equal);
  }

  /** Whether an alert with {@code labels} is a target of this rule. */
  public boolean targets(Map<String, String> labels) {
    return enabled && LabelMatcher.all(target, labels);
  }

  /**
   * Whether an active alert with {@code sourceLabels} inhibits an alert with {@code targetLabels}
   * under this rule (the target side is checked by {@link #targets}).
   */
  public boolean inhibits(Map<String, String> sourceLabels, Map<String, String> targetLabels) {
    if (!enabled || !LabelMatcher.all(source, sourceLabels)) {
      return false;
    }
    for (String label : equal) {
      if (!Objects.equals(sourceLabels.get(label), targetLabels.get(label))) {
        return false;
      }
    }
    return true;
  }
}
