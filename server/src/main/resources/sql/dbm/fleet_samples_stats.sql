-- SPDX-License-Identifier: Apache-2.0
--
-- DBM fleet sample explorer totals (docs/26 section 2.1.3, ADR-0011 C-326): the matching samples on
-- the databases of the scope, the databases they came from and the distribution of the statement
-- elapsed time at sampling (milliseconds, samples where it is known: statement_elapsed_ms >= 0),
-- exact quantiles p50, p75, p90 and p99.
-- @tables dbm_activity
SELECT count() AS n,
       uniqExact(entity_id) AS dbs,
       countIf(statement_elapsed_ms >= 0) AS ne,
       arrayMap(x -> toFloat64(x),
                quantilesExactIf(0.5, 0.75, 0.9, 0.99)(statement_elapsed_ms,
                                                        statement_elapsed_ms >= 0)) AS q,
       toFloat64(maxIf(statement_elapsed_ms, statement_elapsed_ms >= 0)) AS mx,
       sumIf(toFloat64(statement_elapsed_ms), statement_elapsed_ms >= 0) AS se
FROM {db}.{p}dbm_activity
WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'session'
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
  AND ({wait_group:String} = '' OR toString(wait_group) = {wait_group:String})
  AND ({state:String} = '' OR toString(state) = {state:String})
  AND ({user:String} = '' OR user = {user:String})
  AND ({database:String} = '' OR database = {database:String})
  AND ({application:String} = '' OR application = {application:String})
  AND ({client:String} = '' OR client_addr = {client:String})
  AND ({sig_all:UInt8} = 1 OR query_signature = {sig:UInt64})
