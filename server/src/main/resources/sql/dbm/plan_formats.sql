-- SPDX-License-Identifier: Apache-2.0
--
-- DBM plan formats (docs/21 section 8, ADR-0011 C-306): the format of each plan signature of a
-- query.
-- @tables dbm_plan
SELECT plan_signature AS ps, argMax(format, last_seen) AS fmt
FROM {db}.{p}dbm_plan
WHERE entity_id = {entity:UInt64} AND query_signature = {sig:UInt64}
GROUP BY ps
ORDER BY ps
LIMIT {limit:UInt32}
