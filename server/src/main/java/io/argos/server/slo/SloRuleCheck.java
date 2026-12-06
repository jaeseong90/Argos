/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import io.argos.server.alert.rule.RuleTargetCheck;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.postgres.slo.SloRepository;
import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The checks of an alert rule with an {@code slo} target (ADR-0010 C-285 (9)) that need the stored
 * SLO ({@code 400 invalid_request}):
 *
 * <ul>
 *   <li>{@code target.ids}: the SLO exists and belongs to the rule's application ({@code
 *       slo_not_found} otherwise);
 *   <li>{@code slo_burn_rate}: the window is 1 h, 6 h or 24 h ({@code window:
 *       unsupported_for_slo}); every threshold (warn, critical, recovery) is above 0 and at most
 *       the SLO's maximum burn rate 1 / (1 − target) ({@code above_max_burn_rate}: such a rule
 *       could never fire);
 *   <li>{@code slo_budget_remaining}: every threshold is between −1 and 1 ({@code out_of_range}).
 * </ul>
 */
public final class SloRuleCheck implements RuleTargetCheck {

  private final SloRepository repository;

  public SloRuleCheck(SloRepository repository) {
    this.repository = repository;
  }

  @Override
  public void check(RuleSpec spec) {
    if (spec.target().type() != TargetType.SLO) {
      return;
    }
    Map<String, String> e = new LinkedHashMap<>();
    Optional<SloRow> slo = Optional.empty();
    if (spec.target().ids().size() == 1) {
      try {
        slo = repository.find(Long.parseLong(spec.target().ids().get(0)));
      } catch (NumberFormatException ex) {
        slo = Optional.empty();
      }
    }
    if (slo.isEmpty() || !Integer.valueOf(slo.get().appId()).equals(spec.target().appId())) {
      e.put("target.ids", "slo_not_found");
    }
    AlertMetric metric = AlertMetric.of(spec.metric());
    if (metric == AlertMetric.SLO_BURN_RATE) {
      if (BurnWindow.alertLong(spec.window()) == null) {
        e.put("window", "unsupported_for_slo");
      }
      double max = slo.map(s -> SloMath.maxBurnRate(s.targetPercent())).orElse(Double.MAX_VALUE);
      burn(e, "condition.warn", spec.condition().warn(), max);
      burn(e, "condition.critical", spec.condition().critical(), max);
      burn(e, "recover.threshold", spec.recover() == null ? null : spec.recover().threshold(), max);
    } else if (metric == AlertMetric.SLO_BUDGET_REMAINING) {
      budget(e, "condition.warn", spec.condition().warn());
      budget(e, "condition.critical", spec.condition().critical());
      budget(e, "recover.threshold", spec.recover() == null ? null : spec.recover().threshold());
    }
    if (!e.isEmpty()) {
      ApiException ex = new ApiException(ErrorCode.INVALID_REQUEST, "The alert rule is invalid");
      e.forEach(ex::detail);
      throw ex;
    }
  }

  private static void burn(Map<String, String> e, String field, @Nullable Double v, double max) {
    if (v == null) {
      return;
    }
    if (v <= 0) {
      e.putIfAbsent(field, "out_of_range");
    } else if (v > max) {
      e.putIfAbsent(field, "above_max_burn_rate");
    }
  }

  private static void budget(Map<String, String> e, String field, @Nullable Double v) {
    if (v != null && (v < -1 || v > 1)) {
      e.putIfAbsent(field, "out_of_range");
    }
  }
}
