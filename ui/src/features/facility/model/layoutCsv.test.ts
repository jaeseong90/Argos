// SPDX-License-Identifier: Apache-2.0
//
// T-UI-539 (C-328, docs/26 4.5): the layout CSV: export of a draft (header, racks by name,
// structures by place, a formula-like label behind an apostrophe) and import of it again with
// nothing to change (round trip), a tab-separated paste from a spreadsheet with and without a
// header, a rack row of an existing name updating that rack, every refused row with its reasons
// (unknown type, name rules, numbers, facing, U height, kind, size, outside, overlap, a name twice),
// two racks swapping places in one file, replace mode removing objects the file leaves out, and
// the 2,000 row limit.
// Requirements (test/README.md §5): { type: 'req', description: 'C-328' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { draftStructure, roomDraft } from '../testing/editorFixtures';

import { roomBatch } from './batch';
import {
  exportLayout,
  importLayout,
  LAYOUT_ROWS_MAX,
  parseDelimited,
  type LayoutImport,
} from './layoutCsv';

function rowsOf(result: LayoutImport) {
  return result.rows.map((r) => [r.line, r.action, r.reasons]);
}

describe('T-UI-539 layout CSV', () => {
  it('exports the draft and imports it again without a change (round trip)', () => {
    const base = roomDraft({
      items: [
        ...roomDraft().items,
        draftStructure('s-ups', 11, 0, { structure: 'ups', w: 1, h: 2, label: '=SUM(A1)' }),
      ],
    });
    const csv = exportLayout(base);
    const lines = csv.replace('﻿', '').trim().split('\r\n');
    expect(lines[0]).toBe('type,name,x,y,w,h,facing,u_height,kind,label');
    expect(lines[1]).toBe('rack,A01,1,1,1,2,S,42,,');
    expect(lines[2]).toBe('rack,A02,1,1,1,2,S,42,,'.replace('1,1,1,2', '2,1,1,2'));
    expect(lines).toContain("structure,,11,0,1,2,,,ups,'=SUM(A1)");
    const back = importLayout(csv, base);
    expect(back.fileProblem).toBeNull();
    expect(back.counts).toEqual({ create: 0, update: 0, unchanged: 4, remove: 0, refused: 0 });
    expect(back.draft).not.toBeNull();
    if (back.draft === null) return;
    expect(roomBatch(base, back.draft, 1).ops).toEqual([]);
    expect(back.draft.items.find((i) => i.key === 's-ups')).toMatchObject({ label: '=SUM(A1)' });
  });

  it('reads a tab-separated paste with or without a header', () => {
    const header = 'type\tname\tx\ty\tw\th\tfacing\tu_height\tkind\tlabel\n';
    const row = 'rack\tB01\t5\t5\t1\t1\tN\t48\t\t\n';
    expect(parseDelimited(header + row)[1]).toEqual([
      'rack',
      'B01',
      '5',
      '5',
      '1',
      '1',
      'N',
      '48',
      '',
      '',
    ]);
    for (const text of [header + row, row]) {
      const result = importLayout(text, roomDraft());
      expect(rowsOf(result)).toEqual([[text === row ? 1 : 2, 'create', []]]);
      expect(result.draft?.items.find((i) => i.kind === 'rack' && i.name === 'B01')).toMatchObject({
        x: 5,
        y: 5,
        facing: 'N',
        uHeight: 48,
      });
    }
    // Columns in another order, quoted cells, defaults for w, h, facing and U height.
    const reordered = 'name,type,y,x,label\n"C,01",rack,6,9,\n';
    const result = importLayout(reordered, roomDraft());
    expect(result.draft?.items.find((i) => i.kind === 'rack' && i.name === 'C,01')).toMatchObject({
      x: 9,
      y: 6,
      w: 1,
      h: 1,
      facing: 'S',
      uHeight: 42,
    });
  });

  it('updates the rack of the same name and swaps two racks in one file', () => {
    const text = ['type,name,x,y,w,h', 'rack,a02,1,1,1,2', 'rack,A01,2,1,1,2'].join('\n');
    const result = importLayout(text, roomDraft());
    expect(rowsOf(result)).toEqual([
      [2, 'update', []],
      [3, 'update', []],
    ]);
    const base = roomDraft();
    expect(result.draft === null ? [] : roomBatch(base, result.draft, 1).ops).toEqual([
      { op: 'update', target: 'rack', id: 'r-a02', version: 3, name: 'a02', x: 1 },
      { op: 'update', target: 'rack', id: 'r-a01', version: 3, x: 2 },
    ]);
  });

  it('says why each refused row is refused', () => {
    const text = [
      'type,name,x,y,w,h,facing,u_height,kind,label',
      'cabinet,X,1,1,1,1,,,,',
      'rack,,6,6,1,1,,,,',
      'rack,~tmp,7,6,1,1,,,,',
      'rack,B02,x,6,1,1,,,,',
      'rack,B03,8,6,1,1,Q,99,,',
      'rack,B04,9,6,3,1,,,,',
      'rack,B05,11,7,1,2,,,,',
      'rack,B06,1,1,1,1,,,,',
      'structure,,0,0,1,1,,,hall,',
      `structure,,0,6,2,1,,,aisle,${'L'.repeat(33)}`,
      'rack,B07,10,0,1,1,,,,',
      'rack,b07,10,1,1,1,,,,',
    ].join('\n');
    const result = importLayout(text, roomDraft());
    expect(result.draft).toBeNull();
    expect(rowsOf(result)).toEqual([
      [2, 'refused', ['type']],
      [3, 'refused', ['name']],
      [4, 'refused', ['nameTilde']],
      [5, 'refused', ['number']],
      [6, 'refused', ['facing', 'uHeight']],
      [7, 'refused', ['size']],
      [8, 'refused', ['outside']],
      [9, 'refused', ['overlap']],
      [10, 'refused', ['kind']],
      [11, 'refused', ['label']],
      [12, 'create', []],
      [13, 'refused', ['duplicate']],
    ]);
    expect(result.counts.refused).toBe(11);
  });

  it('removes what the file leaves out in replace mode and caps the rows', () => {
    const text = 'type,name,x,y\nrack,A01,1,1\n';
    const merge = importLayout(text, roomDraft());
    // An update keeps what the row leaves empty (A01 stays two cells deep).
    expect(merge.draft?.items.find((i) => i.key === 'r-a01')).toMatchObject({ h: 2 });
    expect(merge.draft?.items).toHaveLength(3);
    const replace = importLayout(text, roomDraft(), { replace: true });
    expect(replace.counts.remove).toBe(2);
    expect(replace.draft?.items.map((i) => i.key)).toEqual(['r-a01']);
    const many = `type,name,x,y\n${'rack,Z,0,0\n'.repeat(LAYOUT_ROWS_MAX + 1)}`;
    expect(importLayout(many, roomDraft()).fileProblem).toBe('tooManyRows');
    expect(importLayout('', roomDraft()).fileProblem).toBe('empty');
    expect(untrusted('x')).toBe('x');
  });
});
