/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Service level objectives and error budgets (ADR-0010 C-285 (9); 12 §5.10): the model ({@link
 * io.argos.server.slo.Slo}), the arithmetic ({@link io.argos.server.slo.SloMath}: SLI, remaining
 * budget, burn rates, status), the periodic evaluator over the minute and hour rollups ({@link
 * io.argos.server.slo.SloEvaluator}), the alert metrics {@code slo_burn_rate} and {@code
 * slo_budget_remaining} ({@link io.argos.server.slo.SloMetricProvider}, {@link
 * io.argos.server.slo.SloRuleCheck}) and the service behind {@code /api/v1/slos} ({@link
 * io.argos.server.slo.SloService}).
 *
 * <p>Owner: C-285 (9) (SLOs and error budgets).
 */
package io.argos.server.slo;
