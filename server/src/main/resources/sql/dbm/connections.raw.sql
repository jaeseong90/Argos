-- SPDX-License-Identifier: Apache-2.0
--
-- DBM overview connections (docs/21 section 8, ADR-0011 C-306): raw fragment of the common gauges
-- db_connections_used and db_connections_max of one database (sample count and value sum).
-- @tables metric_point
SELECT toStartOfInterval(ts, toIntervalSecond({step_seconds:UInt32})) AS b,
       name AS m,
       count() AS n,
       sum(value) AS v
FROM {db}.{p}metric_point
WHERE entity_id = {entity:UInt64}
  AND name IN ('db_connections_used', 'db_connections_max')
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY b, m
