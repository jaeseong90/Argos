-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V010: the raw table ndm_event of network device and interface state
-- events (docs/24 section 9.3, ADR-0011 C-307). V001 to V009 stay unchanged; this script is
-- rendered and checked like V001 (13 section 13.2, ADR-0007 C-56): placeholders {db} and {p} only,
-- every statement idempotent (IF NOT EXISTS).
--
-- One row per state change the poller or discovery reports (NdmEvent: device_down, device_up,
-- snmp_unresponsive, reboot, if_state, speed_change, profile_changed, inventory_changed,
-- engine_id_changed, discovered, missing), written by the network event writer (no WAL, like the
-- DBM tables, ADR-0011 C-306). interface_entity_id 0 = a device event. from_state and to_state
-- are state names, detail a short English text of at most 1 KiB (no collected strings). ORDER BY
-- (device_entity_id, ts) serves the device events tab; 90 days, fixed (docs/24 section 9.5).

CREATE TABLE IF NOT EXISTS {db}.{p}ndm_event
(
    ts                   DateTime64(3, 'UTC') CODEC(DoubleDelta, ZSTD(1)),
    device_entity_id     UInt64,
    interface_entity_id  UInt64,
    type                 LowCardinality(String),
    from_state           LowCardinality(String),
    to_state             LowCardinality(String),
    detail               String
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (device_entity_id, ts)
TTL toDateTime(ts) + INTERVAL 90 DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;
