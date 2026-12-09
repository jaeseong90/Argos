-- SPDX-License-Identifier: Apache-2.0
--
-- DBM database list (docs/21 section 8, ADR-0011 C-306): raw fragment, calls and time per
-- database of the list.
-- @tables dbm_query_stat
SELECT entity_id AS en, sum(calls) AS c, sum(total_time_ms) AS t
FROM {db}.{p}dbm_query_stat
WHERE entity_id IN {entities:Array(UInt64)}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY en
