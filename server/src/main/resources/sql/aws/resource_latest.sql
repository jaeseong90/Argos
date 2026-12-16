-- SPDX-License-Identifier: Apache-2.0
--
-- The latest point of every series of one aws_resource entity (ADR-0011 C-347, docs/27 section 4):
-- the AWS resources API shows the newest value of each extra CloudWatch metric and of
-- aws_collection_ok from the last {from} on. The labels of a series are read from PostgreSQL
-- (metric_series) by its id.
-- @tables metric_point
SELECT series_id,
       name,
       argMax(value, ts) AS last_v,
       max(ts) AS last_ts
FROM {db}.{p}metric_point
WHERE entity_id = {entity:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY series_id, name
ORDER BY name, series_id
LIMIT 1000
