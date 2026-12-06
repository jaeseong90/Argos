-- SPDX-License-Identifier: Apache-2.0
--
-- SLO detail charts (ADR-0010 C-285 (9), 14 §4.21): hourly request counters of the HTTP
-- transactions of the application over the SLO window: whole hours from the hour rollup
-- before the current hour, the current hour from the minute rollup (bucketed to its hour). Columns
-- as slos/minutes.
-- @tables app_stat_1h, app_stat_1m
SELECT b,
       sum(c) AS c,
       sum(e) AS e,
       sum(s) AS s,
       sum(t) AS t
FROM (
    SELECT hour AS b, count AS c, error_count AS e, apdex_satisfied AS s, apdex_tolerating AS t
    FROM {db}.{p}{rollup:app_stat_1h}
    WHERE app_id = {app:UInt32} AND kind = 'HTTP'
      AND hour >= {from:DateTime('UTC')} AND hour < {hour_now:DateTime('UTC')}
    UNION ALL
    SELECT toStartOfHour(minute) AS b, count AS c, error_count AS e, apdex_satisfied AS s,
           apdex_tolerating AS t
    FROM {db}.{p}{rollup:app_stat_1m}
    WHERE app_id = {app:UInt32} AND kind = 'HTTP'
      AND minute >= {hour_now:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
)
GROUP BY b
ORDER BY b
LIMIT 800
