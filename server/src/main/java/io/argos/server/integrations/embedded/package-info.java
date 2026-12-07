/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The server side of the integrations runner (ADR-0011 C-295 (4)): the thin adapter that wires the
 * portable core ({@code io.argos.server.integrations}, {@code .runner}, {@code .jdbc}, {@code
 * .items}, {@code .spi}) into Spring, the PostgreSQL target source with the master key envelope of
 * the passwords, the entity and metric beans of the other stage 1 lanes (optional while they are
 * absent), and the administration service (validation, limits, audit) behind {@code
 * /api/v1/admin/integrations}.
 *
 * <p>Only the server uses this package; the portable core never depends on it ({@code
 * IntegrationRulesTest}).
 */
package io.argos.server.integrations.embedded;
