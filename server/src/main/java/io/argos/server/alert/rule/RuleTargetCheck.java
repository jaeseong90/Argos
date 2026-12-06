/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.rule;

/**
 * A reference check of a rule's target that needs stored data the codec cannot see (ADR-0010 C-285
 * (9): an {@code slo} target must name an SLO of the rule's application, and a burn-rate threshold
 * must not exceed the SLO's maximum burn rate). Called by {@code AlertRuleService} for every rule
 * it creates or changes, after {@link RuleCodec#parse}.
 */
@FunctionalInterface
public interface RuleTargetCheck {

  /** No check. */
  RuleTargetCheck NONE = spec -> {};

  /**
   * Checks {@code spec}.
   *
   * @throws io.argos.server.api.error.ApiException {@code 400 invalid_request} with a detail per
   *     field
   */
  void check(RuleSpec spec);
}
