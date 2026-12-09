-- SPDX-License-Identifier: Apache-2.0
--
-- DBM sample explorer totals (docs/21 section 8, ADR-0011 C-306): the matching samples and the
-- distribution of the statement elapsed time at sampling (milliseconds, samples where it is known:
-- statement_elapsed_ms >= 0), exact quantiles p50, p75, p90 and p99.
-- @tables dbm_activity
SELECT count() AS n,
       countIf(statement_elapsed_ms >= 0) AS ne,
       arrayMap(x -> toFloat64(x),
                quantilesExactIf(0.5, 0.75, 0.9, 0.99)(statement_elapsed_ms,
                                                        statement_elapsed_ms >= 0)) AS q,
       toFloat64(maxIf(statement_elapsed_ms, statement_elapsed_ms >= 0)) AS mx,
       sumIf(toFloat64(statement_elapsed_ms), statement_elapsed_ms >= 0) AS se
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'session'
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
  AND ({wait_group:String} = '' OR toString(wait_group) = {wait_group:String})
  AND ({state:String} = '' OR toString(state) = {state:String})
  AND ({user:String} = '' OR user = {user:String})
  AND ({database:String} = '' OR database = {database:String})
  AND ({application:String} = '' OR application = {application:String})
  AND ({client:String} = '' OR client_addr = {client:String})
  AND ({sig_all:UInt8} = 1 OR query_signature = {sig:UInt64})
