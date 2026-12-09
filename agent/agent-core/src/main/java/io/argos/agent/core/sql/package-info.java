/* SPDX-License-Identifier: Apache-2.0 */
/**
 * SQL text handling of the agent (10 §6.3, §9.4, D-22, SEC-35, SEC-3A): the SQL id cache ({@code
 * SqlIds}), the JDBC URL parser and target ids ({@code JdbcUrlParser}, {@code DbIdentity}) and bind
 * parameter capture ({@code BindParameterCapturer}). The tokenizer, normalizer and dialect rules
 * ({@code SqlTokenizer}, {@code SqlNormalizer}, {@code SqlDialect}: literals become {@code ?}, the
 * {@code <unparsed>} fail-safe, {@code norm_version}) live in the shared module {@code
 * :sql-normalizer} ({@code io.argos.sql}, ADR-0011 C-297), shipped relocated below {@code
 * io.argos.agent.shaded}. Owner: WO-13 (the normalizer core comes from WO-02).
 */
package io.argos.agent.core.sql;
