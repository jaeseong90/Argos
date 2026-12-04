-- SPDX-License-Identifier: Apache-2.0
--
-- The method summary of a profiling session (F-A18, ADR-0010 C-279 (6), 14 §4.10
-- profiling-sessions/{sessionId}/summary): the METHOD steps of the profiled transactions of one
-- instance that started within the session window, per method. A folded step (repeat_count > 1)
-- counts its repeats as calls and its total as time; the largest call is the largest single step
-- (a folded step contributes its average). The slowest step names an example transaction. A sample
-- of the profiled transactions, not a total.
-- @tables profile_step
SELECT name_id AS method_id,
       sum(repeat_count) AS calls,
       sum(elapsed_ms) AS total_ms,
       max(intDiv(elapsed_ms, greatest(repeat_count, 1))) AS max_ms,
       uniqExact(tx_id) AS transactions,
       argMax(tx_id, elapsed_ms) AS example_tx_id,
       argMax(ts, elapsed_ms) AS example_ts
FROM {db}.{p}profile_step
WHERE app_id = {app:UInt32} AND instance_id = {instance:UInt32} AND type = 'METHOD'
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
GROUP BY method_id
ORDER BY total_ms DESC, method_id
LIMIT {limit:UInt32}
