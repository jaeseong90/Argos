-- SPDX-License-Identifier: Apache-2.0
--
-- DBM PostgreSQL plans with a sequential scan seen in [from, to) (docs/21 section 5.5 missing index,
-- ADR-0011 C-323): the latest masked document per query and plan, newest first. Only the
-- PostgreSQL JSON format; the caller reads the Seq Scan nodes and their Filter columns.
-- @tables dbm_plan
SELECT query_signature AS s,
       plan_signature AS ps,
       argMax(plan, last_seen) AS doc,
       max(last_seen) AS seen
FROM {db}.{p}dbm_plan
WHERE entity_id = {entity:UInt64}
  AND last_seen >= {from:DateTime('UTC')} AND last_seen < {to:DateTime('UTC')}
  AND format = 'postgresql_json'
GROUP BY s, ps
HAVING position(doc, 'Seq Scan') > 0
ORDER BY seen DESC, s, ps
LIMIT {limit:UInt32}
