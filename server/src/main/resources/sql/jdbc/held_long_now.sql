-- SPDX-License-Identifier: Apache-2.0
--
-- Connections held past jdbc.leak.held-threshold-ms right now (14 §4.8 jdbc-issues held_long_now,
-- ADR-0011 C-310): the latest sample since {since} of each instance's gauge
-- jdbc_connections_held_long{pool="..."}, non-zero ones only.
-- @tables metric
SELECT instance_id,
       name,
       argMax(value, ts) AS v
FROM {db}.{p}metric
WHERE app_id = {app:UInt32} AND ts >= {since:DateTime('UTC')}
  AND (name = 'jdbc_connections_held_long' OR startsWith(name, 'jdbc_connections_held_long{'))
  AND (length({instances:Array(UInt32)}) = 0 OR instance_id IN {instances:Array(UInt32)})
GROUP BY instance_id, name
HAVING v > 0
ORDER BY v DESC, instance_id, name
LIMIT 200
