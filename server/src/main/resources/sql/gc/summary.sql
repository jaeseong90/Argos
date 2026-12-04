-- SPDX-License-Identifier: Apache-2.0
--
-- The totals of the GC events of one instance in [from, to) (ADR-0010 C-282 (1)): events, pause
-- events of at least 1 s, the longest pause, the total pause time and the bytes reclaimed (heap
-- before minus heap after, never below 0 per event). Shown above the GC event table.
-- @tables gc_events
SELECT count() AS events,
       countIf(pause = 1 AND duration_ms >= 1000) AS long_pauses,
       maxIf(duration_ms, pause = 1) AS max_pause_ms,
       sumIf(toUInt64(duration_ms), pause = 1) AS pause_ms,
       sum(if(heap_before_bytes > heap_after_bytes, heap_before_bytes - heap_after_bytes, 0))
           AS reclaimed_bytes
FROM {db}.{p}gc_events
PREWHERE app_id = {app:UInt32} AND instance_id = {instance:UInt32}
     AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
