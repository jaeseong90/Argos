-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V012: the raw table host_processes of the host agent's top processes
-- (docs/27 section 3.3.12, ADR-0011 C-343 (1)). V001 to V011 stay unchanged; this script is
-- rendered and checked like V001 (13 section 13.2, ADR-0007 C-56): placeholders {db} and {p} only,
-- every statement idempotent (IF NOT EXISTS).
--
-- One row per process name of one top-process scrape of one host (the host agent's top pipeline,
-- every 30 s): the processes of that name added up (count, CPU percent of one core summed over the
-- CPU states, resident memory), only the names among the top n by CPU or the top n by memory of
-- the scrape (n = the host's --top-processes, at most 50). Written by the host process writer (no
-- WAL, like the DBM and NDM tables, ADR-0011 C-306, C-307). No pid, command line, arguments,
-- owner or path is stored (SEC-143): name is the executable's name only. ORDER BY (entity_id, ts)
-- serves "the snapshot at or before a time" of one host; 8 days, fixed.

CREATE TABLE IF NOT EXISTS {db}.{p}host_processes
(
    ts           DateTime('UTC') CODEC(DoubleDelta, ZSTD(1)),
    entity_id    UInt64,
    name         LowCardinality(String),
    processes    UInt32,
    cpu_percent  Float32,
    rss_bytes    UInt64
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (entity_id, ts, name)
TTL ts + INTERVAL 8 DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;
