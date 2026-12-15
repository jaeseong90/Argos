-- SPDX-License-Identifier: Apache-2.0
--
-- The top processes of a host at a time (GET /hosts/{entityId}/processes, ADR-0011 C-343 (1),
-- docs/27 section 3.3.12): the rows of the newest scrape at or before {at} within two minutes
-- ({from}). A scrape that a retried export stored twice gives each name once. The rows hold the
-- executable name and figures only (no pid, command line or owner).
-- @tables host_processes
SELECT ts, name, any(processes) AS processes, any(cpu_percent) AS cpu_percent,
       any(rss_bytes) AS rss_bytes
FROM {db}.{p}host_processes
WHERE entity_id = {entity:UInt64}
  AND ts = (SELECT max(ts) FROM {db}.{p}host_processes
            WHERE entity_id = {entity:UInt64}
              AND ts >= {from:DateTime64(3, 'UTC')} AND ts <= {at:DateTime64(3, 'UTC')})
GROUP BY ts, name
ORDER BY name
LIMIT {limit:UInt32}
