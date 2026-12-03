-- SPDX-License-Identifier: Apache-2.0
--
-- Application map (14 §4.8 map): raw fragment of the application -> host edges (10 s windows of
-- ext_stat_raw), per application and host.
-- @tables ext_stat_raw
SELECT app_id AS a,
       host_id,
       sum(count) AS c,
       sum(error_count) AS e,
       sum(timeout_count) AS t,
       sum(sum_ms) AS s,
       max(max_ms) AS mx,
       sumForEach(arrayMap(x -> toUInt64(x), buckets)) AS bk
FROM {db}.{p}ext_stat_raw
WHERE app_id IN {apps:Array(UInt32)} AND kind IN {kinds:Array(String)}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY a, host_id
