/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One execution plan of a statement (docs/21 sections 2 and 3.1). The core masks literals in the
 * plan (docs/21 section 6), derives the plan signature when the engine has no plan hash (node
 * kinds, objects and index names; no costs or row counts) and enforces the caps.
 *
 * @param at when it was read (server clock)
 * @param sourceId the statistics row of the statement, if known
 * @param statementText the statement the plan belongs to, raw
 * @param format the plan document's format
 * @param plan the plan document as the database returned it, raw
 * @param vendorPlanHash the engine's plan hash (SQL Server {@code query_plan_hash}, Oracle {@code
 *     plan_hash_value}), or null
 * @param totalCost the optimizer's total cost of the root, or null
 * @param estimatedRows the optimizer's row estimate of the root, or null
 */
public record PlanSample(
    Instant at,
    @Nullable String sourceId,
    String statementText,
    PlanFormat format,
    String plan,
    @Nullable String vendorPlanHash,
    @Nullable Double totalCost,
    @Nullable Double estimatedRows) {

  /** Checks the required parts. */
  public PlanSample {
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(statementText, "statementText");
    Objects.requireNonNull(format, "format");
    Objects.requireNonNull(plan, "plan");
  }
}
