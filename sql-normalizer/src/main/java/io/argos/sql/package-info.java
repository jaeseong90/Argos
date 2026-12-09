/* SPDX-License-Identifier: Apache-2.0 */
/**
 * The shared SQL normalizer (ADR-0011 C-297; 10 §9.4, D-22, SEC-35): {@link
 * io.argos.sql.SqlTokenizer} reads a statement into tokens, {@link io.argos.sql.SqlNormalizer}
 * replaces every literal with {@code ?} (the {@code <unparsed>} fail-safe, {@code norm_version})
 * and {@link io.argos.sql.SqlDialect} holds the reading rules of each database family. Java 8, no
 * dependencies: the agent ships it relocated below {@code io.argos.agent.shaded}, the server uses
 * it for the Database Monitoring query signatures (docs/21 section 2). Moved from the agent's
 * {@code io.argos.agent.core.sql} without a change of output.
 */
package io.argos.sql;
