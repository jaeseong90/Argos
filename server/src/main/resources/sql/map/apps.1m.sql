-- SPDX-License-Identifier: Apache-2.0
--
-- Application map (14 §4.8 map): minute fragment of the application nodes.
-- @tables app_stat_1m
SELECT app_id AS a,
       sum(count) AS c,
       sum(error_count) AS e,
       sum(sum_elapsed_ms) AS s,
       quantilesDDMergeState(0.01, 0.5, 0.95, 0.99)(q_elapsed) AS q
FROM {db}.{p}{rollup:app_stat_1m}
WHERE app_id IN {apps:Array(UInt32)} AND kind IN {kinds:Array(String)}
  AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
GROUP BY a
