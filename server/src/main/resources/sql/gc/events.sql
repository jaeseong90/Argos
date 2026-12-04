-- SPDX-License-Identifier: Apache-2.0
--
-- GC events of one instance (GET /instances/{instanceId}/gc-events, the instance screen's GC
-- event table and chart markers, ADR-0010 C-282 (1)): the collections that started in
-- [from, to), newest first, at most {limit}. min_ms keeps the events of at least that duration
-- (0: all).
-- @tables gc_events
SELECT toUnixTimestamp64Milli(ts) AS ts_ms,
       duration_ms,
       collector,
       gc,
       gc_type,
       pause,
       major,
       action,
       cause,
       heap_before_bytes,
       heap_after_bytes,
       pool_names,
       pool_before_bytes,
       pool_after_bytes,
       gc_id
FROM {db}.{p}gc_events
PREWHERE app_id = {app:UInt32} AND instance_id = {instance:UInt32}
     AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
WHERE duration_ms >= {min_ms:UInt32}
ORDER BY ts DESC, gc_id DESC
LIMIT {limit:UInt32}
