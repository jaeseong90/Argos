-- SPDX-License-Identifier: Apache-2.0
--
-- DBM wait events by query (docs/21 section 8, ADR-0011 C-306): active client samples per query
-- signature and wait group in [from, to), the queries with most samples first.
-- @tables dbm_activity
SELECT query_signature AS s,
       count() AS n,
       countIf(wait_group IN ('none', 'cpu')) AS g_cpu,
       countIf(wait_group = 'io') AS g_io,
       countIf(wait_group = 'lock') AS g_lock,
       countIf(wait_group = 'commit_log') AS g_commit_log,
       countIf(wait_group = 'network') AS g_network,
       countIf(wait_group = 'other') AS g_other
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
  AND kind = 'session' AND state = 'active' AND background = 0
GROUP BY s
ORDER BY n DESC, s
LIMIT {limit:UInt32}
