// SPDX-License-Identifier: Apache-2.0
//
// API answers of the topology screens for tests (docs/14 §4.28): a small campus (core, two access
// switches, a firewall and a neighbour Argos does not monitor), its saved map and one link's detail.
import type {
  NetworkTopology,
  TopologyAnnotations,
  TopologyLinkDetailWire,
  TopologyLinkEndDetailWire,
  TopologyLinkWire,
  TopologyMapDetail,
  TopologyMapSummary,
  TopologyNodeWire,
} from '../../../api/topology';
import { untrusted } from '../../../api/untrusted';

export const MAP_ID = '7a0a0000-0000-4000-8000-000000000001';
export const LINK_CORE_ACCESS = '00000000000000a1';
export const LINK_CORE_FW = '00000000000000a2';
export const LINK_ACCESS_NEIGHBOUR = '00000000000000a3';
export const NEIGHBOUR_ID = 'u:0000000000000abc';

export function wireNode(
  id: string,
  name: string,
  overrides: Partial<TopologyNodeWire> = {},
): TopologyNodeWire {
  return {
    id,
    kind: 'device',
    entity_id: id,
    name: untrusted(name),
    address: '10.0.0.1',
    chassis_id: null,
    device_type: 'switch',
    namespace: 'default',
    vendor: untrusted('Example'),
    location: null,
    neighbors_collected_at: '2026-12-09T10:00:00Z',
    neighbors_stale: false,
    open_alerts: 0,
    state: 'up',
    teams: [],
    ...overrides,
  };
}

export function wireLink(
  id: string,
  a: string,
  b: string,
  overrides: Partial<TopologyLinkWire> = {},
): TopologyLinkWire {
  return {
    id,
    a: { node: a, interface: untrusted('Gi0/1'), if_index: 1, interface_entity_id: null },
    b: { node: b, interface: untrusted('Gi0/24'), if_index: 24, interface_entity_id: null },
    members: 1,
    members_down: 0,
    manual_links: 0,
    observed: 'both_sides',
    protocols: ['lldp'],
    speed_bps: 1_000_000_000,
    stale: false,
    status: 'ok',
    utilization_percent: 12,
    ...overrides,
  };
}

/** The campus: core-1 — access-1 (ok), core-1 — fw-1 (down), access-1 — a neighbour. */
export function campusAnswer(overrides: Partial<NetworkTopology> = {}): NetworkTopology {
  return {
    nodes: [
      wireNode('501', 'core-1', { device_type: 'router' }),
      wireNode('502', 'access-1', {
        location: {
          site: untrusted('Seoul'),
          site_id: '7d0a0000-0000-4000-8000-000000000001',
          room: untrusted('Room A'),
          room_id: '7b0a0000-0000-4000-8000-000000000001',
          rack: untrusted('A-01'),
          rack_id: '7c0a0000-0000-4000-8000-000000000001',
          u_start: 40,
        },
      }),
      wireNode('503', 'fw-1', { device_type: 'firewall', state: 'down', open_alerts: 2 }),
      wireNode(NEIGHBOUR_ID, 'printer-9', {
        kind: 'unmanaged',
        entity_id: null,
        address: '10.9.9.9',
        device_type: null,
        namespace: null,
        vendor: null,
        neighbors_collected_at: null,
        state: 'unknown',
      }),
    ],
    links: [
      wireLink(LINK_CORE_ACCESS, '501', '502'),
      wireLink(LINK_CORE_FW, '501', '503', { status: 'down', members_down: 1 }),
      wireLink(LINK_ACCESS_NEIGHBOUR, '502', NEIGHBOUR_ID, { observed: 'one_side' }),
    ],
    dependencies: [],
    hidden_devices: 0,
    truncated: false,
    as_of: '2026-12-09T10:00:00Z',
    util_threshold: 80,
    map: null,
    ...overrides,
  };
}

/** A saved map without annotations (docs/14 §4.28: the lists are empty, never absent). */
export const NO_WIRE_ANNOTATIONS: TopologyAnnotations = {
  areas: [],
  notes: [],
  submaps: [],
  utilization_labels: false,
};

export function mapSummary(overrides: Partial<TopologyMapSummary> = {}): TopologyMapSummary {
  return {
    id: MAP_ID,
    name: untrusted('Core network'),
    description: null,
    hidden_devices: 0,
    layout_mode: 'manual',
    positions: 3,
    scope: {
      teams: [],
      namespaces: [],
      device_types: [],
      tags: [],
      devices: [],
      include_unmanaged: true,
      include_dependencies: true,
      util_threshold: 80,
    },
    updated_at: '2026-12-09T09:00:00Z',
    updated_by: untrusted('operator'),
    version: 3,
    ...overrides,
  };
}

export function mapDetail(overrides: Partial<TopologyMapDetail> = {}): TopologyMapDetail {
  // A detail has the layout itself instead of the summary's position count.
  const summary: Partial<TopologyMapSummary> = mapSummary();
  delete summary.positions;
  return {
    ...(summary as Omit<TopologyMapSummary, 'positions'>),
    created_at: '2026-12-01T09:00:00Z',
    layout: { '501': [0, 0], '502': [200, 0], '503': [0, 200] },
    annotations: NO_WIRE_ANNOTATIONS,
    ...overrides,
  };
}

function endDetail(
  node: string,
  name: string,
  overrides: Partial<TopologyLinkEndDetailWire> = {},
): TopologyLinkEndDetailWire {
  return {
    node,
    node_name: untrusted(name),
    interface: untrusted('Gi0/1'),
    interface_entity_id: null,
    if_index: 1,
    admin_status: 1,
    oper_status: 1,
    monitored: true,
    status: 'up',
    speed_bps: 1_000_000_000,
    in_bps: 120_000_000,
    out_bps: 80_000_000,
    in_utilization_percent: 12,
    out_utilization_percent: 8,
    in_error_percent: 0,
    out_error_percent: 0,
    rates_at: '2026-12-09T10:00:00Z',
    ...overrides,
  };
}

export function linkDetailAnswer(): TopologyLinkDetailWire {
  const answer = campusAnswer();
  const [core, access] = answer.nodes;
  if (core === undefined || access === undefined) {
    throw new Error('campus nodes');
  }
  return {
    id: LINK_CORE_ACCESS,
    a: core,
    b: access,
    status: 'ok',
    util_threshold: 80,
    members: [
      {
        id: 'm1',
        a: endDetail('501', 'core-1'),
        b: endDetail('502', 'access-1', { interface: untrusted('Gi0/24'), if_index: 24 }),
        observed: 'both_sides',
        manual_link_id: null,
        protocols: ['lldp'],
        stale: false,
        status: 'ok',
        last_seen: '2026-12-09T10:00:00Z',
      },
    ],
  };
}
