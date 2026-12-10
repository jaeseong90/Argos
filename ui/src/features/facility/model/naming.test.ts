// SPDX-License-Identifier: Apache-2.0
//
// T-UI-535 (C-328, docs/26 4.3 (1), 4.4): rack names of the floor plan editor: the row rule
// (prefix + row + fixed digits), row letters past Z, the next free names of copies (the trailing
// number continues after the highest number in use, never a taken name, ignoring case), the name
// checks the server applies, and the rack row tool: placement in both directions, depth, facing,
// the preview's problems (outside, overlap, taken name) and "extend row".
// Requirements (test/README.md §5): { type: 'req', description: 'C-328' }
import { describe, expect, it } from 'vitest';

import { draftRack, roomDraft } from '../testing/editorFixtures';

import { addItems } from './draft';
import { formatName, nameProblem, nextNames, rackName, rowLabel, splitName } from './naming';
import {
  defaultFacing,
  extendRow,
  rowFromLine,
  rowProblems,
  rowRacks,
  type RowSpec,
} from './rowTool';

const SPEC: RowSpec = {
  prefix: '',
  row: 'B',
  digits: 2,
  start: 1,
  count: 10,
  x: 1,
  y: 5,
  direction: 'horizontal',
  facing: 'S',
  depth: 1,
  uHeight: 42,
};

describe('T-UI-535a rack names', () => {
  it('splits and formats names with fixed digits', () => {
    expect(splitName('A09')).toEqual({ stem: 'A', number: 9, digits: 2 });
    expect(splitName('core')).toEqual({ stem: 'core', number: null, digits: 0 });
    expect(formatName('A', 3, 2)).toBe('A03');
    expect(formatName('A', 100, 2)).toBe('A100');
    expect(rackName('DC1-', 'C', 3, 7)).toBe('DC1-C007');
  });

  it('labels template rows A..Z then AA, AB', () => {
    expect([0, 1, 25, 26, 27, 51, 52].map(rowLabel)).toEqual([
      'A',
      'B',
      'Z',
      'AA',
      'AB',
      'AZ',
      'BA',
    ]);
  });

  it('gives copies the next free numbers after the highest in use', () => {
    const taken = ['A01', 'A02', 'a10', 'B01', 'core'];
    expect(nextNames(taken, ['A03'])).toEqual(['A11']);
    expect(nextNames(taken, ['A01', 'A02', 'B01'])).toEqual(['A11', 'A12', 'B02']);
    expect(nextNames(taken, ['core', 'core'])).toEqual(['core-2', 'core-3']);
    expect(nextNames(['A9'], ['A9'])).toEqual(['A10']);
  });

  it('refuses the names the server refuses', () => {
    expect(nameProblem('', [])).toBe('required');
    expect(nameProblem('x'.repeat(33), [])).toBe('tooLong');
    expect(nameProblem('~tmp', [])).toBe('tilde');
    expect(nameProblem('A\u000701', [])).toBe('control');
    expect(nameProblem('a01', ['A01'])).toBe('taken');
    expect(nameProblem('A03', ['A01'])).toBeNull();
  });
});

describe('T-UI-535b rack row tool', () => {
  it('lays a horizontal row named A01..A10 facing one way', () => {
    const racks = rowRacks(SPEC);
    expect(racks.map((r) => r.name)).toEqual([
      'B01',
      'B02',
      'B03',
      'B04',
      'B05',
      'B06',
      'B07',
      'B08',
      'B09',
      'B10',
    ]);
    expect(racks.map((r) => [r.x, r.y, r.w, r.h])).toEqual(
      Array.from({ length: 10 }, (_, i) => [1 + i, 5, 1, 1]),
    );
    expect(new Set(racks.map((r) => r.facing))).toEqual(new Set(['S']));
  });

  it('lays a vertical row two cells deep', () => {
    const racks = rowRacks({ ...SPEC, direction: 'vertical', depth: 2, count: 3, facing: 'E' });
    expect(racks.map((r) => [r.x, r.y, r.w, r.h, r.facing])).toEqual([
      [1, 5, 2, 1, 'E'],
      [1, 6, 2, 1, 'E'],
      [1, 7, 2, 1, 'E'],
    ]);
    expect(defaultFacing('vertical')).toBe('E');
    expect(defaultFacing('horizontal')).toBe('S');
  });

  it('marks the racks of the preview that cannot be placed', () => {
    const draft = roomDraft();
    // Row 1 holds A01 (1,1) and A02 (2,1); the room is 12 wide.
    const racks = rowRacks({ ...SPEC, prefix: 'X', row: 'A', y: 1, x: 0, count: 13 });
    const problems = rowProblems(racks, draft);
    expect(problems[0]).toBeNull();
    expect(problems[1]).toBe('overlap');
    expect(problems[2]).toBe('overlap');
    expect(problems[12]).toBe('outside');
    const named = rowRacks({ ...SPEC, row: 'A', y: 6, x: 0, count: 2 });
    expect(rowProblems(named, draft)).toEqual(['taken', 'taken']);
  });

  it('turns a drag from one cell to another into a row', () => {
    expect(rowFromLine({ x: 2, y: 4 }, { x: 7, y: 5 })).toEqual({
      x: 2,
      y: 4,
      direction: 'horizontal',
      count: 6,
    });
    expect(rowFromLine({ x: 2, y: 6 }, { x: 3, y: 1 })).toEqual({
      x: 2,
      y: 1,
      direction: 'vertical',
      count: 6,
    });
  });

  it('extends a row after its last rack, continuing the numbers', () => {
    const row = [
      draftRack('a', 1, 5, { name: 'C01', h: 1 }),
      draftRack('b', 2, 5, { name: 'C02', h: 1, facing: 'N', uHeight: 48 }),
    ];
    const more = extendRow(row, 3);
    expect(more?.map((r) => [r.name, r.x, r.y, r.facing, r.uHeight])).toEqual([
      ['C03', 3, 5, 'N', 48],
      ['C04', 4, 5, 'N', 48],
      ['C05', 5, 5, 'N', 48],
    ]);
    expect(extendRow([draftRack('a', 1, 1), draftRack('b', 3, 4)], 2)).toBeNull();
    const added = addItems(roomDraft({ items: row }), more ?? []);
    expect(added.ok).toBe(true);
  });
});
