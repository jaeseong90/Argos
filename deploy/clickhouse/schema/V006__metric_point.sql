-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V006: the generic metric store (ADR-0011 C-290, C-295 (2); docs/13
-- section 3.8 and 4.8). V001 to V005 stay unchanged; this script is rendered and checked like V001
-- (13 section 13.2, ADR-0007 C-56): placeholders {db}, {p}, {retention.*} and {rollup:<table>}
-- only, every statement idempotent (IF NOT EXISTS).
--
-- metric_point: one row per point the server's metric store wrote (MetricSink: the integrations
-- runner and later collectors; never the agents, whose metrics stay in metric, C-291). The series
-- dictionary is PostgreSQL metric_series (V029): series_id = xxh3_64 of the entity id, the metric
-- name and the sorted labels. entity_id and name repeat what the series id implies so that a query
-- prunes by its entities first (ORDER BY entity_id, name, series_id, ts: the query resolves the
-- matching series in PostgreSQL, then reads entity_id IN (...) AND name = ... AND series_id IN
-- (...) of its range, docs/13 section 6.5). ts is the point's time truncated to the second; value
-- is the gauge value or the counter increase over the producer's interval (MetricKind.COUNTER is
-- already an increase, so no delta column). Day partitions and the raw metric retention (raw-days,
-- argos.retention.metric) like metric.
--
-- metric_point_1m / metric_point_1h: AggregatingMergeTree rollups with the rules of V001 (day /
-- month partitions, 1m and 1h retention, SQL SECURITY DEFINER views, the 1h view cascading from the
-- 1m table; the rebuild of deploy/clickhouse/README.md "Rollup rebuild" covers them, D-14). Measures:
-- sample_count, sum_v (avg = sum_v / sample_count), min_v, max_v and the last value of the bucket as
-- an argMax(value, ts) state (deterministic, so the rebuild digest covers it, unlike the anyLast of
-- metric_1m). Every plain column is in the sorting key.

CREATE TABLE IF NOT EXISTS {db}.{p}metric_point
(
    entity_id  UInt64,
    name       LowCardinality(String),
    series_id  UInt64,
    ts         DateTime('UTC') CODEC(DoubleDelta, ZSTD(1)),
    value      Float64 CODEC(Gorilla, ZSTD(1))
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (entity_id, name, series_id, ts)
TTL ts + INTERVAL {retention.raw-days} DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS {db}.{p}metric_point_1m
(
    entity_id     UInt64,
    name          LowCardinality(String),
    series_id     UInt64,
    minute        DateTime('UTC'),
    sample_count  SimpleAggregateFunction(sum, UInt64),
    sum_v         SimpleAggregateFunction(sum, Float64),
    min_v         SimpleAggregateFunction(min, Float64),
    max_v         SimpleAggregateFunction(max, Float64),
    last_v        AggregateFunction(argMax, Float64, DateTime('UTC'))
)
ENGINE = AggregatingMergeTree
PARTITION BY toDate(minute)
ORDER BY (entity_id, name, series_id, minute)
TTL minute + INTERVAL {retention.rollup-1m-days} DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS {db}.{p}metric_point_1h
(
    entity_id     UInt64,
    name          LowCardinality(String),
    series_id     UInt64,
    hour          DateTime('UTC'),
    sample_count  SimpleAggregateFunction(sum, UInt64),
    sum_v         SimpleAggregateFunction(sum, Float64),
    min_v         SimpleAggregateFunction(min, Float64),
    max_v         SimpleAggregateFunction(max, Float64),
    last_v        AggregateFunction(argMax, Float64, DateTime('UTC'))
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(hour)
ORDER BY (entity_id, name, series_id, hour)
TTL hour + INTERVAL {retention.rollup-1h-days} DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

-- The 1h view first (it reads the 1m table), then the 1m view (raw table), as in V001.
CREATE MATERIALIZED VIEW IF NOT EXISTS {db}.{p}metric_point_1h_mv TO {db}.{p}metric_point_1h
SQL SECURITY DEFINER AS {rollup:metric_point_1h};

CREATE MATERIALIZED VIEW IF NOT EXISTS {db}.{p}metric_point_1m_mv TO {db}.{p}metric_point_1m
SQL SECURITY DEFINER AS {rollup:metric_point_1m};
