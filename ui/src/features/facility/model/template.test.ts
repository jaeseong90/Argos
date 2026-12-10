// SPDX-License-Identifier: Apache-2.0
//
// T-UI-536 (C-328, docs/26 4.3 (2)): the room template: 4 rows × 10 racks with hot and cold
// aisles alternating (rows face each other across a cold aisle, backs across a hot one), one
// aisle in front of every row, no aisles, cooling units and UPS along the walls and the door, the
// room growing to fit, a template too large for 60 × 40 refused, and every object placeable in the
// draft (nothing overlaps, everything inside the room).
// Requirements (test/README.md §5): { type: 'req', description: 'C-328' }
import { describe, expect, it } from 'vitest';

import { roomDraft } from '../testing/editorFixtures';

import { addItems, type NewItem, type NewRack, type NewStructure } from './draft';
import { rowFacing, templateLayout, type TemplateLayout, type TemplateSpec } from './template';

const SPEC: TemplateSpec = {
  rackRows: 4,
  racksPerRow: 10,
  depth: 1,
  aisle: 'hotCold',
  aisleWidth: 1,
  cooling: 2,
  ups: 2,
  door: true,
  prefix: '',
  digits: 2,
  uHeight: 42,
  labels: { cold: 'Cold aisle', hot: 'Hot aisle', aisle: 'Aisle' },
};

function layout(spec: TemplateSpec): TemplateLayout {
  const out = templateLayout(spec);
  if (typeof out === 'string') throw new Error(out);
  return out;
}

const racksOf = (items: readonly NewItem[]) => items.filter((i): i is NewRack => i.kind === 'rack');
const structuresOf = (items: readonly NewItem[], kind: string) =>
  items.filter((i): i is NewStructure => i.kind === 'structure' && i.structure === kind);

describe('T-UI-536 room template', () => {
  it('lays 4 rows × 10 racks with hot and cold aisles alternating', () => {
    const out = layout(SPEC);
    const racks = racksOf(out.items);
    expect(racks).toHaveLength(40);
    expect(racks.slice(0, 3).map((r) => r.name)).toEqual(['A01', 'A02', 'A03']);
    expect(racks.at(-1)?.name).toBe('D10');
    // Rows A and C face south, B and D north: A and B front to front, B and C back to back.
    const facingOfRow = (row: string) =>
      new Set(racks.filter((r) => r.name.startsWith(row)).map((r) => r.facing));
    expect(facingOfRow('A')).toEqual(new Set(['S']));
    expect(facingOfRow('B')).toEqual(new Set(['N']));
    expect(facingOfRow('C')).toEqual(new Set(['S']));
    expect(facingOfRow('D')).toEqual(new Set(['N']));
    expect([0, 1, 2, 3].map((i) => rowFacing('hotCold', i))).toEqual(['S', 'N', 'S', 'N']);
    // Five aisles from top to bottom: hot, cold, hot, cold, hot.
    const aisles = structuresOf(out.items, 'aisle').sort((a, b) => a.y - b.y);
    expect(aisles.map((a) => a.label)).toEqual([
      'Hot aisle',
      'Cold aisle',
      'Hot aisle',
      'Cold aisle',
      'Hot aisle',
    ]);
    expect(aisles.every((a) => a.w === 10 && a.h === 1)).toBe(true);
    // A cold aisle lies between the fronts of the two rows next to it.
    const rowY = (row: string) => racks.find((r) => r.name.startsWith(row))?.y ?? -1;
    const cold = aisles[1];
    expect(cold?.y).toBe(rowY('A') + 1);
    expect(rowY('B')).toBe((cold?.y ?? 0) + 1);
  });

  it('puts cooling units and UPS along the walls and the door in a corner', () => {
    const out = layout(SPEC);
    expect(out.cols).toBe(14);
    expect(out.rows).toBe(9);
    const cooling = structuresOf(out.items, 'cooling');
    const ups = structuresOf(out.items, 'ups');
    expect(cooling.map((c) => [c.x, c.y, c.w, c.h])).toEqual([
      [0, 0, 1, 2],
      [0, 2, 1, 2],
    ]);
    expect(ups.map((u) => u.x)).toEqual([13, 13]);
    expect(structuresOf(out.items, 'door').map((d) => [d.x, d.y])).toEqual([[13, 8]]);
  });

  it('places every object of the template in an empty room', () => {
    for (const aisle of ['hotCold', 'same', 'none'] as const) {
      for (const depth of [1, 2] as const) {
        const out = layout({ ...SPEC, aisle, depth });
        const draft = roomDraft({
          items: [],
          room: { ...roomDraft().room, cols: out.cols, rows: out.rows },
        });
        const added = addItems(draft, out.items);
        expect(added.ok, `${aisle} depth ${String(depth)}`).toBe(true);
      }
    }
  });

  it('faces every row the same way with one aisle in front of each', () => {
    const out = layout({ ...SPEC, aisle: 'same', rackRows: 3 });
    expect(new Set(racksOf(out.items).map((r) => r.facing))).toEqual(new Set(['S']));
    expect(structuresOf(out.items, 'aisle')).toHaveLength(3);
    const none = layout({ ...SPEC, aisle: 'none', rackRows: 3 });
    expect(structuresOf(none.items, 'aisle')).toHaveLength(0);
  });

  it('keeps a larger room and refuses a template beyond 60 × 40', () => {
    expect(templateLayout(SPEC, { cols: 30, rows: 20 })).toMatchObject({ cols: 30, rows: 20 });
    expect(templateLayout({ ...SPEC, rackRows: 20, depth: 2 })).toBe('tooLarge');
    expect(templateLayout({ ...SPEC, racksPerRow: 0 })).toBe('invalid');
  });
});
