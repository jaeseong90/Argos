-- SPDX-License-Identifier: Apache-2.0
--
-- SLO evaluation (ADR-0010 C-285 (9), 12 §5.10): the request counters of the HTTP transactions of
-- the SLO applications (app_stat_1m) and of the SLO services (service_stat_1m) over the last 24
-- hours up to the current minute, summed per burn-rate window (5 min, 30 min, 1 h, 2 h, 6 h, 24 h)
-- and for the current hour (cur: added to the whole hours of slos/hours for the SLO window). One
-- row per application (is_service = 0, svc = 0) and per application and service (is_service = 1).
-- c = count, e = error_count (the error of the error rate), s = apdex_satisfied (elapsed <= T),
-- t = apdex_tolerating (T < elapsed <= 4 T).
-- @tables app_stat_1m, service_stat_1m
SELECT app_id,
       svc,
       is_service,
       sumIf(c, m >= {f_m5:DateTime('UTC')}) AS c_m5,
       sumIf(e, m >= {f_m5:DateTime('UTC')}) AS e_m5,
       sumIf(s, m >= {f_m5:DateTime('UTC')}) AS s_m5,
       sumIf(t, m >= {f_m5:DateTime('UTC')}) AS t_m5,
       sumIf(c, m >= {f_m30:DateTime('UTC')}) AS c_m30,
       sumIf(e, m >= {f_m30:DateTime('UTC')}) AS e_m30,
       sumIf(s, m >= {f_m30:DateTime('UTC')}) AS s_m30,
       sumIf(t, m >= {f_m30:DateTime('UTC')}) AS t_m30,
       sumIf(c, m >= {f_h1:DateTime('UTC')}) AS c_h1,
       sumIf(e, m >= {f_h1:DateTime('UTC')}) AS e_h1,
       sumIf(s, m >= {f_h1:DateTime('UTC')}) AS s_h1,
       sumIf(t, m >= {f_h1:DateTime('UTC')}) AS t_h1,
       sumIf(c, m >= {f_h2:DateTime('UTC')}) AS c_h2,
       sumIf(e, m >= {f_h2:DateTime('UTC')}) AS e_h2,
       sumIf(s, m >= {f_h2:DateTime('UTC')}) AS s_h2,
       sumIf(t, m >= {f_h2:DateTime('UTC')}) AS t_h2,
       sumIf(c, m >= {f_h6:DateTime('UTC')}) AS c_h6,
       sumIf(e, m >= {f_h6:DateTime('UTC')}) AS e_h6,
       sumIf(s, m >= {f_h6:DateTime('UTC')}) AS s_h6,
       sumIf(t, m >= {f_h6:DateTime('UTC')}) AS t_h6,
       sum(c) AS c_h24,
       sum(e) AS e_h24,
       sum(s) AS s_h24,
       sum(t) AS t_h24,
       sumIf(c, m >= {hour_now:DateTime('UTC')}) AS c_cur,
       sumIf(e, m >= {hour_now:DateTime('UTC')}) AS e_cur,
       sumIf(s, m >= {hour_now:DateTime('UTC')}) AS s_cur,
       sumIf(t, m >= {hour_now:DateTime('UTC')}) AS t_cur
FROM (
    SELECT app_id, toUInt64(0) AS svc, toUInt8(0) AS is_service, minute AS m,
           count AS c, error_count AS e, apdex_satisfied AS s, apdex_tolerating AS t
    FROM {db}.{p}{rollup:app_stat_1m}
    WHERE app_id IN {apps:Array(UInt32)} AND kind = 'HTTP'
      AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
    UNION ALL
    SELECT app_id, service_id AS svc, toUInt8(1) AS is_service, minute AS m,
           count AS c, error_count AS e, apdex_satisfied AS s, apdex_tolerating AS t
    FROM {db}.{p}{rollup:service_stat_1m}
    WHERE app_id IN {service_apps:Array(UInt32)} AND kind = 'HTTP'
      AND service_id IN {services:Array(UInt64)}
      AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
)
GROUP BY app_id, svc, is_service
ORDER BY app_id, is_service, svc
LIMIT 5000
