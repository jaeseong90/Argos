-- SPDX-License-Identifier: Apache-2.0
--
-- XLog groups (14 §4.5 GET .../xlog/groups, ADR-0011 C-331 (3)): the transactions of the XLog
-- filters and of a Y-axis rectangle ({y:Identifier} between y_min and y_max; y is one of the stored
-- columns elapsed_ms, sql_time_ms, ext_time_ms, cpu_time_ms, dbc_wait_ms, sql_count, ext_count, chosen
-- by the API from that list, never request text; cpu_time_ms -1 = not measured is below y_min 0)
-- grouped by one dimension, the largest groups first, at most top of them. groups = the number
-- of groups before the LIMIT (meta.truncated when it exceeds top).
-- group_by user: the stored user_id as it is (plain or the agent's HMAC, 16 §6.3; the API allows
-- it only when instances of the application record user ids). Rows of mode off (user_id '') are
-- never grouped; nothing is computed from the values.
-- @tables xlog
SELECT user_id AS k,
       count() AS c,
       countIf(error = 1) AS errors,
       avg(elapsed_ms) AS avg_ms,
       max(elapsed_ms) AS max_ms,
       sum(elapsed_ms) AS sum_ms,
       count() OVER () AS groups
FROM {db}.{p}xlog
WHERE app_id = {app:UInt32}
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND kind IN {kinds:Array(String)}
  AND (length({services:Array(UInt64)}) = 0 OR service_id IN {services:Array(UInt64)})
  AND (length({instances:Array(UInt32)}) = 0 OR instance_id IN {instances:Array(UInt32)})
  AND ({error:Int8} < 0 OR error = {error:Int8})
  AND ({jdbc_mask:UInt8} = 0 OR bitAnd(jdbc_issues, {jdbc_mask:UInt8}) != 0)
  AND elapsed_ms >= {min_ms:UInt32} AND elapsed_ms <= {max_ms:UInt32}
  AND {y:Identifier} >= {y_min:Int64} AND {y:Identifier} <= {y_max:Int64}
  AND user_id_mode IN ('plain', 'hashed') AND user_id != ''
GROUP BY k
ORDER BY c DESC, k
LIMIT {top:UInt32}
