// SPDX-License-Identifier: Apache-2.0
//
// T-UI-424 (ADR-0011 C-322): the facility API's answers as the floor plan and the rack elevation
// draw them.
import { describe, expect, it } from 'vitest';

import {
  ITEM_DELETED,
  ITEM_HIDDEN,
  ITEM_HOST,
  ITEM_PANEL,
  ITEM_ROUTER,
  RACK_2_ID,
  RACK_ID,
  rackAnswer,
  roomAnswer,
  STRUCTURE_ID,
} from '../testing/wireFixtures';

import { toFigures, toFloor, toRack } from './wire';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'docs/25 §3' };

describe('T-UI-424 facility answers on the drawings', () => {
  it('places racks and structures on the room grid with their state and version', () => {
    const floor = toFloor(roomAnswer());
    expect(floor.room).toEqual({ cols: 12, rows: 8 });
    expect(floor.items.map((i) => i.id)).toEqual([RACK_ID, RACK_2_ID, STRUCTURE_ID]);
    expect(floor.items[0]).toMatchObject({
      kind: 'rack',
      x: 1,
      y: 1,
      w: 1,
      h: 2,
      facing: 'S',
      health: 'down',
      down: 1,
      version: 6,
    });
    expect(floor.items[1]).toMatchObject({ kind: 'rack', health: 'empty' });
    expect(floor.items[2]).toMatchObject({
      kind: 'structure',
      structure: 'aisle',
      w: 12,
      version: 2,
    });
  });

  it('reads unknown facings, structure kinds and states safely', () => {
    const room = roomAnswer();
    const floor = toFloor({
      ...room,
      racks: room.racks.map((r) => ({
        ...r,
        facing: 'NE' as unknown as 'N',
        status: 'odd' as unknown as 'ok',
      })),
      structures: room.structures.map((s) => ({
        ...s,
        kind: 'lift' as unknown as 'aisle',
        label: null,
      })),
    });
    expect(floor.items[0]).toMatchObject({ facing: 'S', health: 'unknown' });
    expect(floor.items[2]).toMatchObject({ structure: 'other' });
    expect(String((floor.items[2] as { label: unknown }).label)).toBe('');
  });

  it('maps a rack: numbering, items by target, entity figures by kind', () => {
    const { rack, items } = toRack(rackAnswer());
    expect(rack).toMatchObject({ id: RACK_ID, uHeight: 42, numbering: 'bottom_up' });
    const byId = new Map(items.map((i) => [i.id, i]));
    const router = byId.get(ITEM_ROUTER);
    expect(router).toMatchObject({
      uStart: 40,
      uSize: 2,
      face: 'front',
      kind: 'device',
      version: 3,
    });
    expect(router?.entity).toMatchObject({ id: '501', kind: 'network_device', health: 'down' });
    expect(router?.entity?.figures.map((f) => [f.key, f.value])).toEqual([
      ['cpu', 91],
      ['memory', 40],
      ['temperature', null],
      ['interfaces', 20],
      ['alerts', 2],
    ]);
    expect(byId.get(ITEM_HOST)?.entity).toMatchObject({ kind: 'host', health: 'ok', figures: [] });
    expect(byId.get(ITEM_PANEL)).toMatchObject({
      kind: 'patch_panel',
      entity: null,
      hidden: false,
    });
    expect(byId.get(ITEM_HIDDEN)).toMatchObject({ hidden: true, deleted: false, entity: null });
    expect(byId.get(ITEM_DELETED)).toMatchObject({ hidden: false, deleted: true, entity: null });
    expect(toRack(rackAnswer({ numbering: 'top_down' })).rack.numbering).toBe('top_down');
  });

  it('keeps missing figures missing, never 0', () => {
    const empty = {
      cpu_percent: null,
      memory_percent: null,
      temperature_max_c: null,
      interfaces_up: null,
      interfaces_total: null,
      open_alerts: null,
      disk_max_percent: Number.NaN,
      instances: null,
      collection_status: null,
      active_sessions: null,
      blocked_sessions: null,
    };
    expect(toFigures('host', empty).every((f) => f.value === null)).toBe(true);
    expect(
      toFigures('database', { ...empty, collection_status: 'warning', active_sessions: 4 }),
    ).toEqual([
      { key: 'collection', value: null, unit: 'word', text: 'warning' },
      { key: 'load', value: 4, unit: 'count' },
      { key: 'blocked', value: null, unit: 'count' },
    ]);
    expect(toFigures('network_device', null)).toEqual([]);
  });
});
