-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V004: the raw table logs of collected application log lines (ADR-0010
-- C-280, docs/13 section 3.6). V001 to V003 stay unchanged; this script is rendered and checked like
-- V001 (13 section 13.2, ADR-0007 C-56): placeholders {db}, {p} and {retention.*} only, every
-- statement idempotent (IF NOT EXISTS).
--
-- One row per LogRecord of a LogBatch (11 section 4.3). Day partitions and ttl_only_drop_parts, so
-- the retention (argos.retention.logs, 7 days, 1 to 90) drops whole days; ORDER BY (app_id, ts)
-- serves the screen's time range per application. The message is masked twice (agent and server,
-- 12 section 3.5). idx_message is a token bloom filter (tokenbf_v1) for the text search by token
-- (hasToken); idx_tx and idx_trace serve the Logs tab of the transaction and trace screens.
-- logger and thread are LowCardinality strings: the dictionary encoding of ClickHouse is the logger
-- name dictionary of C-280 (6). level uses the LogLevel numbers of the protocol.

CREATE TABLE IF NOT EXISTS {db}.{p}logs
(
    app_id           UInt32,
    env              LowCardinality(String),
    instance_id      UInt32,
    ts               DateTime64(3, 'UTC') CODEC(DoubleDelta, ZSTD(1)),
    level            Enum8('ERROR' = 1, 'WARN' = 2, 'INFO' = 3),
    logger           LowCardinality(String),
    thread           LowCardinality(String),
    message          String CODEC(ZSTD(3)),                   -- masked by agent and server, <= 8 KiB
    tx_id            UInt64,                                  -- 0 outside a transaction
    trace_id         FixedString(16),                         -- zero bytes outside a transaction
    span_id          UInt64 CODEC(NONE),
    exception_class  LowCardinality(String),                  -- '' without a throwable
    stack            String CODEC(ZSTD(3)),                   -- masked, <= 64 frames, <= 16 KiB
    truncated        UInt8,
    mdc              Map(LowCardinality(String), String),     -- logs.mdc-keys only, masked
    late             UInt8,                                   -- received - ts > 60 s (D-15)
    INDEX idx_message message  TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX idx_tx      tx_id    TYPE bloom_filter(0.01) GRANULARITY 4,
    INDEX idx_trace   trace_id TYPE bloom_filter(0.01) GRANULARITY 4
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (app_id, ts)
TTL toDateTime(ts) + INTERVAL {retention.logs-days} DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000,
         index_granularity = 8192;
