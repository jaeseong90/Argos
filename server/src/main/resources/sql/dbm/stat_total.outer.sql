-- SPDX-License-Identifier: Apache-2.0
--
-- DBM totals of a database over a range (docs/21 section 8, ADR-0011 C-306): calls, time, rows
-- and errors of every signature including the other-queries row (the denominator of share).
-- @tables dbm_query_stat, dbm_query_stat_1m, dbm_query_stat_1h
SELECT sum(c) AS c, sum(t) AS t, sum(r) AS r, sum(e) AS e, groupBitOr(pr) AS pr
FROM ({segments})
