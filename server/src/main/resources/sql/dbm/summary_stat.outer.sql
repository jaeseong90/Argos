-- SPDX-License-Identifier: Apache-2.0
--
-- DBM database list (docs/21 section 8, ADR-0011 C-306): calls and time per database.
-- @tables dbm_query_stat, dbm_query_stat_1m, dbm_query_stat_1h
SELECT en, sum(c) AS c, sum(t) AS t
FROM ({segments})
GROUP BY en
ORDER BY en
LIMIT {limit:UInt32}
