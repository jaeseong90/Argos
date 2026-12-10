// SPDX-License-Identifier: Apache-2.0
//
// T-UI-404 (C-322, docs/25 §3.1, §3.3): the floor plan editor's checks: a rack or structure stays
// inside the room and never lands on another (move, keyboard nudge, quarter turn of a 1 × 2 rack),
// the first free cell of a new rack, the rack state from its items (down > warning > unknown > ok,
// empty grey), the front marker on the side the rack faces and the cell size that fits the room.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';

import {
  cellAt,
  cellSize,
  firstFreeCell,
  frontMarker,
  healthCounts,
  healthGlyph,
  healthOf,
  moveTo,
  nextFacing,
  nudge,
  placeProblem,
  rackHealth,
  rotateRack,
  type FloorItem,
  type FloorRack,
  type FloorStructure,
} from './floor';

const room = { cols: 6, rows: 4 };

function rack(id: string, x: number, y: number, w = 1, h = 1): FloorRack {
  return {
    kind: 'rack',
    id,
    name: untrusted(id),
    x,
    y,
    w,
    h,
    facing: 'N',
    health: 'ok',
    down: 0,
    warning: 0,
    version: 1,
  };
}

function structure(id: string, x: number, y: number, w = 1, h = 1): FloorStructure {
  return {
    kind: 'structure',
    id,
    structure: 'pillar',
    label: untrusted(id),
    x,
    y,
    w,
    h,
    version: 1,
  };
}

describe('T-UI-404 floor plan model', () => {
  const items: FloorItem[] = [rack('r1', 0, 0), rack('r2', 1, 0), structure('p', 3, 1, 2, 1)];

  it('refuses places outside the room or on another item', () => {
    expect(placeProblem({ x: 5, y: 3, w: 1, h: 1 }, room, items)).toBeNull();
    expect(placeProblem({ x: 5, y: 3, w: 2, h: 1 }, room, items)).toBe('outside');
    expect(placeProblem({ x: -1, y: 0, w: 1, h: 1 }, room, items)).toBe('outside');
    // A rack is at most two cells wide (a structure may be wider: T-UI-540b).
    expect(placeProblem({ x: 0, y: 2, w: 3, h: 1, kind: 'rack' }, room, items)).toBe('size');
    expect(placeProblem({ x: 0, y: 2, w: 3, h: 1, kind: 'structure' }, room, items)).toBeNull();
    expect(placeProblem({ x: 4, y: 1, w: 1, h: 1 }, room, items)).toBe('overlap');
    // The moved item itself does not count.
    expect(placeProblem({ x: 0, y: 0, w: 1, h: 1 }, room, items, 'r1')).toBeNull();
  });

  it('moves and nudges only into free cells', () => {
    const r1 = items[0] as FloorRack;
    expect(moveTo(r1, 0, 2, room, items)).toMatchObject({ x: 0, y: 2 });
    expect(moveTo(r1, 1, 0, room, items)).toBeNull();
    expect(nudge(r1, 'ArrowRight', room, items)).toBeNull();
    expect(nudge(r1, 'ArrowDown', room, items)).toMatchObject({ x: 0, y: 1 });
    expect(nudge(r1, 'ArrowLeft', room, items)).toBeNull();
    expect(nudge(r1, 'Enter', room, items)).toBeNull();
  });

  it('turns a rack a quarter clockwise, swapping width and depth, when it fits', () => {
    const deep = rack('d', 0, 2, 1, 2);
    const turned = rotateRack(deep, room, [...items, deep]);
    expect(turned).toMatchObject({ facing: 'E', w: 2, h: 1, x: 0, y: 2 });
    // At the right edge a 1 × 2 rack cannot turn into 2 × 1.
    const edge = rack('e', 5, 2, 1, 2);
    expect(rotateRack(edge, room, [edge])).toBeNull();
    expect(['N', 'E', 'S', 'W'].map((f) => nextFacing(f as 'N'))).toEqual(['E', 'S', 'W', 'N']);
  });

  it('finds the first free cell for a new rack', () => {
    expect(firstFreeCell(room, items)).toEqual({ x: 2, y: 0 });
    // A 2 × 2 rack: row 0 is blocked by r1, r2 and the pillar; the first free square is at (0, 1).
    expect(firstFreeCell(room, items, 2, 2)).toEqual({ x: 0, y: 1 });
    const full = Array.from({ length: 24 }, (_, i) =>
      rack(`f${String(i)}`, i % 6, Math.floor(i / 6)),
    );
    expect(firstFreeCell(room, full)).toBeNull();
  });

  it('takes the worst item state as the rack state; an empty rack is empty', () => {
    expect(rackHealth(['ok', 'unknown', 'warning'])).toBe('warning');
    expect(rackHealth(['ok', 'down', 'warning'])).toBe('down');
    expect(rackHealth(['ok', 'unknown'])).toBe('unknown');
    expect(rackHealth(['empty', 'ok'])).toBe('ok');
    expect(rackHealth([])).toBe('empty');
    expect(healthOf('weird')).toBe('unknown');
    expect(healthCounts(['ok', 'ok', 'down'])).toMatchObject({ ok: 2, down: 1 });
    // A glyph for every state that has a colour.
    expect(['down', 'warning', 'unknown', 'ok'].map((h) => healthGlyph(h as 'ok'))).toEqual([
      '✕',
      '!',
      '?',
      '✓',
    ]);
  });

  it('draws the front marker on the facing side', () => {
    const r = { w: 1, h: 2 };
    expect(frontMarker({ ...r, facing: 'N' }).y1).toBeCloseTo(0.08);
    expect(frontMarker({ ...r, facing: 'S' }).y1).toBeCloseTo(1.92);
    expect(frontMarker({ ...r, facing: 'E' }).x1).toBeCloseTo(0.92);
    expect(frontMarker({ ...r, facing: 'W' }).x1).toBeCloseTo(0.08);
  });

  it('sizes cells to fit and maps a point to a cell', () => {
    expect(cellSize({ cols: 60, rows: 40 }, 1200, 520)).toBe(14);
    expect(cellSize({ cols: 10, rows: 8 }, 1200, 520)).toBe(56);
    expect(cellSize({ cols: 20, rows: 10 }, 900, 520)).toBe(45);
    expect(cellAt(95, 10, 45, room)).toEqual({ x: 2, y: 0 });
    expect(cellAt(10_000, -5, 45, room)).toEqual({ x: 5, y: 0 });
  });
});
