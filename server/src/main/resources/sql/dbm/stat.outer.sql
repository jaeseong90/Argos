-- SPDX-License-Identifier: Apache-2.0
--
-- DBM top queries (docs/21 section 8, ADR-0011 C-306): the groups (signature, and database or
-- user when by_db or by_user) of the range filtered by database and user (empty: all), with
-- the number of groups before the limit. The other-queries row (signature 0) comes first so
-- that the limit never drops it (the API shows it last); then the sort key {sort} (total_time_ms,
-- calls, avg_ms, rows, errors) times {dir} (1 descending, -1 ascending).
-- @tables dbm_query_stat, dbm_query_stat_1m, dbm_query_stat_1h
SELECT *
FROM (
  SELECT *, count() OVER () AS groups
  FROM (
    SELECT s,
           if({by_db:UInt8} = 1, d, '') AS gd,
           if({by_user:UInt8} = 1, u, '') AS gu,
           sum(c) AS c,
           sum(t) AS t,
           sum(r) AS r,
           sum(e) AS e,
           groupBitOr(pr) AS pr,
           sum(shared_blks_hit) AS shared_blks_hit,
           sum(shared_blks_read) AS shared_blks_read,
           sum(temp_blks_read) AS temp_blks_read,
           sum(temp_blks_written) AS temp_blks_written,
           sum(blk_read_time_ms) AS blk_read_time_ms,
           sum(blk_write_time_ms) AS blk_write_time_ms,
           sum(lock_time_ms) AS lock_time_ms,
           sum(no_index_used) AS no_index_used,
           sum(tmp_disk_tables) AS tmp_disk_tables,
           sum(sort_rows) AS sort_rows,
           sum(worker_time_ms) AS worker_time_ms,
           sum(logical_reads) AS logical_reads,
           sum(physical_reads) AS physical_reads,
           sum(logical_writes) AS logical_writes,
           sum(memory_grant_kb) AS memory_grant_kb,
           sum(spills) AS spills,
           sum(buffer_gets) AS buffer_gets,
           sum(disk_reads) AS disk_reads,
           sum(cpu_time_ms) AS cpu_time_ms,
           sum(elapsed_time_ms) AS elapsed_time_ms,
           sum(fetches) AS fetches,
           sum(shared_blks_dirtied) AS shared_blks_dirtied,
           sum(shared_blks_written) AS shared_blks_written,
           sum(local_blks_hit) AS local_blks_hit,
           sum(local_blks_read) AS local_blks_read,
           sum(wal_records) AS wal_records,
           sum(wal_fpi) AS wal_fpi,
           sum(wal_bytes) AS wal_bytes,
           sum(plans) AS plans,
           sum(plan_time_ms) AS plan_time_ms,
           sum(rows_examined) AS rows_examined,
           sum(rows_sent) AS rows_sent,
           sum(rows_affected) AS rows_affected,
           sum(warnings) AS warnings,
           sum(select_scan) AS select_scan,
           sum(select_full_join) AS select_full_join,
           sum(no_good_index_used) AS no_good_index_used,
           sum(tmp_tables) AS tmp_tables,
           sum(sort_merge_passes) AS sort_merge_passes,
           sum(user_io_wait_time_ms) AS user_io_wait_time_ms,
           sum(application_wait_time_ms) AS application_wait_time_ms,
           sum(concurrency_wait_time_ms) AS concurrency_wait_time_ms,
           sum(cluster_wait_time_ms) AS cluster_wait_time_ms,
           sum(plsql_exec_time_ms) AS plsql_exec_time_ms,
           sum(parse_calls) AS parse_calls,
           sum(physical_read_bytes) AS physical_read_bytes,
           sum(physical_write_bytes) AS physical_write_bytes,
           sum(direct_writes) AS direct_writes
    FROM ({segments})
    WHERE ({database:String} = '' OR d = {database:String})
      AND ({user:String} = '' OR u = {user:String})
    GROUP BY s, gd, gu
  )
)
ORDER BY s = 0 DESC,
         multiIf({sort:String} = 'calls', toFloat64(c),
                 {sort:String} = 'avg_ms', if(c = 0, 0, t / c),
                 {sort:String} = 'rows', toFloat64(r),
                 {sort:String} = 'errors', toFloat64(e),
                 t) * {dir:Float64} DESC,
         s, gd, gu
LIMIT {limit:UInt32}
