-- SPDX-License-Identifier: Apache-2.0
--
-- DBM sample explorer top list (docs/21 section 8, ADR-0011 C-306): the values of one dimension
-- ({dim}: wait_group, state, user, database, application, client or signature) over the matching
-- samples, ordered by {top_by} (count, avg_elapsed or max_elapsed of the statement elapsed time).
-- @tables dbm_activity
SELECT multiIf({dim:String} = 'wait_group', toString(wait_group),
               {dim:String} = 'state', toString(state),
               {dim:String} = 'user', CAST(user AS String),
               {dim:String} = 'database', CAST(database AS String),
               {dim:String} = 'application', CAST(application AS String),
               {dim:String} = 'client', client_addr,
               toString(query_signature)) AS v,
       count() AS n,
       countIf(statement_elapsed_ms >= 0) AS ne,
       sumIf(toFloat64(statement_elapsed_ms), statement_elapsed_ms >= 0) AS se,
       toFloat64(maxIf(statement_elapsed_ms, statement_elapsed_ms >= 0)) AS mx,
       toFloat64(quantileExactIf(0.9)(statement_elapsed_ms, statement_elapsed_ms >= 0)) AS p90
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
GROUP BY v
ORDER BY multiIf({top_by:String} = 'avg_elapsed', if(ne = 0, -1, se / ne),
                 {top_by:String} = 'max_elapsed', if(ne = 0, -1, mx),
                 toFloat64(n)) DESC,
         n DESC, v
LIMIT {limit:UInt32}
