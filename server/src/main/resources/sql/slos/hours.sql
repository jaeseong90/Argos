-- SPDX-License-Identifier: Apache-2.0
--
-- SLO evaluation (ADR-0010 C-285 (9), 12 §5.10): the request counters of the HTTP transactions of
-- the SLO applications (app_stat_1h) and of the SLO services (service_stat_1h) of the whole hours
-- of the last 30 days before the current hour, summed per SLO window (7, 28 and 30 days; the
-- current hour comes from the minute rollup, slos/minutes). One row per application
-- (is_service = 0, svc = 0) and per application and service (is_service = 1); columns as there.
-- @tables app_stat_1h, service_stat_1h
SELECT app_id,
       svc,
       is_service,
       sumIf(c, h >= {f_d7:DateTime('UTC')}) AS c_d7,
       sumIf(e, h >= {f_d7:DateTime('UTC')}) AS e_d7,
       sumIf(s, h >= {f_d7:DateTime('UTC')}) AS s_d7,
       sumIf(t, h >= {f_d7:DateTime('UTC')}) AS t_d7,
       sumIf(c, h >= {f_d28:DateTime('UTC')}) AS c_d28,
       sumIf(e, h >= {f_d28:DateTime('UTC')}) AS e_d28,
       sumIf(s, h >= {f_d28:DateTime('UTC')}) AS s_d28,
       sumIf(t, h >= {f_d28:DateTime('UTC')}) AS t_d28,
       sum(c) AS c_d30,
       sum(e) AS e_d30,
       sum(s) AS s_d30,
       sum(t) AS t_d30
FROM (
    SELECT app_id, toUInt64(0) AS svc, toUInt8(0) AS is_service, hour AS h,
           count AS c, error_count AS e, apdex_satisfied AS s, apdex_tolerating AS t
    FROM {db}.{p}{rollup:app_stat_1h}
    WHERE app_id IN {apps:Array(UInt32)} AND kind = 'HTTP'
      AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
    UNION ALL
    SELECT app_id, service_id AS svc, toUInt8(1) AS is_service, hour AS h,
           count AS c, error_count AS e, apdex_satisfied AS s, apdex_tolerating AS t
    FROM {db}.{p}{rollup:service_stat_1h}
    WHERE app_id IN {service_apps:Array(UInt32)} AND kind = 'HTTP'
      AND service_id IN {services:Array(UInt64)}
      AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
)
GROUP BY app_id, svc, is_service
ORDER BY app_id, is_service, svc
LIMIT 5000
