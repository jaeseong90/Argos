/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The plug-in interface of the server-embedded integrations runner (ADR-0011 C-287, C-295 (4),
 * docs/20 section 5, docs/21 sections 3 and 5): what a collector of stage 2 (Database Monitoring of
 * PostgreSQL, MySQL, SQL Server and Oracle) implements and what the runner gives it.
 *
 * <ul>
 *   <li>{@link io.argos.server.integrations.spi.CollectionItem}: one thing collected from a target
 *       (stage 1 has only {@code connection}), with its vendors, default and minimum interval and a
 *       privilege and feature check.
 *   <li>{@link io.argos.server.integrations.spi.CollectionContext}: one run of an item: the target,
 *       its SQL session, the metric sink, the clock and the time budget.
 *   <li>{@link io.argos.server.integrations.spi.SqlSession}: the only way to run SQL on a target,
 *       and only {@link io.argos.server.integrations.spi.FixedSql} texts, which are compile-time
 *       constants of the collectors (SEC-100 (3); an ArchUnit rule allows {@code FixedSql.of} only
 *       in static initializers).
 * </ul>
 *
 * <p>Owner: ADR-0011 C-295 (4) (INTEGRATION lane).
 */
package io.argos.server.integrations.spi;
