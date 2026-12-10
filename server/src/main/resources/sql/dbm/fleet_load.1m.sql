-- SPDX-License-Identifier: Apache-2.0
--
-- DBM area load (docs/26 section 2.1.1, ADR-0011 C-326): 1m fragment of db_active_sessions of the
-- databases of a scope: per database, series and bucket the sample count and the value sum.
-- @tables metric_point_1m
SELECT entity_id AS en,
       series_id AS sid,
       toStartOfInterval(minute, toIntervalSecond({step_seconds:UInt32})) AS b,
       sum(sample_count) AS n,
       sum(sum_v) AS v
FROM {db}.{p}{rollup:metric_point_1m}
WHERE entity_id IN {entities:Array(UInt64)}
  AND name = 'db_active_sessions'
  AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
GROUP BY en, sid, b
