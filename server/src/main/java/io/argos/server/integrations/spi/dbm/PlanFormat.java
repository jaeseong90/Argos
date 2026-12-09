/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

/** The document format of a plan (docs/21 section 3.1, "실행 계획"). */
public enum PlanFormat {
  /** {@code EXPLAIN (FORMAT JSON)}. */
  POSTGRESQL_JSON,
  /** {@code EXPLAIN FORMAT=JSON}. */
  MYSQL_JSON,
  /** Showplan XML ({@code sys.dm_exec_text_query_plan}). */
  SQLSERVER_XML,
  /** {@code V$SQL_PLAN} rows rendered by the collector as a JSON array of row objects. */
  ORACLE_ROWS_JSON
}
