-- SPDX-License-Identifier: Apache-2.0
--
-- DBM activity totals (docs/21 section 8, ADR-0011 C-306): snapshots, blocked samples and the
-- distinct blocked executions (session and query) in [from, to).
-- @tables dbm_activity
SELECT countIf(kind = 'snapshot') AS snaps,
       countIf(kind = 'session' AND notEmpty(blocked_by)) AS blocked_samples,
       uniqExactIf((session_id, query_signature), kind = 'session' AND notEmpty(blocked_by))
         AS blocked_executions
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
