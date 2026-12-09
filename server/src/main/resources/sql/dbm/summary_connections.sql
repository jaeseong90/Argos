-- SPDX-License-Identifier: Apache-2.0
--
-- DBM database list (docs/21 section 8, ADR-0011 C-306): the last value of the common connection
-- gauges db_connections_used and db_connections_max per database in [from, to).
-- @tables metric_point
SELECT entity_id AS en, name, argMax(value, ts) AS v
FROM {db}.{p}metric_point
WHERE entity_id IN {entities:Array(UInt64)}
  AND name IN ('db_connections_used', 'db_connections_max')
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY en, name
ORDER BY en, name
LIMIT {limit:UInt32}
