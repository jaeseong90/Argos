// SPDX-License-Identifier: Apache-2.0
//
// API answers of the facility screens and the status board for tests (docs/14 §4.28): one site with
// two rooms, a room with two racks and an aisle, and a rack with a router, a host, a patch panel,
// a hidden and a deleted item.
import type {
  FacilityCounts,
  FacilityLocation,
  FacilityRack,
  FacilityRackItem,
  FacilityRoom,
  FacilitySite,
} from '../../../api/facility';
import type { StatusGrid } from '../../../api/statusGrid';
import { untrusted } from '../../../api/untrusted';

export const SITE_ID = '7d0a0000-0000-4000-8000-000000000001';
export const ROOM_ID = '7b0a0000-0000-4000-8000-000000000001';
export const ROOM_2_ID = '7b0a0000-0000-4000-8000-000000000002';
export const RACK_ID = '7c0a0000-0000-4000-8000-000000000001';
export const RACK_2_ID = '7c0a0000-0000-4000-8000-000000000002';
export const STRUCTURE_ID = '7e0a0000-0000-4000-8000-000000000001';
export const ITEM_ROUTER = '7f0a0000-0000-4000-8000-000000000001';
export const ITEM_HOST = '7f0a0000-0000-4000-8000-000000000002';
export const ITEM_PANEL = '7f0a0000-0000-4000-8000-000000000003';
export const ITEM_HIDDEN = '7f0a0000-0000-4000-8000-000000000004';
export const ITEM_DELETED = '7f0a0000-0000-4000-8000-000000000005';

export function counts(overrides: Partial<FacilityCounts> = {}): FacilityCounts {
  return { down: 0, warning: 0, unknown: 0, ok: 0, hidden: 0, deleted: 0, ...overrides };
}

export function sitesAnswer(): FacilitySite[] {
  return [
    {
      id: SITE_ID,
      name: untrusted('Seoul'),
      description: untrusted('Head office'),
      updated_at: '2026-12-09T09:00:00Z',
      version: 2,
      rooms: [
        {
          id: ROOM_2_ID,
          name: untrusted('Room B'),
          grid_cols: 10,
          grid_rows: 6,
          racks: 0,
          status: 'empty',
          counts: counts(),
          version: 1,
        },
        {
          id: ROOM_ID,
          name: untrusted('Room A'),
          grid_cols: 12,
          grid_rows: 8,
          racks: 2,
          status: 'down',
          counts: counts({ down: 1, ok: 2, hidden: 1, deleted: 1 }),
          version: 4,
        },
      ],
    },
  ];
}

export function roomAnswer(overrides: Partial<FacilityRoom> = {}): FacilityRoom {
  return {
    id: ROOM_ID,
    name: untrusted('Room A'),
    notes: untrusted('Raised floor'),
    site_id: SITE_ID,
    site_name: untrusted('Seoul'),
    grid_cols: 12,
    grid_rows: 8,
    status: 'down',
    counts: counts({ down: 1, ok: 2, hidden: 1, deleted: 1 }),
    as_of: '2026-12-09T10:00:00Z',
    version: 4,
    racks: [
      {
        id: RACK_ID,
        name: untrusted('A-01'),
        x: 1,
        y: 1,
        w: 1,
        h: 2,
        facing: 'S',
        u_height: 42,
        numbering: 'bottom_up',
        notes: untrusted('Top of row'),
        status: 'down',
        counts: counts({ down: 1, ok: 2, hidden: 1, deleted: 1 }),
        items: 5,
        version: 6,
      },
      {
        id: RACK_2_ID,
        name: untrusted('A-02'),
        x: 2,
        y: 1,
        w: 1,
        h: 2,
        facing: 'S',
        u_height: 42,
        numbering: 'bottom_up',
        notes: null,
        status: 'empty',
        counts: counts(),
        items: 0,
        version: 1,
      },
    ],
    structures: [
      {
        id: STRUCTURE_ID,
        kind: 'aisle',
        label: untrusted('Cold aisle'),
        x: 0,
        y: 3,
        w: 12,
        h: 1,
        version: 2,
      },
    ],
    ...overrides,
  };
}

function item(overrides: Partial<FacilityRackItem> & { id: string }): FacilityRackItem {
  return {
    u_start: 1,
    u_size: 1,
    face: 'front',
    kind: 'device',
    target: 'label',
    entity: null,
    label: null,
    notes: null,
    status: null,
    metrics: null,
    version: 1,
    ...overrides,
  };
}

export function rackAnswer(overrides: Partial<FacilityRack> = {}): FacilityRack {
  return {
    id: RACK_ID,
    name: untrusted('A-01'),
    notes: untrusted('Top of row'),
    numbering: 'bottom_up',
    room_id: ROOM_ID,
    room_name: untrusted('Room A'),
    site_id: SITE_ID,
    site_name: untrusted('Seoul'),
    x: 1,
    y: 1,
    w: 1,
    h: 2,
    facing: 'S',
    u_height: 42,
    status: 'down',
    counts: counts({ down: 1, ok: 2, hidden: 1, deleted: 1 }),
    as_of: '2026-12-09T10:00:00Z',
    version: 6,
    items: [
      item({
        id: ITEM_ROUTER,
        u_start: 40,
        u_size: 2,
        target: 'entity',
        entity: {
          id: '501',
          kind: 'network_device',
          name: untrusted('core-1'),
          address: '10.0.0.1',
          device_type: 'router',
          state: 'down',
        },
        status: 'down',
        metrics: {
          cpu_percent: 91,
          memory_percent: 40,
          temperature_max_c: null,
          interfaces_up: 20,
          interfaces_total: 24,
          open_alerts: 2,
          disk_max_percent: null,
          instances: null,
          collection_status: null,
          active_sessions: null,
          blocked_sessions: null,
        },
        notes: untrusted('Uplink to the core'),
        version: 3,
      }),
      item({
        id: ITEM_HOST,
        u_start: 30,
        u_size: 1,
        target: 'entity',
        entity: {
          id: 'h-1',
          kind: 'host',
          name: untrusted('app-01'),
          address: null,
          device_type: null,
          state: null,
        },
        status: 'ok',
        version: 2,
      }),
      item({
        id: ITEM_PANEL,
        u_start: 20,
        kind: 'patch_panel',
        label: untrusted('Patch 1'),
        version: 1,
      }),
      item({ id: ITEM_HIDDEN, u_start: 10, target: 'hidden', version: 1 }),
      item({
        id: ITEM_DELETED,
        u_start: 5,
        target: 'deleted',
        label: untrusted('old-sw'),
        version: 1,
      }),
    ],
    ...overrides,
  };
}

export function locationAnswer(): FacilityLocation[] {
  return [
    {
      site_id: SITE_ID,
      site: untrusted('Seoul'),
      room_id: ROOM_ID,
      room: untrusted('Room A'),
      rack_id: RACK_ID,
      rack: untrusted('A-01'),
      item_id: ITEM_ROUTER,
      u_start: 40,
      u_size: 2,
      face: 'front',
    },
  ];
}

export function statusGridAnswer(overrides: Partial<StatusGrid> = {}): StatusGrid {
  return {
    kind: 'network_device',
    total: 3,
    counts: counts({ down: 1, warning: 1, ok: 1 }),
    tiles: [
      {
        entity_id: '503',
        kind: 'network_device',
        name: untrusted('fw-1'),
        status: 'down',
        open_alerts: 2,
      },
      {
        entity_id: '502',
        kind: 'network_device',
        name: untrusted('access-1'),
        status: 'warning',
        open_alerts: null,
      },
      {
        entity_id: '501',
        kind: 'network_device',
        name: untrusted('core-1'),
        status: 'ok',
        open_alerts: 0,
      },
    ],
    more: 0,
    as_of: '2026-12-09T10:00:00Z',
    ...overrides,
  };
}
