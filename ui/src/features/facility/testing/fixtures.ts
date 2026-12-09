// SPDX-License-Identifier: Apache-2.0
//
// Test rooms, racks and items of the facility views (docs/25 §3), built with the model types:
// a 12 × 8 room with four racks and three structures, a 42 U rack (bottom-up) with a switch, a
// server, a hidden item, an item whose entity was deleted, a full-depth PDU and a rear patch panel,
// and an item whose name is an XSS payload. Test-only module.
import { untrusted } from '../../../api/untrusted';
import type { FloorItem, FloorRack, FloorStructure, Room } from '../model/floor';
import type { Rack, RackEntity, RackItem } from '../model/rack';

export const XSS_NAME = '<img src=x onerror=alert(1)>';

export const ROOM: Room = { cols: 12, rows: 8 };

export function floorRack(
  id: string,
  x: number,
  y: number,
  overrides: Partial<Omit<FloorRack, 'name'>> & { readonly name?: string } = {},
): FloorRack {
  const { name, ...rest } = overrides;
  return {
    kind: 'rack',
    id,
    name: untrusted(name ?? id),
    x,
    y,
    w: 1,
    h: 2,
    facing: 'S',
    health: 'ok',
    down: 0,
    warning: 0,
    version: 1,
    ...rest,
  };
}

export function structure(
  id: string,
  kind: FloorStructure['structure'],
  x: number,
  y: number,
  w = 1,
  h = 1,
  label = '',
): FloorStructure {
  return {
    kind: 'structure',
    id,
    structure: kind,
    label: untrusted(label),
    x,
    y,
    w,
    h,
    version: 1,
  };
}

/** Four racks in a row with an aisle in front, a pillar and a cooling unit. */
export function roomItems(): FloorItem[] {
  return [
    floorRack('r1', 1, 1, { name: 'A01', health: 'down', down: 1, warning: 2 }),
    floorRack('r2', 2, 1, { name: 'A02', health: 'warning', warning: 1 }),
    floorRack('r3', 3, 1, { name: XSS_NAME, health: 'ok' }),
    floorRack('r4', 4, 1, { name: 'A04', health: 'empty' }),
    structure('s-aisle', 'aisle', 1, 3, 2, 2, 'Cold aisle'),
    structure('s-pillar', 'pillar', 8, 4),
    structure('s-cool', 'cooling', 10, 1, 1, 2, ''),
  ];
}

export const RACK: Rack = {
  id: 'rack-1',
  name: untrusted('A01'),
  uHeight: 42,
  numbering: 'bottom_up',
};

export function entity(
  id: string,
  name: string,
  overrides: Partial<Omit<RackEntity, 'name'>> = {},
): RackEntity {
  return {
    id,
    kind: 'network_device',
    name: untrusted(name),
    health: 'ok',
    figures: [],
    ...overrides,
  };
}

export function rackItem(
  id: string,
  uStart: number,
  uSize: number,
  overrides: Partial<Omit<RackItem, 'label'>> & { readonly label?: string | null } = {},
): RackItem {
  const { label, ...rest } = overrides;
  return {
    id,
    uStart,
    uSize,
    face: 'front',
    kind: 'device',
    label: label === undefined || label === null ? null : untrusted(label),
    entity: null,
    hidden: false,
    deleted: false,
    notes: null,
    version: 1,
    ...rest,
  };
}

export function rackItems(): RackItem[] {
  return [
    rackItem('i-sw', 40, 1, {
      entity: entity('501', 'core-a', {
        health: 'down',
        figures: [
          { key: 'cpu', value: 12, unit: 'percent' },
          { key: 'memory', value: 91, unit: 'percent' },
          { key: 'interfaces', value: 46, unit: 'ratio', total: 48 },
        ],
      }),
    }),
    rackItem('i-srv', 30, 2, {
      entity: entity('h-1', 'app-host-1', {
        kind: 'host',
        health: 'ok',
        figures: [
          { key: 'cpu', value: 35, unit: 'percent' },
          { key: 'memory', value: 52, unit: 'percent' },
          { key: 'disk', value: 88, unit: 'percent' },
          { key: 'instances', value: 3, unit: 'count' },
        ],
      }),
    }),
    rackItem('i-hidden', 20, 2, { hidden: true }),
    rackItem('i-gone', 19, 1, { deleted: true, label: 'old-switch' }),
    rackItem('i-pdu', 1, 2, { face: 'full', kind: 'pdu' }),
    rackItem('i-patch', 41, 1, { face: 'rear', kind: 'patch_panel', label: XSS_NAME }),
  ];
}
