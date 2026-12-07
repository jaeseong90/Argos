-- SPDX-License-Identifier: Apache-2.0
--
-- APM metric read adapter (ADR-0011 C-291, 13 §6.5): the stored series names (the base name, or
-- the base name with labels) of the given instances that have hours in [from, to). The hour rollup
-- holds every series that has samples (the views cascade at insert time); the primary key prefix
-- (app_id, instance_id, name) bounds the read.
-- @tables metric_1h
SELECT instance_id, name, any(kind) AS kind
FROM {db}.{p}{rollup:metric_1h}
WHERE app_id IN {apps:Array(UInt32)} AND instance_id IN {instances:Array(UInt32)}
  AND (name = {base:String} OR startsWith(name, {prefix:String}))
  AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
GROUP BY instance_id, name
ORDER BY instance_id, name
LIMIT {limit:UInt32}
