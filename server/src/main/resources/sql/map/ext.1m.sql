-- SPDX-License-Identifier: Apache-2.0
--
-- Application map (14 §4.8 map): minute fragment of the application -> host edges.
-- @tables ext_stat_1m
SELECT app_id AS a,
       host_id,
       sum(count) AS c,
       sum(error_count) AS e,
       sum(timeout_count) AS t,
       sum(sum_ms) AS s,
       max(max_ms) AS mx,
       sumForEachMerge(buckets) AS bk
FROM {db}.{p}{rollup:ext_stat_1m}
WHERE app_id IN {apps:Array(UInt32)} AND kind IN {kinds:Array(String)}
  AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
GROUP BY a, host_id
