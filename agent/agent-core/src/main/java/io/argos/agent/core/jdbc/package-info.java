/* SPDX-License-Identifier: Apache-2.0 */
/**
 * JDBC resource tracking (JENNIFER P0, 10 §20.1, ADR-0011 C-309 to C-312, DSN-10-21 to DSN-10-23):
 * the borrow registry of {@code ConnTrack}s, the return and transaction-end judgments of the six
 * {@code JdbcIssueKind}s, the write classification of SQL ids, the {@code argos-watch} sweep (held
 * connections, collected borrows), the acquisition stacks with their cost guard, and the metrics
 * and events of the resource issues.
 */
package io.argos.agent.core.jdbc;
