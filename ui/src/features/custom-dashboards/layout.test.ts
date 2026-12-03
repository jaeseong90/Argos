// SPDX-License-Identifier: Apache-2.0
//
// T-UI-033 (F-U15, docs/15 §9.14): the layout model shared by pointer and keyboard editing: moves
// and resizes are clamped to the 12-column grid (width 2-12, height 1-4), the widgets they land on
// are pushed down (never overlapping, never moved up or sideways), new widgets take the first free
// slot, and the keyboard alternative maps arrows to moves, Shift + arrows to resizes and Delete to
// removal.
// Requirements (test/README.md §5): { type: 'req', description: 'F-U15' }
import { describe, expect, it } from 'vitest';

import {
  applyKeyAction,
  cellsOf,
  clampRect,
  firstFreeSlot,
  keyAction,
  layoutRows,
  moveItem,
  overlaps,
  resizeItem,
  type Placed,
} from './layout';

export const REQ = { type: 'req', description: 'F-U15' };

function noOverlaps(items: readonly Placed[]): boolean {
  return items.every((a, i) => items.every((b, j) => i === j || !overlaps(a, b)));
}

const LAYOUT: Placed[] = [
  { id: 'a', x: 0, y: 0, w: 6, h: 2 },
  { id: 'b', x: 6, y: 0, w: 6, h: 2 },
  { id: 'c', x: 0, y: 2, w: 4, h: 1 },
];

describe('T-UI-033 layout grid (docs/15 §9.14)', () => {
  it('clamps size first, then position, into the 12-column grid', () => {
    expect(clampRect({ x: 11, y: -2, w: 1, h: 9 })).toEqual({ x: 10, y: 0, w: 2, h: 4 });
    expect(clampRect({ x: -3, y: 1.6, w: 20, h: 0 })).toEqual({ x: 0, y: 2, w: 12, h: 1 });
  });

  it('moves a widget and pushes the widgets it lands on down, keeping the given order', () => {
    const moved = moveItem(LAYOUT, 'c', 4, 0);
    expect(moved.map((item) => item.id)).toEqual(['a', 'b', 'c']);
    expect(moved.find((item) => item.id === 'c')).toMatchObject({ x: 4, y: 0 });
    // a (0-5) and b (6-11) both overlap c (4-7) on row 0: pushed below it.
    expect(moved.find((item) => item.id === 'a')).toMatchObject({ x: 0, y: 1 });
    expect(moved.find((item) => item.id === 'b')).toMatchObject({ x: 6, y: 1 });
    expect(noOverlaps(moved)).toBe(true);
  });

  it('pushes recursively: a widget pushed onto another pushes that one too', () => {
    const items: Placed[] = [
      { id: 'top', x: 0, y: 0, w: 12, h: 1 },
      { id: 'mid', x: 0, y: 1, w: 12, h: 1 },
      { id: 'low', x: 0, y: 2, w: 12, h: 1 },
    ];
    const resized = resizeItem(items, 'top', 12, 3);
    expect(resized.map((item) => item.y)).toEqual([0, 3, 4]);
    expect(noOverlaps(resized)).toBe(true);
  });

  it('resizes from the left edge, never past the right edge, and ignores no-op changes', () => {
    const wide = resizeItem(LAYOUT, 'b', 9, 1);
    expect(wide.find((item) => item.id === 'b')).toMatchObject({ x: 6, w: 6, h: 1 });
    const narrow = resizeItem(LAYOUT, 'a', 1, 2);
    expect(narrow.find((item) => item.id === 'a')).toMatchObject({ w: 2 });
    expect(moveItem(LAYOUT, 'a', 0, 0)).toEqual(LAYOUT);
    expect(moveItem(LAYOUT, 'missing', 3, 3)).toEqual(LAYOUT);
  });

  it('places a new widget in the first free slot, else below everything', () => {
    expect(firstFreeSlot(LAYOUT, 4, 1)).toEqual({ x: 4, y: 2, w: 4, h: 1 });
    expect(firstFreeSlot(LAYOUT, 12, 2)).toEqual({ x: 0, y: 3, w: 12, h: 2 });
    expect(firstFreeSlot([], 6, 2)).toEqual({ x: 0, y: 0, w: 6, h: 2 });
    expect(layoutRows(LAYOUT)).toBe(3);
  });

  it('maps keys to the keyboard alternative of drag and resize', () => {
    expect(keyAction('ArrowRight', false)).toEqual({ kind: 'move', dx: 1, dy: 0 });
    expect(keyAction('ArrowUp', false)).toEqual({ kind: 'move', dx: 0, dy: -1 });
    expect(keyAction('ArrowDown', true)).toEqual({ kind: 'resize', dw: 0, dh: 1 });
    expect(keyAction('ArrowLeft', true)).toEqual({ kind: 'resize', dw: -1, dh: 0 });
    expect(keyAction('Delete', false)).toEqual({ kind: 'remove' });
    expect(keyAction('Backspace', false)).toEqual({ kind: 'remove' });
    expect(keyAction('a', false)).toBeNull();
  });

  it('applies key actions one cell at a time and keeps the layout free of overlaps', () => {
    let items = LAYOUT;
    items = applyKeyAction(items, 'c', { kind: 'move', dx: 1, dy: 0 });
    expect(items.find((item) => item.id === 'c')).toMatchObject({ x: 1, y: 2 });
    items = applyKeyAction(items, 'c', { kind: 'move', dx: 0, dy: -1 });
    // Moving c up onto a pushes a below c.
    expect(items.find((item) => item.id === 'c')).toMatchObject({ x: 1, y: 1 });
    expect(noOverlaps(items)).toBe(true);
    items = applyKeyAction(items, 'b', { kind: 'resize', dw: -2, dh: 1 });
    expect(items.find((item) => item.id === 'b')).toMatchObject({ w: 4, h: 3 });
    expect(noOverlaps(items)).toBe(true);
    // At the left edge another left move changes nothing.
    const edge = applyKeyAction(LAYOUT, 'a', { kind: 'move', dx: -1, dy: 0 });
    expect(edge).toEqual(LAYOUT);
  });

  it('turns pointer offsets into whole cells by the grid pitch', () => {
    expect(cellsOf(130, 100)).toBe(1);
    expect(cellsOf(160, 100)).toBe(2);
    expect(cellsOf(-140, 100)).toBe(-1);
    expect(cellsOf(50, 0)).toBe(0);
  });
});
