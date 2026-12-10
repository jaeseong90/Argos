-- SPDX-License-Identifier: Apache-2.0
--
-- DBM queries of a database (docs/26 section 2.2 "계획 변경", ADR-0011 C-326): per signature and
-- bucket the calls and the time, for the average latency before and after a plan change.
-- @tables dbm_query_stat, dbm_query_stat_1m, dbm_query_stat_1h
SELECT s, b, sum(c) AS c, sum(t) AS t
FROM ({segments})
GROUP BY s, b
ORDER BY s, b
LIMIT {max_rows:UInt32}
