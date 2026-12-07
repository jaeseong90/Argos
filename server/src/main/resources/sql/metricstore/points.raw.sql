-- SPDX-License-Identifier: Apache-2.0
--
-- Generic metric query (14 §4.24, 13 §6.5, ADR-0011 C-290): raw fragment. Per series and bucket
-- the partial aggregates the outer template merges: point count, value sum, min, max and the
-- argMax state of the last value. The entity list comes first in the sorting key, then the name,
-- then the series ids resolved in PostgreSQL, so a query reads only the granules of its series.
-- @tables metric_point
SELECT series_id AS k,
       toStartOfInterval(ts, toIntervalSecond({step_seconds:UInt32})) AS b,
       count() AS n,
       sum(value) AS s,
       min(value) AS mn,
       max(value) AS mx,
       argMaxState(value, ts) AS l
FROM {db}.{p}metric_point
WHERE entity_id IN {entities:Array(UInt64)} AND name = {name:String}
  AND series_id IN {keys:Array(UInt64)}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY k, b
