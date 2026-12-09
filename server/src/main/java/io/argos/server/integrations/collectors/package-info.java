/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The Database Monitoring collectors (docs/21, ADR-0011 C-306), one sub-package per engine ({@code
 * postgres}, {@code mysql}, {@code sqlserver}, {@code oracle}), and the engine-neutral helpers they
 * share: per-target state ({@link io.argos.server.integrations.collectors.TargetStates}), counter
 * increases ({@link io.argos.server.integrations.collectors.CounterDeltas}), the target cost budget
 * of docs/21 section 3.3 ({@link io.argos.server.integrations.collectors.CostBudget}), a token
 * bucket for EXPLAIN ({@link io.argos.server.integrations.collectors.TokenBucket}), metric point
 * building ({@link io.argos.server.integrations.collectors.Points}) and nullable column reads
 * ({@link io.argos.server.integrations.collectors.Cols}).
 *
 * <p>Portable like the rest of the integrations core ({@code IntegrationRulesTest}): plain Java
 * with JDBC through the SPI, SQL only from {@code FixedSql} constants. Item ids are {@code
 * <engine>_<item>} ({@code pg_query_metrics}, {@code mysql_activity}); the items of an engine are
 * listed by {@code <Engine>Items.all()} and added to {@code ItemCatalog.builtIn()}.
 */
package io.argos.server.integrations.collectors;
