-- SPDX-License-Identifier: Apache-2.0
--
-- DBM plans of a query (docs/21 sections 2 and 8, ADR-0011 C-306): per plan signature the samples
-- in [from, to), first and last seen, and the average cost and row estimate (NaN: not given).
-- @tables dbm_plan_sample
SELECT plan_signature AS ps,
       count() AS samples,
       min(ts) AS first_seen,
       max(ts) AS last_seen,
       avgIf(total_cost, isFinite(total_cost)) AS cost,
       avgIf(estimated_rows, isFinite(estimated_rows)) AS est_rows
FROM {db}.{p}dbm_plan_sample
WHERE entity_id = {entity:UInt64} AND query_signature = {sig:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY ps
ORDER BY last_seen DESC, ps
LIMIT {limit:UInt32}
