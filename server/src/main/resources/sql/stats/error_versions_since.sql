-- SPDX-License-Identifier: Apache-2.0
--
-- Error issue regression (15 §9.7, ADR-0010 C-266): per resolved group and application version the
-- last occurrence since the earliest status change of {groups} ({from}, floored to the minute).
-- The service keeps the versions whose last occurrence is after that group's own change. The
-- minute rollup is filled by its materialized view on every insert (the current minute included)
-- and sorted by (app_id, error_group_id, ...), so this reads the index granules of those groups.
-- Every kind counts: a fix that did not hold regresses whatever the transaction kind.
-- @tables error_stat_1m
SELECT error_group_id AS g,
       app_version_id AS v,
       max(last_ts) AS l
FROM {db}.{p}{rollup:error_stat_1m}
WHERE app_id = {app:UInt32}
  AND error_group_id IN {groups:Array(UInt64)}
  AND minute >= {from:DateTime('UTC')}
GROUP BY g, v
ORDER BY g, v
LIMIT 10000
