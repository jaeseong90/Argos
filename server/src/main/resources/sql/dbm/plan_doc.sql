-- SPDX-License-Identifier: Apache-2.0
--
-- DBM plan (docs/21 sections 2 and 8, ADR-0011 C-306): the latest masked document of one plan
-- signature of a query (any query when sig_all = 1).
-- @tables dbm_plan
SELECT query_signature AS s,
       plan_signature AS ps,
       argMax(format, last_seen) AS fmt,
       argMax(plan, last_seen) AS doc,
       argMax(total_cost, last_seen) AS cost,
       argMax(estimated_rows, last_seen) AS est_rows,
       max(last_seen) AS seen
FROM {db}.{p}dbm_plan
WHERE entity_id = {entity:UInt64} AND plan_signature = {ps:UInt64}
  AND ({sig_all:UInt8} = 1 OR query_signature = {sig:UInt64})
GROUP BY s, ps
ORDER BY seen DESC
LIMIT 1
