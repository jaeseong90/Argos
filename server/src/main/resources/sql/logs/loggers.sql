-- SPDX-License-Identifier: Apache-2.0
--
-- Loggers of an application in a time range (GET /apps/{appId}/logs/loggers, ADR-0010 C-280 (7)):
-- the logger filter's choices, most lines first.
-- @tables logs
SELECT logger, count() AS c
FROM {db}.{p}logs
PREWHERE app_id = {app:UInt32}
     AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
GROUP BY logger
ORDER BY c DESC, logger
LIMIT {limit:UInt32}
