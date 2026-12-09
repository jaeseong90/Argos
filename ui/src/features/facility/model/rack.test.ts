// SPDX-License-Identifier: Apache-2.0
//
// T-UI-405 (C-322, docs/25 §3.2): rack units numbered both ways (bottom_up: U1 at the bottom;
// top_down: U1 at the top) with the item drawn at the same units either way, front, rear and full
// items (full in both columns), occupancy.
// T-UI-406 (C-322, docs/25 §3.3): the rack editor's checks: inside the rack (U1 to the top unit),
// size 1 to 20, no overlap on a shared face (front with front, rear with rear, full with anything),
// moving by units and by the arrow keys (up is up whatever the numbering), the free starts of a new
// item, and how an item is named (entity, label, deleted target, hidden: SEC-132).
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }, { type: 'req', description: 'SEC-132' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';

import {
  facesShare,
  freeStarts,
  itemHealth,
  itemsOfSide,
  itemTitle,
  mountProblem,
  moveToUnit,
  nudgeUnit,
  occupancy,
  sidesOf,
  startAtRow,
  topRow,
  uLabel,
  type Rack,
  type RackItem,
} from './rack';

function item(id: string, uStart: number, uSize: number, face: RackItem['face']): RackItem {
  return {
    id,
    uStart,
    uSize,
    face,
    kind: 'device',
    label: untrusted(id),
    entity: null,
    hidden: false,
    deleted: false,
    notes: null,
    version: 1,
  };
}

const bottomUp: Rack = { id: 'r', name: untrusted('R1'), uHeight: 42, numbering: 'bottom_up' };
const topDown: Rack = { ...bottomUp, numbering: 'top_down' };

describe('T-UI-405 rack units and columns', () => {
  it('numbers units from the bottom or from the top', () => {
    expect(uLabel(0, 42, 'bottom_up')).toBe(42);
    expect(uLabel(41, 42, 'bottom_up')).toBe(1);
    expect(uLabel(0, 42, 'top_down')).toBe(1);
    expect(uLabel(41, 42, 'top_down')).toBe(42);
  });

  it('draws an item over its units in either numbering', () => {
    // U1-U2 of a bottom-up rack: the two bottom rows (40, 41).
    expect(topRow(1, 2, 42, 'bottom_up')).toBe(40);
    // U1-U2 of a top-down rack: the two top rows.
    expect(topRow(1, 2, 42, 'top_down')).toBe(0);
    // U40-U42 bottom up: the top three rows.
    expect(topRow(40, 3, 42, 'bottom_up')).toBe(0);
    // Rows shown against the labels agree with the units.
    for (const numbering of ['bottom_up', 'top_down'] as const) {
      const top = topRow(10, 4, 42, numbering);
      const labels = [0, 1, 2, 3].map((i) => uLabel(top + i, 42, numbering)).sort((a, b) => a - b);
      expect(labels).toEqual([10, 11, 12, 13]);
      expect(startAtRow(top, 4, 42, numbering)).toBe(10);
    }
  });

  it('puts front and rear items in one column and full items in both', () => {
    expect(sidesOf('front')).toEqual(['front']);
    expect(sidesOf('rear')).toEqual(['rear']);
    expect(sidesOf('full')).toEqual(['front', 'rear']);
    const items = [item('a', 1, 1, 'front'), item('b', 5, 2, 'full'), item('c', 3, 1, 'rear')];
    expect(itemsOfSide(items, 'front', bottomUp).map((i) => i.id)).toEqual(['b', 'a']);
    expect(itemsOfSide(items, 'rear', topDown).map((i) => i.id)).toEqual(['c', 'b']);
    expect(occupancy(bottomUp, items)).toEqual({ front: 3, rear: 3, freeFront: 39, freeRear: 39 });
  });
});

describe('T-UI-406 rack editor checks', () => {
  const items = [item('a', 1, 2, 'front'), item('b', 10, 1, 'rear'), item('c', 20, 4, 'full')];

  it('refuses a size, start or end outside the rack', () => {
    expect(mountProblem({ uStart: 1, uSize: 0, face: 'front' }, bottomUp, [])).toBe('size');
    expect(mountProblem({ uStart: 1, uSize: 21, face: 'front' }, bottomUp, [])).toBe('size');
    expect(mountProblem({ uStart: 0, uSize: 1, face: 'front' }, bottomUp, [])).toBe('below');
    expect(mountProblem({ uStart: 41, uSize: 3, face: 'front' }, bottomUp, [])).toBe('above');
    expect(mountProblem({ uStart: 40, uSize: 3, face: 'front' }, bottomUp, [])).toBeNull();
  });

  it('refuses overlaps on a shared face only', () => {
    expect(facesShare('front', 'rear')).toBe(false);
    expect(facesShare('full', 'rear')).toBe(true);
    // Rear at U1-U2 beside a front item: allowed.
    expect(mountProblem({ uStart: 1, uSize: 2, face: 'rear' }, bottomUp, items)).toBeNull();
    // Front at U2 on the front item: refused.
    expect(mountProblem({ uStart: 2, uSize: 1, face: 'front' }, bottomUp, items)).toBe('overlap');
    // Full at U10 over the rear item: refused.
    expect(mountProblem({ uStart: 10, uSize: 1, face: 'full' }, bottomUp, items)).toBe('overlap');
    // Anything at U21 over the full item: refused.
    expect(mountProblem({ uStart: 21, uSize: 1, face: 'rear' }, bottomUp, items)).toBe('overlap');
  });

  it('moves by units and by arrow keys, up meaning up the drawing', () => {
    const a = items[0] as RackItem;
    expect(moveToUnit(a, 3, bottomUp, items)).toMatchObject({ uStart: 3 });
    expect(moveToUnit(a, 19, bottomUp, items)).toBeNull();
    // Bottom up: ArrowUp raises the unit number.
    expect(nudgeUnit(a, 'ArrowUp', bottomUp, items)).toMatchObject({ uStart: 2 });
    expect(nudgeUnit(a, 'ArrowDown', bottomUp, items)).toBeNull();
    // Top down: ArrowUp lowers it (U1 is at the top).
    const b = item('b', 5, 1, 'front');
    expect(nudgeUnit(b, 'ArrowUp', topDown, [b])).toMatchObject({ uStart: 4 });
    expect(nudgeUnit(b, 'ArrowDown', topDown, [b])).toMatchObject({ uStart: 6 });
    expect(nudgeUnit(b, 'ArrowLeft', topDown, [b])).toBeNull();
  });

  it('lists the free starts of a new item', () => {
    const small: Rack = { ...bottomUp, uHeight: 6 };
    const placed = [item('x', 2, 2, 'front'), item('y', 5, 1, 'full')];
    expect(freeStarts(small, placed, 'front', 1)).toEqual([1, 4, 6]);
    expect(freeStarts(small, placed, 'rear', 2)).toEqual([1, 2, 3]);
    expect(freeStarts(small, placed, 'full', 2)).toEqual([]);
  });

  it('names an item by its entity, its label, a deleted target or hides it', () => {
    const base = item('i', 1, 1, 'front');
    expect(itemTitle({ ...base, hidden: true })).toEqual({ kind: 'hidden' });
    expect(itemHealth({ ...base, hidden: true })).toBe('unknown');
    expect(
      itemTitle({
        ...base,
        entity: { id: 'e', kind: 'host', name: untrusted('db-01'), health: 'down', figures: [] },
      }),
    ).toEqual({ kind: 'entity', name: 'db-01' });
    expect(itemTitle({ ...base, deleted: true, label: untrusted('old-sw') })).toEqual({
      kind: 'deleted',
      name: 'old-sw',
    });
    expect(itemTitle({ ...base, label: null })).toEqual({ kind: 'kind', itemKind: 'device' });
    expect(itemHealth(base)).toBe('empty');
  });
});
