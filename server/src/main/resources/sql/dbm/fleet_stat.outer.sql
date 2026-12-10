-- SPDX-License-Identifier: Apache-2.0
--
-- DBM queries across databases (docs/26 section 2.1.3, ADR-0011 C-326): the rows of the segments
-- grouped by signature and by the keys asked for (by_en: the database entity, by_db: the logical
-- database, by_user: the user), with the number of databases a signature ran on and the number of
-- groups before the limit; ordered by {sort} (total_time_ms, calls, avg_ms, rows, errors) times
-- {dir} (1 descending, -1 ascending). The engines' "other queries" (signature 0) are left out: the
-- caller's other row is the total minus the rows shown.
-- @tables dbm_query_stat, dbm_query_stat_1m, dbm_query_stat_1h
SELECT *
FROM (
  SELECT *, count() OVER () AS groups
  FROM (
    SELECT s,
           if({by_en:UInt8} = 1, en, toUInt64(0)) AS gen,
           if({by_db:UInt8} = 1, d, '') AS gd,
           if({by_user:UInt8} = 1, u, '') AS gu,
           uniqExact(en) AS dbs,
           sum(c) AS c,
           sum(t) AS t,
           sum(r) AS r,
           sum(e) AS e,
           groupBitOr(pr) AS pr
    FROM ({segments})
    WHERE s != 0
    GROUP BY s, gen, gd, gu
  )
)
ORDER BY multiIf({sort:String} = 'calls', toFloat64(c),
                 {sort:String} = 'avg_ms', if(c = 0, 0, t / c),
                 {sort:String} = 'rows', toFloat64(r),
                 {sort:String} = 'errors', toFloat64(e),
                 t) * {dir:Float64} DESC,
         s, gen, gd, gu
LIMIT {limit:UInt32}
