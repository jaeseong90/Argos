-- SPDX-License-Identifier: Apache-2.0
--
-- APM metric read adapter catalog (ADR-0011 C-291, 13 §6.5): every (instance, stored series name)
-- the agents reported since {since} (app_id 0 is the server itself, not an instance entity). Read
-- every few minutes into the server's cache, never per request.
-- @tables metric_1h
SELECT instance_id, name, any(kind) AS kind
FROM {db}.{p}{rollup:metric_1h}
WHERE app_id != 0 AND hour >= {since:DateTime('UTC')}
GROUP BY instance_id, name
ORDER BY instance_id, name
LIMIT {limit:UInt32}
