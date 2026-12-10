-- SPDX-License-Identifier: Apache-2.0
--
-- DBM blocking history of one query (docs/26 section 2.3, ADR-0011 C-326): at the given snapshot
-- times (Unix seconds), the session rows that take part in blocking (blocked or blocking), so
-- that each blocked or blocking row of the query finds the sessions on the other side.
-- @tables dbm_activity
SELECT ts, session_id, query_signature AS s, blocked_by, blocking_count
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'session'
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
  AND toUInt64(toUInt32(ts)) IN {times:Array(UInt64)}
  AND (notEmpty(blocked_by) OR blocking_count > 0)
ORDER BY ts DESC, session_id
LIMIT {limit:UInt32}
