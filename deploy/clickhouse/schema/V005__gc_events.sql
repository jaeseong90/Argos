-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V005: the raw table gc_events of the garbage collections the agents
-- report (ADR-0010 C-282 (1), docs/13 section 3.7). V001 to V004 stay unchanged; this script is
-- rendered and checked like V001 (13 section 13.2, ADR-0007 C-56): placeholders {db}, {p} and
-- {retention.*} only, every statement idempotent (IF NOT EXISTS).
--
-- One row per GcEvent of a MetricBatch (11 section 4.3), written by the WAL batch writer from the
-- metric records. Day partitions and ttl_only_drop_parts with the retention of the raw metrics
-- (raw-days, argos.retention.metric-raw), ORDER BY (app_id, instance_id, ts) serves the instance
-- screen's GC event table and chart markers. collector, gc, gc_type, action and cause are JVM
-- constants (no collected application data); the D-25 labels gc and gc_type are those of the
-- metric jvm_gc_* series. The heap pools are the 4 with the most used bytes before the collection,
-- three parallel arrays. late: received - ts > 60 s (D-15).

CREATE TABLE IF NOT EXISTS {db}.{p}gc_events
(
    app_id             UInt32,
    env                LowCardinality(String),
    instance_id        UInt32,
    ts                 DateTime64(3, 'UTC') CODEC(DoubleDelta, ZSTD(1)), -- start of the collection
    duration_ms        UInt32,
    collector          LowCardinality(String),                  -- "G1 Young Generation"
    gc                 LowCardinality(String),                  -- D-25 gc label ("g1")
    gc_type            LowCardinality(String),                  -- D-25 gc_type label ("young")
    pause              UInt8,                                   -- stop-the-world time (D-25)
    major              UInt8,
    action             LowCardinality(String),                  -- "end of minor GC"
    cause              LowCardinality(String),                  -- "G1 Evacuation Pause"
    heap_before_bytes  UInt64,
    heap_after_bytes   UInt64,
    pool_names         Array(LowCardinality(String)),
    pool_before_bytes  Array(UInt64),
    pool_after_bytes   Array(UInt64),
    gc_id              UInt64,
    late               UInt8
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (app_id, instance_id, ts)
TTL toDateTime(ts) + INTERVAL {retention.raw-days} DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;
