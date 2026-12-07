/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The server-embedded integrations runner (ADR-0011 C-287, C-295 (4), docs/20 section 5, docs/21):
 * database monitoring targets that administrators register (PostgreSQL, MySQL, SQL Server, Oracle;
 * self-hosted, AWS RDS and AWS Aurora). This package holds the portable domain: the target and its
 * spec, TLS modes, placement (variant, AWS region and cluster), the CA bundle, validation and the
 * reason codes.
 *
 * <p>Portability boundary ({@code IntegrationRulesTest}): this package and {@code .runner}, {@code
 * .jdbc}, {@code .items} and {@code .spi} are plain Java 21 with JDBC; they use no Spring and no
 * server package except {@code io.argos.server.entity.api} and {@code
 * io.argos.server.metricstore.api}, so a later work order can move them into a standalone collector
 * module without rewriting. {@code .embedded} is the server's adapter.
 */
package io.argos.server.integrations;
