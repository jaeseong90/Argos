-- SPDX-License-Identifier: Apache-2.0
--
-- Generic metric query (14 §4.24, 13 §6.5): minute fragment (metric_point_1m).
-- @tables metric_point_1m
SELECT series_id AS k,
       toStartOfInterval(minute, toIntervalSecond({step_seconds:UInt32})) AS b,
       sum(sample_count) AS n,
       sum(sum_v) AS s,
       min(min_v) AS mn,
       max(max_v) AS mx,
       argMaxMergeState(last_v) AS l
FROM {db}.{p}{rollup:metric_point_1m}
WHERE entity_id IN {entities:Array(UInt64)} AND name = {name:String}
  AND series_id IN {keys:Array(UInt64)}
  AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
GROUP BY k, b
