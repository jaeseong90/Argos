-- SPDX-License-Identifier: Apache-2.0
--
-- Filter choices of the log screen over applications and hosts (GET /logs/facets, ADR-0011 C-340):
-- lines per source, host entity and file in the range, the largest combinations first. Java agent
-- lines have entity_id 0 and no file, so they make one row per source.
-- Scope (ADR-0011 C-340): the Java agent lines of the applications the caller may see
-- ({apps_all} = 1: every application) and the host agent lines (app_id 0) of the hosts the caller
-- may see ({hosts_all} = 1: every host). {host_instances} (the Java agent instances that run on
-- a host named by the host_entity_id filter, ADR-0011 C-345 (6)) is empty here: no filter.
-- @tables logs
SELECT source, entity_id, file, count() AS c
FROM {db}.{p}logs
PREWHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
     AND ((app_id != 0 AND ({apps_all:UInt8} = 1 OR app_id IN {apps:Array(UInt32)}
                               OR instance_id IN {host_instances:Array(UInt32)}))
          OR (app_id = 0 AND entity_id != 0
              AND ({hosts_all:UInt8} = 1 OR entity_id IN {hosts:Array(UInt64)})))
GROUP BY source, entity_id, file
ORDER BY c DESC, source, entity_id, file
LIMIT {limit:UInt32}
