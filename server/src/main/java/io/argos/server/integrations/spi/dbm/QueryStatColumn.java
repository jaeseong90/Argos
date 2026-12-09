/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

/**
 * The engine-specific cumulative counters of a statement row (docs/21 section 2, "엔진별 열"). A
 * collector reports the ones its engine and version have; the rest stay NULL in storage. Times are
 * milliseconds, sizes kilobytes ({@link #WAL_BYTES}, {@link #PHYSICAL_READ_BYTES} and {@link
 * #PHYSICAL_WRITE_BYTES} bytes). Constants are only ever appended: the ordinal is the counter's
 * presence bit in storage.
 */
public enum QueryStatColumn {
  // blocks and IO (PostgreSQL)
  SHARED_BLKS_HIT,
  SHARED_BLKS_READ,
  TEMP_BLKS_READ,
  TEMP_BLKS_WRITTEN,
  BLK_READ_TIME_MS,
  BLK_WRITE_TIME_MS,
  // locks and sorting (MySQL)
  LOCK_TIME_MS,
  NO_INDEX_USED,
  TMP_DISK_TABLES,
  SORT_ROWS,
  // execution resources (SQL Server)
  WORKER_TIME_MS,
  LOGICAL_READS,
  PHYSICAL_READS,
  LOGICAL_WRITES,
  MEMORY_GRANT_KB,
  SPILLS,
  // Oracle
  BUFFER_GETS,
  DISK_READS,
  CPU_TIME_MS,
  ELAPSED_TIME_MS,
  FETCHES,
  // PostgreSQL 13+ (added for the PG lane, C-306: new constants go last, the stored presence bit of
  // a counter is its ordinal)
  SHARED_BLKS_DIRTIED,
  SHARED_BLKS_WRITTEN,
  LOCAL_BLKS_HIT,
  LOCAL_BLKS_READ,
  WAL_RECORDS,
  WAL_FPI,
  WAL_BYTES,
  PLANS,
  PLAN_TIME_MS,
  // MySQL performance_schema digest counters (added for the MySQL lane, C-306)
  ROWS_EXAMINED,
  ROWS_SENT,
  ROWS_AFFECTED,
  WARNINGS,
  SELECT_SCAN,
  SELECT_FULL_JOIN,
  NO_GOOD_INDEX_USED,
  TMP_TABLES,
  SORT_MERGE_PASSES,
  // Oracle V$SQLSTATS wait classes and IO (added for the Oracle lane, C-306)
  USER_IO_WAIT_TIME_MS,
  APPLICATION_WAIT_TIME_MS,
  CONCURRENCY_WAIT_TIME_MS,
  CLUSTER_WAIT_TIME_MS,
  PLSQL_EXEC_TIME_MS,
  PARSE_CALLS,
  /** Bytes. */
  PHYSICAL_READ_BYTES,
  /** Bytes. */
  PHYSICAL_WRITE_BYTES,
  DIRECT_WRITES;

  /**
   * The column's presence bit in storage and its index in the {@code extra} arrays: its position,
   * which never changes because constants are only appended.
   */
  @SuppressWarnings("EnumOrdinal") // the position is the stored presence bit by contract
  public int bit() {
    return ordinal();
  }
}
