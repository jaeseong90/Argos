-- SPDX-License-Identifier: Apache-2.0
--
-- DBM plan change history (docs/26 section 2.1.5, ADR-0011 C-326): per database, query and plan
-- the samples of [lookback, to) with first and last seen and the average cost and row estimate
-- (NaN: not given), for the queries that ran more than one plan in that range and were seen at or
-- after {from}. The caller keeps the plans first seen at or after {from} that follow another plan.
-- @tables dbm_plan_sample
SELECT en, s, ps, samples, first_seen, last_seen, cost, est_rows
FROM (
  SELECT en, s, ps, samples, first_seen, last_seen, cost, est_rows,
         count() OVER (PARTITION BY en, s) AS plans,
         max(last_seen) OVER (PARTITION BY en, s) AS query_last
  FROM (
    SELECT entity_id AS en,
           query_signature AS s,
           plan_signature AS ps,
           count() AS samples,
           min(ts) AS first_seen,
           max(ts) AS last_seen,
           avgIf(total_cost, isFinite(total_cost)) AS cost,
           avgIf(estimated_rows, isFinite(estimated_rows)) AS est_rows
    FROM {db}.{p}dbm_plan_sample
    WHERE entity_id IN {entities:Array(UInt64)}
      AND ts >= {lookback:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
    GROUP BY en, s, ps
  )
)
WHERE plans > 1 AND query_last >= {from:DateTime('UTC')}
ORDER BY en, s, first_seen, ps
LIMIT {limit:UInt32}
