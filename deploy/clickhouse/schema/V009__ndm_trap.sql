-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V009: received SNMP traps and informs (docs/24 sections 8 and 9.3, ADR-0011
-- C-307, SEC-123). Rendered and checked like V001 (13 section 13.2, ADR-0007 C-56): placeholders
-- {db} and {p} only, every statement idempotent. Written by the trap listener's own writer
-- (io.argos.server.ndm.trap.TrapStore, no WAL: PD-8), never by the batch writer.
--
-- One row per stored notification: the first of a 60 second repeat window at once, then one summary
-- row at the end of the window (repeat_count = repeats, flag dedup_summary) (docs/24 section 8.6).
--   id               UUIDv7 of the row; its first 48 bits are ts in milliseconds (detail lookup)
--   ts               receive time (a summary row: the last repeat)
--   device_entity_id the matched NETWORK_DEVICE entity, 0 when unmatched (admins only)
--   namespace        the device namespace, empty when unmatched
--   source_ip        UDP source (IPv4 mapped); the container gateway when Docker rewrote it
--   version          SNMP version
--   credential_id    the trap credential that authenticated it
--   trap_oid         notification OID (v1: RFC 3584 snmpTraps.n or <enterprise>.0.<specific>)
--   trap_name        definition name, trap_mib its MIB, both empty without definition
--   severity         override, else definition, else info
--   v1_*             v1 PDU fields (NULL for v2c and v3); v1_agent_addr NULL for 0.0.0.0
--   engine_id        v3 authoritative engine ID of a trap (lower-case hex), empty otherwise
--   match_method     docs/24 section 8.4 step
--   flags            source_rewritten, dedup_summary, truncated, auth_no_priv, inform
--   repeat_count     1, or the repeats of a summary row
--   uptime_ticks     sysUpTime.0 or the v1 time-stamp (1/100 s)
--   vb_*             varbinds in received order without sysUpTime.0 and snmpTrapOID.0: OID, name
--                    of the definition (empty when unknown), type (SnmpValue type key) and value
--                    text, masked before storage (sensitive varbinds '****', docs/24 section 14).
--                    Parallel arrays (docs/24 9.3 "Array(Tuple(...))" as four arrays, one writer).
--
-- Retention: 30 days by default; the trap settings (7 to 90 days) change it with MODIFY TTL ...
-- SETTINGS materialize_ttl_after_modify = 0. The operator retention step leaves the table alone
-- (RetentionPlanner governs only the named APM tables). The emergency retention drops its day
-- partitions with the log lines (EmergencyOrder).

CREATE TABLE IF NOT EXISTS {db}.{p}ndm_trap
(
    id                UUID,
    ts                DateTime64(3, 'UTC') CODEC(DoubleDelta, ZSTD(1)),
    device_entity_id  UInt64,
    namespace         LowCardinality(String),
    source_ip         IPv6,
    version           Enum8('v1' = 1, 'v2c' = 2, 'v3' = 3),
    credential_id     UUID,
    trap_oid          String,
    trap_name         LowCardinality(String),
    trap_mib          LowCardinality(String),
    severity          Enum8('info' = 1, 'warning' = 2, 'critical' = 3),
    v1_enterprise     Nullable(String),
    v1_generic        Nullable(UInt8),
    v1_specific       Nullable(UInt32),
    v1_agent_addr     Nullable(IPv6),
    engine_id         String,
    match_method      Enum8('engine_id' = 1, 'agent_addr' = 2, 'trap_address' = 3, 'source' = 4, 'unmatched' = 5),
    flags             Array(LowCardinality(String)),
    repeat_count      UInt32,
    uptime_ticks      Nullable(UInt32),
    vb_oid            Array(String) CODEC(ZSTD(3)),
    vb_name           Array(String) CODEC(ZSTD(3)),
    vb_type           Array(LowCardinality(String)),
    vb_value          Array(String) CODEC(ZSTD(3))
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (device_entity_id, ts)
TTL toDateTime(ts) + INTERVAL 30 DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;
