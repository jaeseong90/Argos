-- SPDX-License-Identifier: Apache-2.0
--
-- DBM stored procedures (docs/21 section 1, SQL Server modules, ADR-0011 C-306): per module the
-- sums of the window increases in [from, to), the number of modules before the limit, sorted by
-- {sort} (total_time_ms, calls, avg_ms) times {dir}.
-- @tables dbm_procedure_stat
SELECT database, schema_name, name, anyLast(module_type) AS module_type,
       sum(calls) AS c, sum(total_time_ms) AS t, groupBitOr(present) AS pr,
       sum(worker_time_ms) AS worker_time_ms,
       sum(logical_reads) AS logical_reads,
       sum(physical_reads) AS physical_reads,
       sum(logical_writes) AS logical_writes,
       sum(spills) AS spills,
       count() OVER () AS groups
FROM {db}.{p}dbm_procedure_stat
WHERE entity_id = {entity:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY database, schema_name, name
ORDER BY multiIf({sort:String} = 'calls', toFloat64(c),
                 {sort:String} = 'avg_ms', if(c = 0, 0, t / c),
                 t) * {dir:Float64} DESC,
         database, schema_name, name
LIMIT {limit:UInt32}
