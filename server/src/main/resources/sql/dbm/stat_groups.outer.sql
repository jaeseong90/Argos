-- SPDX-License-Identifier: Apache-2.0
--
-- DBM query groups (docs/21 section 8, ADR-0011 C-306; Datadog Query Metrics "group by"): the
-- groups of the range by database and/or user (by_db, by_user) filtered by database and user
-- (empty: all), each with its sums and the number of distinct queries, with the number of groups
-- before the limit. The other-queries rows (signature 0, every query outside a window's top 200)
-- make one group of their own (o = 1), first so that the limit never drops it (the API shows it
-- last); then the sort key {sort} (total_time_ms, calls, avg_ms, rows, errors) times {dir}.
-- @tables dbm_query_stat, dbm_query_stat_1m, dbm_query_stat_1h
SELECT *
FROM (
  SELECT *, count() OVER () AS groups
  FROM (
    SELECT if(s = 0, 1, 0) AS o,
           if(s = 0 OR {by_db:UInt8} = 0, '', d) AS gd,
           if(s = 0 OR {by_user:UInt8} = 0, '', u) AS gu,
           sum(c) AS c,
           sum(t) AS t,
           sum(r) AS r,
           sum(e) AS e,
           groupBitOr(pr) AS pr,
           uniqExactIf(s, s != 0) AS q
    FROM ({segments})
    WHERE ({database:String} = '' OR d = {database:String})
      AND ({user:String} = '' OR u = {user:String})
    GROUP BY o, gd, gu
  )
)
ORDER BY o DESC,
         multiIf({sort:String} = 'calls', toFloat64(c),
                 {sort:String} = 'avg_ms', if(c = 0, 0, t / c),
                 {sort:String} = 'rows', toFloat64(r),
                 {sort:String} = 'errors', toFloat64(e),
                 t) * {dir:Float64} DESC,
         gd, gu
LIMIT {limit:UInt32}
