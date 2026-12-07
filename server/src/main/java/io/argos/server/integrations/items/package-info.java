/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The collection items of the integrations runner (ADR-0011 C-295 (4)): stage 1 has {@link
 * io.argos.server.integrations.items.ConnectionItem}; the Database Monitoring collectors of stage 2
 * come here. Portable: plain Java with JDBC through the SPI ({@code IntegrationRulesTest}).
 */
package io.argos.server.integrations.items;
