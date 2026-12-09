-- SPDX-License-Identifier: Apache-2.0
--
-- DBM sample explorer series (docs/21 section 8, ADR-0011 C-306): the matching samples per bucket
-- of {step_seconds} (aligned to the Unix epoch) and wait group.
-- @tables dbm_activity
SELECT toDateTime(intDiv(toUInt32(ts), {step_seconds:UInt32}) * {step_seconds:UInt32}, 'UTC') AS b,
       toString(wait_group) AS g,
       count() AS n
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
GROUP BY b, g
ORDER BY b, g
LIMIT 20000
