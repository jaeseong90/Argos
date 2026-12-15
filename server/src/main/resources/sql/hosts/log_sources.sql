-- SPDX-License-Identifier: Apache-2.0
--
-- The log files a host agent host sent in the last 24 hours (GET /hosts/{entityId}/log-sources,
-- ADR-0011 C-343 (5), docs/27 section 3.3.11): per source and file the last line time and the lines
-- of the last hour; the server joins them with the log sources of the host's applied settings.
-- Host agent lines have app_id 0 and the host entity.
-- @tables logs
SELECT source, file, max(ts) AS last_line, countIf(ts >= {hour:DateTime64(3, 'UTC')}) AS lines_1h,
       count() AS lines_24h
FROM {db}.{p}logs
PREWHERE app_id = 0 AND entity_id = {entity:UInt64}
     AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
GROUP BY source, file
ORDER BY source, file
LIMIT {limit:UInt32}
