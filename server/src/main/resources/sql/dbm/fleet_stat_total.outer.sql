-- SPDX-License-Identifier: Apache-2.0
--
-- DBM queries across databases (docs/26 section 2.1.3, ADR-0011 C-326): the totals of the segments
-- (the share of each row) and the number of distinct signatures.
-- @tables dbm_query_stat, dbm_query_stat_1m, dbm_query_stat_1h
SELECT sum(c) AS c, sum(t) AS t, sum(r) AS r, sum(e) AS e, groupBitOr(pr) AS pr,
       uniqExact(s) AS signatures
FROM ({segments})
