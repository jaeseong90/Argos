-- SPDX-License-Identifier: Apache-2.0
--
-- DBM area load (docs/26 section 2.1.1, ADR-0011 C-326): raw fragment of db_active_sessions (one
-- series per wait group) of the databases of a scope: per database, series and bucket the sample
-- count and the value sum.
-- @tables metric_point
SELECT entity_id AS en,
       series_id AS sid,
       toStartOfInterval(ts, toIntervalSecond({step_seconds:UInt32})) AS b,
       count() AS n,
       sum(value) AS v
FROM {db}.{p}metric_point
WHERE entity_id IN {entities:Array(UInt64)}
  AND name = 'db_active_sessions'
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY en, sid, b
