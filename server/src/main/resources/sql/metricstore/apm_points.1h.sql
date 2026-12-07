-- SPDX-License-Identifier: Apache-2.0
--
-- APM metric read adapter (ADR-0011 C-291, 13 §6.5): hour fragment (metric_1h).
-- @tables metric_1h
SELECT concat(toString(instance_id), '|', name) AS k,
       toStartOfInterval(hour, toIntervalSecond({step_seconds:UInt32})) AS b,
       sum(sample_count) AS n,
       sum(if({counter:UInt8} = 1, increase, avg_sum)) AS s,
       min(min_v) AS mn,
       max(max_v) AS mx,
       argMaxState(toFloat64(last_v), hour) AS l
FROM {db}.{p}{rollup:metric_1h}
WHERE app_id IN {apps:Array(UInt32)} AND instance_id IN {instances:Array(UInt32)}
  AND name IN {names:Array(String)}
  AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
GROUP BY k, b
