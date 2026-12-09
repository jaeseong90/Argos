-- SPDX-License-Identifier: Apache-2.0
--
-- DBM overview connections (docs/21 section 8, ADR-0011 C-306): 1h fragment of the common gauges
-- db_connections_used and db_connections_max of one database (sample count and value sum).
-- @tables metric_point_1h
SELECT toStartOfInterval(hour, toIntervalSecond({step_seconds:UInt32})) AS b,
       name AS m,
       sum(sample_count) AS n,
       sum(sum_v) AS v
FROM {db}.{p}{rollup:metric_point_1h}
WHERE entity_id = {entity:UInt64}
  AND name IN ('db_connections_used', 'db_connections_max')
  AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
GROUP BY b, m
