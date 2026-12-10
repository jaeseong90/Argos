-- SPDX-License-Identifier: Apache-2.0
--
-- DBM fleet sample explorer (docs/26 section 2.1.3, ADR-0011 C-326): the sampled sessions of
-- [from, to) on the databases of the scope matching the filters (empty: any; sig_all = 1: any
-- query), the latest first, or the longest running statement first when sort is 'elapsed'.
-- @tables dbm_activity
SELECT entity_id AS en, ts, session_id, database, user, application, client_addr,
       toString(state) AS state, background, toString(wait_group) AS wait_group, wait_event,
       query_signature AS s, text_truncated, statement_elapsed_ms, transaction_elapsed_ms,
       state_elapsed_ms, blocked_by, blocking_count, root_blocker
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
ORDER BY if({sort:String} = 'elapsed', statement_elapsed_ms, 0) DESC, ts DESC, entity_id, session_id
LIMIT {limit:UInt32}
