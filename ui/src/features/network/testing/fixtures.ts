// SPDX-License-Identifier: Apache-2.0
//
// Network API answers for the Network screen tests, in the form of docs/14 §4.27 (NetworkSummary,
// NetworkDeviceRow, NetworkDeviceDetail, NetworkInterface, NetworkTrap and the administration
// views) as api/network.ts reads them. Test-only module. Ids are unsigned decimal strings; device
// strings are synthetic.

export const DEV_CORE = '501';
export const DEV_EDGE = '502';
export const DEV_UPS = '503';
export const IF_UPLINK = '601';
export const IF_ACCESS = '602';

/** One device reference (`NetworkDeviceRef`). */
export function deviceRef(
  entityId: string,
  name: string,
  state = 'up',
  address = '10.0.0.1',
): Record<string, unknown> {
  return { entity_id: entityId, device_id: `d-${entityId}`, name, state, address };
}

/** A device list row (`NetworkDeviceRow`). */
export function deviceRow(
  entityId: string,
  name: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    entity_id: entityId,
    device_id: `d-${entityId}`,
    name,
    address: '10.0.0.1',
    port: 161,
    namespace: 'default',
    state: 'up',
    collection: 'ok',
    vendor: 'Cisco',
    model: 'C9300-48P',
    type: 'switch',
    profile: 'cisco-catalyst',
    os_version: '17.9.4',
    sys_name: `${name}.lab`,
    cpu_percent: 12.5,
    memory_percent: 41,
    response_ms: 4,
    uptime_seconds: 86_400 * 12,
    last_poll_at: '2026-12-09T00:00:00.000Z',
    interfaces_total: 52,
    interfaces_monitored: 6,
    interfaces_up: 5,
    teams: [],
    ...overrides,
  };
}

/** The list summary (`NetworkSummary`). */
export function summaryBody(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    devices_total: 3,
    devices_by_state: { up: 2, down: 1 },
    down_devices: [deviceRef(DEV_EDGE, 'edge-fw-1', 'down', '10.0.0.2')],
    critical_links_down: 1,
    collection_errors: 2,
    traps_1h: 14,
    ...overrides,
  };
}

/** One device's detail (`NetworkDeviceDetail`). */
export function deviceDetail(
  row: Record<string, unknown>,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    device: row,
    enabled: true,
    state_since: '2026-12-08T22:00:00.000Z',
    availability: { h24: 0.9995, d7: 0.98, d30: null },
    sys_descr: 'Cisco IOS XE Software, Version 17.9.4',
    sys_location: 'Rack 4, Seoul DC',
    sys_contact: 'noc@example.invalid',
    serial: 'FOC2401X0AB',
    sys_object_id: '1.3.6.1.4.1.9.1.2494',
    source: 'manual',
    profile_pinned: false,
    profile_version: 3,
    counter_bits: 64,
    engine_id: '80000009030000c0ffee0001',
    last_inventory_at: '2026-12-08T00:00:00.000Z',
    ...overrides,
  };
}

/** Interface rates (`NetworkInterfaceRates`). */
export function rates(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    at: '2026-12-09T00:00:00.000Z',
    in_bps: 450_000_000,
    out_bps: 120_000_000,
    in_pps: 40_000,
    out_pps: 12_000,
    in_utilization_percent: 45,
    out_utilization_percent: 12,
    in_error_percent: 0,
    out_error_percent: 0,
    in_discard_percent: 0,
    out_discard_percent: 0,
    ...overrides,
  };
}

/** One interface (`NetworkInterface`). */
export function ifaceRow(
  ifIndex: number,
  name: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    if_index: ifIndex,
    entity_id: null,
    name,
    basis: 'ifName',
    if_name: name,
    if_descr: name,
    if_alias: null,
    if_type: 6,
    mac: '00:11:22:33:44:55',
    status: 'up',
    admin_status: 1,
    oper_status: 1,
    speed_bps: 1_000_000_000,
    custom_speed_in: null,
    custom_speed_out: null,
    expected_speed: null,
    max_speed_30d: 1_000_000_000,
    counter_bits: 64,
    last_change_ticks: null,
    last_seen: '2026-12-09T00:00:00.000Z',
    monitored: true,
    monitor_override: null,
    critical: false,
    critical_auto: false,
    critical_override: null,
    filter_reason: null,
    metric_groups: 'core,extended',
    ever_up: true,
    rates: rates(),
    ...overrides,
  };
}

/** One collection item (`NetworkItemHealth`). */
export function itemHealth(
  item: string,
  status: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    item,
    status,
    enabled: true,
    reason: null,
    hint: null,
    last_run_at: '2026-12-09T00:00:00.000Z',
    last_success_at: status === 'ok' ? '2026-12-09T00:00:00.000Z' : '2026-12-08T20:00:00.000Z',
    duration_ms: 180,
    interval_seconds: 60,
    requests: 3,
    varbinds: 42,
    get_batch: 10,
    max_repetitions: 25,
    budget_exceeded_in_a_row: 0,
    facts: {},
    ...overrides,
  };
}

/** The monitoring answer (`NetworkMonitoring`). */
export function monitoringBody(
  entityId: string,
  items: readonly Record<string, unknown>[],
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    entity_id: entityId,
    state: 'up',
    overall: 'ok',
    runner_enabled: true,
    items,
    ...overrides,
  };
}

/** One device event (`NetworkEvent`). */
export function eventRow(
  type: string,
  ts: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    ts,
    type,
    from: null,
    to: null,
    detail: null,
    interface_entity_id: null,
    ...overrides,
  };
}

/** One hardware part (`NetworkHardware`). */
export function hardwarePart(
  index: number,
  parent: number,
  cls: string,
  name: string | null,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    index,
    parent_index: parent,
    class: cls,
    name,
    descr: null,
    model: null,
    serial: null,
    hardware_rev: null,
    firmware: null,
    software: null,
    fru: null,
    ...overrides,
  };
}

/** One trap (`NetworkTrap`). */
export function trapRow(
  id: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    id,
    ts: '2026-12-09T00:00:00.000Z',
    severity: 'critical',
    trap_oid: '1.3.6.1.6.3.1.1.5.3',
    trap_name: 'linkDown',
    trap_mib: 'IF-MIB',
    device: deviceRef(DEV_CORE, 'core-sw-1'),
    device_entity_id: DEV_CORE,
    source: '10.0.0.1',
    match_method: 'agent_addr',
    namespace: 'default',
    version: 'v2c',
    engine_id: null,
    varbind_count: 3,
    repeat_count: 1,
    flags: [],
    ...overrides,
  };
}

/** The trap settings (`NetworkTrapSettings`). */
export function trapSettings(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    enabled: true,
    listening: true,
    bind: '0.0.0.0',
    port: 162,
    bound_port: 162,
    engine_id: '80003a8c04617267f5',
    error: null,
    retention_days: 30,
    privacy: {
      if_alias: 'plain',
      sys_contact: 'masked',
      sys_location: 'plain',
      trap_varbinds: 'masked',
    },
    definitions: 1840,
    definition_errors: [],
    queue_depth: 0,
    store_failing: false,
    store_waiting: 0,
    last_hour_total: 40,
    last_hour_rewritten: 0,
    results: { accepted: 38, deduplicated: 2 },
    warnings: [],
    ...overrides,
  };
}

/** One credential (`NetworkCredential`, secrets never echoed). */
export function credentialRow(
  id: string,
  name: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    id,
    name,
    version: 'v3',
    user: 'argos-ro',
    auth_protocol: 'sha256',
    priv_protocol: 'aes128',
    security_level: 'auth_priv',
    context_name: null,
    auth_passphrase_set: true,
    priv_passphrase_set: true,
    community_set: false,
    scope: ['10.0.0.0/24'],
    usage: ['poll'],
    priority: 100,
    devices: 2,
    warnings: [],
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-01T00:00:00.000Z',
    ...overrides,
  };
}

/** One device of the administration list (`NetworkDeviceSettings`). */
export function adminDevice(
  deviceId: string,
  entityId: string,
  name: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    device_id: deviceId,
    entity_id: entityId,
    identity_key: `snmp://default/10.0.0.${entityId.slice(-1)}`,
    name,
    address: `10.0.0.${entityId.slice(-1)}`,
    port: 161,
    namespace: 'default',
    credential_id: 'c-1',
    credential_learnt: null,
    profile_pin: null,
    pinned: false,
    enabled: true,
    source: 'manual',
    state: 'up',
    ping: { method: 'auto', tcp_ports: [] },
    tags: {},
    teams: [],
    items: {},
    interface_rules: {
      include_name: null,
      exclude_name: null,
      include_alias: null,
      exclude_alias: null,
      include_types: [],
      exclude_types: [],
      extended: true,
    },
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-01T00:00:00.000Z',
    ...overrides,
  };
}

/** One discovery range (`RangeView`). */
export function rangeRow(
  id: string,
  name: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    id,
    name,
    cidrs: ['10.20.0.0/24'],
    excludes: [],
    namespace: 'default',
    port: 161,
    pps: 50,
    credential_ids: ['c-1', 'c-2'],
    auto_monitor: false,
    public_ranges: false,
    enabled: true,
    interval_hours: null,
    addresses: 254,
    estimated_seconds: 11,
    last_run_at: null,
    next_run_at: null,
    ...overrides,
  };
}

/** The profiles answer (`NetworkProfiles`). */
export function profilesBody(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    profiles: [
      {
        name: 'cisco-catalyst',
        origin: 'builtin',
        vendor: 'Cisco',
        type: 'switch',
        description: 'Cisco Catalyst switches',
        chain: ['_base', '_generic-if'],
        sys_object_ids: ['1.3.6.1.4.1.9.1.*'],
        metrics: 48,
        devices: 2,
        profile_version: 3,
        overrides_builtin: false,
      },
      {
        name: 'apc-ups',
        origin: 'builtin',
        vendor: 'APC',
        type: 'ups',
        description: null,
        chain: ['_base'],
        sys_object_ids: ['1.3.6.1.4.1.318.1.3.*'],
        metrics: 12,
        devices: 0,
        profile_version: 1,
        overrides_builtin: false,
      },
      {
        name: 'local-firewall',
        origin: 'user',
        vendor: 'Example',
        type: 'firewall',
        description: 'Our firewalls',
        chain: [],
        sys_object_ids: ['1.3.6.1.4.1.99999.1'],
        metrics: 8,
        devices: 1,
        profile_version: 1,
        overrides_builtin: false,
      },
    ],
    problems: [],
    builtin_conflicts: [],
    ...overrides,
  };
}
