-- SPDX-License-Identifier: Apache-2.0
--
-- APM metric read adapter (ADR-0011 C-291, 13 §6.5): minute fragment (metric_1m). The last value
-- is that of the latest minute with samples (last_v of a minute is anyLast, 13 §4.6).
-- @tables metric_1m
SELECT concat(toString(instance_id), '|', name) AS k,
       toStartOfInterval(minute, toIntervalSecond({step_seconds:UInt32})) AS b,
       sum(sample_count) AS n,
       sum(if({counter:UInt8} = 1, increase, avg_sum)) AS s,
       min(min_v) AS mn,
       max(max_v) AS mx,
       argMaxState(toFloat64(last_v), minute) AS l
FROM {db}.{p}{rollup:metric_1m}
WHERE app_id IN {apps:Array(UInt32)} AND instance_id IN {instances:Array(UInt32)}
  AND name IN {names:Array(String)}
  AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
GROUP BY k, b
