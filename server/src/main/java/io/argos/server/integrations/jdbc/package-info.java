/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The JDBC side of the integrations runner (ADR-0011 C-295 (4), docs/21 sections 3.3 and 5.3): the
 * driver registry (shipped PostgreSQL and SQL Server drivers; MySQL Connector/J and Oracle ojdbc
 * from the operator's driver directory in an isolated class loader per vendor), the connection
 * plans per vendor (URL, driver properties, TLS mode, timeouts), the read-only target connection
 * with the vendor's session limits, and the classification of failures into reason codes.
 *
 * <p>The only classes of the server outside {@code io.argos.server.storage} that use {@code
 * java.sql}: they reach the monitored databases, never the Argos stores (SRV-01 as extended by
 * C-295 (4), {@code StorageAccessRulesTest}). Statements are created only in {@link
 * io.argos.server.integrations.jdbc.TargetConnection}, from {@link
 * io.argos.server.integrations.spi.FixedSql} texts ({@code IntegrationRulesTest}).
 */
package io.argos.server.integrations.jdbc;
