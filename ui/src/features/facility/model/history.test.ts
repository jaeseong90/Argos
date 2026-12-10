// SPDX-License-Identifier: Apache-2.0
//
// T-UI-540 (C-328, docs/26 4.2, 4.3): undo and redo of an edit session at least 50 steps deep
// (Ctrl+Z, Ctrl+Y, Ctrl+Shift+Z; a change after an undo drops the redo steps; the oldest step goes
// first past the limit), and the size limits of drawing and resizing: a rack 1 to 2 cells, a
// structure 1 to 60 × 1 to 40 (the old two-cell cap on every object is gone), a long aisle or a
// wall drawn across the room, a resize that leaves the room or lands on another object refused,
// and a quarter turn and a paste with the next rack names.
// Requirements (test/README.md §5): { type: 'req', description: 'C-328' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { roomDraft } from '../testing/editorFixtures';

import { addItems, pasteItems, resizeItem, rotateItems, toNewItems, type RoomDraft } from './draft';
import { maxSize, placeProblem, sizeAllowed } from './floor';
import {
  HISTORY_LIMIT,
  canRedo,
  canUndo,
  commit,
  historyKey,
  redo,
  startHistory,
  undo,
} from './history';

describe('T-UI-540a undo and redo', () => {
  it('undoes and redoes at least 50 steps', () => {
    expect(HISTORY_LIMIT).toBeGreaterThanOrEqual(50);
    let h = startHistory(0);
    for (let i = 1; i <= 60; i += 1) h = commit(h, i);
    for (let i = 0; i < 60; i += 1) h = undo(h);
    expect(h.present).toBe(0);
    expect(canUndo(h)).toBe(false);
    for (let i = 0; i < 60; i += 1) h = redo(h);
    expect(h.present).toBe(60);
    expect(canRedo(h)).toBe(false);
  });

  it('drops the redo steps on a new change and the oldest step past the limit', () => {
    let h = commit(commit(startHistory('a'), 'b'), 'c');
    h = undo(h);
    expect(h.present).toBe('b');
    h = commit(h, 'd');
    expect(canRedo(h)).toBe(false);
    expect(h.past).toEqual(['a', 'b']);
    let long = startHistory(0);
    for (let i = 1; i <= HISTORY_LIMIT + 5; i += 1) long = commit(long, i);
    expect(long.past).toHaveLength(HISTORY_LIMIT);
    expect(long.past[0]).toBe(5);
    expect(commit(long, long.present)).toBe(long);
  });

  it('knows the shortcuts', () => {
    const key = (k: string, mods: { ctrl?: boolean; meta?: boolean; shift?: boolean } = {}) =>
      historyKey({
        key: k,
        ctrlKey: mods.ctrl ?? false,
        metaKey: mods.meta ?? false,
        shiftKey: mods.shift ?? false,
      });
    expect(key('z', { ctrl: true })).toBe('undo');
    expect(key('Z', { ctrl: true, shift: true })).toBe('redo');
    expect(key('y', { ctrl: true })).toBe('redo');
    expect(key('z', { meta: true })).toBe('undo');
    expect(key('z')).toBeNull();
  });
});

describe('T-UI-540b drawing and resizing limits', () => {
  const room = { cols: 60, rows: 40 };

  it('keeps a rack to two cells and lets a structure span the room', () => {
    expect(maxSize('rack')).toEqual({ w: 2, h: 2 });
    expect(maxSize('structure')).toEqual({ w: 60, h: 40 });
    expect(sizeAllowed({ x: 0, y: 0, w: 2, h: 2, kind: 'rack' })).toBe(true);
    expect(sizeAllowed({ x: 0, y: 0, w: 3, h: 1, kind: 'rack' })).toBe(false);
    expect(sizeAllowed({ x: 0, y: 0, w: 60, h: 40, kind: 'structure' })).toBe(true);
    expect(sizeAllowed({ x: 0, y: 0, w: 61, h: 1, kind: 'structure' })).toBe(false);
    expect(sizeAllowed({ x: 0, y: 0, w: 0, h: 1, kind: 'structure' })).toBe(false);
    expect(placeProblem({ x: 0, y: 0, w: 60, h: 1, kind: 'structure' }, room, [])).toBeNull();
    expect(placeProblem({ x: 1, y: 0, w: 60, h: 1, kind: 'structure' }, room, [])).toBe('outside');
  });

  it('draws a ten-cell aisle and a wall across the room', () => {
    const added = addItems(roomDraft(), [
      { kind: 'structure', structure: 'aisle', x: 1, y: 5, w: 10, h: 1 },
      { kind: 'structure', structure: 'wall', x: 0, y: 7, w: 12, h: 1 },
    ]);
    expect(added.ok).toBe(true);
  });

  it('refuses a resize past the limits, out of the room or onto another object', () => {
    const draft = roomDraft();
    expect(resizeItem(draft, 's-aisle', { x: 0, y: 3, w: 12, h: 2 }).ok).toBe(true);
    expect(resizeItem(draft, 's-aisle', { x: 0, y: 3, w: 13, h: 1 })).toMatchObject({
      problem: 'outside',
    });
    expect(resizeItem(draft, 'r-a01', { x: 1, y: 1, w: 3, h: 2 })).toMatchObject({
      problem: 'size',
    });
    expect(resizeItem(draft, 'r-a01', { x: 1, y: 1, w: 2, h: 2 })).toMatchObject({
      problem: 'overlap',
    });
    expect(resizeItem(draft, 's-aisle', { x: 0, y: 2, w: 6, h: 2 })).toMatchObject({
      problem: 'overlap',
    });
  });

  it('turns a rack a quarter and pastes copies with the next names', () => {
    const draft: RoomDraft = roomDraft();
    const turned = rotateItems(draft, ['r-a02']);
    // A02 (2,1) 1 × 2 facing S → 2 × 1 facing W: it would cover (3,1), which is free.
    expect(turned).toMatchObject({ ok: true });
    if (turned.ok) {
      expect(turned.draft.items.find((i) => i.key === 'r-a02')).toMatchObject({
        w: 2,
        h: 1,
        facing: 'W',
      });
    }
    const clip = toNewItems(draft.items.filter((i) => i.kind === 'rack'));
    const pasted = pasteItems(draft, clip);
    expect(pasted?.ok).toBe(true);
    if (pasted?.ok === true) {
      const names = pasted.draft.items.flatMap((i) => (i.kind === 'rack' ? [i.name] : []));
      expect(names).toEqual(['A01', 'A02', 'A03', 'A04']);
      // Pasted to the right of the originals.
      expect(pasted.draft.items.slice(-2).map((i) => [i.x, i.y])).toEqual([
        [3, 1],
        [4, 1],
      ]);
    }
    expect(untrusted('A01')).toBe('A01');
  });
});
