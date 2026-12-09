-- SPDX-License-Identifier: Apache-2.0
--
-- DBM recommendations (docs/21 section 1, ADR-0011 C-306): queries seen running longer than
-- {min_ms} in [from, to): the longest run and the samples.
-- @tables dbm_activity
SELECT query_signature AS s, max(statement_elapsed_ms) AS max_ms, count() AS samples
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'session' AND state = 'active'
  AND query_signature != 0 AND statement_elapsed_ms > {min_ms:UInt32}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY s
ORDER BY max_ms DESC, s
LIMIT {limit:UInt32}
