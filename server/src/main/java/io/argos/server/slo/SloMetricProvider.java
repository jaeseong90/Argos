/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.metric.MetricProvider;
import io.argos.server.alert.metric.MetricRequest;
import io.argos.server.alert.metric.MetricValue;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import java.time.Duration;
import java.time.Instant;

/**
 * The alert metrics of an SLO (ADR-0010 C-285 (9), 12 §5.2, §5.10) read from the {@link
 * SloEvaluator} snapshot (no query on the alert evaluation thread):
 *
 * <ul>
 *   <li>{@code slo_burn_rate}: {@link SloMath#alertBurnRate} of the rule window (1 h, 6 h or 24 h)
 *       and its short window; the samples are the requests of the rule window, so {@code
 *       min_samples} applies; no request in the rule window is no data;
 *   <li>{@code slo_budget_remaining}: the remaining budget of the SLO window; no request in it is
 *       no data.
 * </ul>
 *
 * Unavailable (the rule is skipped, its state kept) for an unknown or not yet evaluated SLO, a
 * value older than {@link SloEvaluator#STALE_AFTER} (the evaluator is failing) or a burn-rate
 * window other than 1 h, 6 h and 24 h.
 */
public final class SloMetricProvider implements MetricProvider {

  private final SloEvaluator evaluator;

  public SloMetricProvider(SloEvaluator evaluator) {
    this.evaluator = evaluator;
  }

  @Override
  public MetricValue read(MetricRequest r) {
    if (r.targetType() != TargetType.SLO || r.targetId() == null) {
      return MetricValue.unavailable();
    }
    long id;
    try {
      id = Long.parseLong(r.targetId());
    } catch (NumberFormatException e) {
      return MetricValue.unavailable();
    }
    SloStatus s = evaluator.status(id);
    if (s == null
        || Duration.between(s.evaluatedAt(), Instant.ofEpochMilli(r.nowMs()))
                .compareTo(SloEvaluator.STALE_AFTER)
            > 0) {
      return MetricValue.unavailable();
    }
    if (r.metric() == AlertMetric.SLO_BURN_RATE) {
      BurnWindow longWindow = BurnWindow.alertLong(r.window());
      if (longWindow == null) {
        return MetricValue.unavailable();
      }
      long samples = s.burnTotal(longWindow);
      Double v = SloMath.alertBurnRate(s.burnRate(longWindow), s.burnRate(longWindow.alertShort()));
      return v == null ? MetricValue.noData(samples) : MetricValue.of(v, samples);
    }
    if (r.metric() == AlertMetric.SLO_BUDGET_REMAINING) {
      Double remaining = s.remaining();
      return remaining == null ? MetricValue.noData(0) : MetricValue.of(remaining);
    }
    return MetricValue.unavailable();
  }
}
