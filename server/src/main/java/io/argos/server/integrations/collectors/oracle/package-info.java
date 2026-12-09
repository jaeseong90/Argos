/* SPDX-License-Identifier: Apache-2.0 */
/**
 * The Oracle Database Monitoring collectors (docs/21, ADR-0011 C-298 and C-306): query metrics from
 * {@code V$SQLSTATS}, session samples of {@code V$SESSION} with blocking chains (no Active Session
 * History), cached plans from {@code V$SQL_PLAN}, generic {@code oracle_*} metrics, parameters and
 * indexes, for Oracle 11g to 23ai (self-hosted and Amazon RDS for Oracle; non-CDB, a pluggable
 * database, or the root with a common user). Only the views of {@link
 * io.argos.server.integrations.collectors.oracle.OracleViews#ALLOWED} are read; no object of the
 * Diagnostics or Tuning Pack. Every statement is in {@link
 * io.argos.server.integrations.collectors.oracle.OracleSql}. Portable core: no Spring, no other
 * server packages.
 */
package io.argos.server.integrations.collectors.oracle;
