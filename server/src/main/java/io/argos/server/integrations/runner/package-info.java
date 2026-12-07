/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The portable core of the integrations runner (ADR-0011 C-287, C-295 (4)): the scheduler (one
 * reused connection per target, exponential backoff from 5 seconds to 5 minutes, items of a target
 * one after another, at most {@value
 * io.argos.server.integrations.runner.IntegrationRunner#MAX_PARALLEL} targets at a time), the item
 * health with reason codes and fix hints, the {@code argos_integration_status} points, the DATABASE
 * entity registration (instance, AWS cluster, {@code member_of}, endpoint aliases) and the
 * connection test.
 *
 * <p>Portability boundary (PM update of 2026-12-07, {@code IntegrationRulesTest}): this package,
 * {@code spi}, {@code jdbc}, {@code items} and the domain classes of {@code
 * io.argos.server.integrations} are plain Java 21 with JDBC: no Spring, no server package other
 * than {@code entity.api} and {@code metricstore.api}. The server wires them through {@code
 * io.argos.server.integrations.embedded}; a later standalone collector wires them its own way.
 */
package io.argos.server.integrations.runner;
