// SPDX-License-Identifier: Apache-2.0
//
// T-UI-547 (ADR-0011 C-327, docs/26 §3.3 editor): the selection of the map editor (click replaces,
// Shift or Ctrl toggles, a marquee adds what it covers, an area only when covered whole) and moving
// the selection together (a drag previews from its start, the drop snaps every moved item and is
// one step, Esc puts the start back, the group never leaves 0..10,000, a moved device makes the
// layout manual, a resize snaps the size).
// T-UI-548 (ADR-0011 C-327): undo and redo walk at least 50 steps (100 kept), a new change drops
// the redo steps, typing into one field is one step, the selection follows what still exists.
// Requirements (test/README.md §5): { type: 'req', description: 'C-327' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';

import { NO_ANNOTATIONS, type MapAnnotations } from './annotations';
import {
  allKeys,
  editorReducer,
  HISTORY_LIMIT,
  initialEditor,
  keysInRect,
  nodeKey,
  parseKey,
  sameDoc,
  translate,
  withoutAnnotations,
  type EditorDoc,
  type EditorState,
} from './editor';

const ANNOTATIONS: MapAnnotations = {
  areas: [{ id: 'a1', x: 100, y: 100, w: 300, h: 200, name: untrusted('Core'), color: 'blue' }],
  notes: [{ id: 'n1', x: 500, y: 40, text: untrusted('Carrier line') }],
  submaps: [{ id: 's1', x: 700, y: 300, mapId: '7a0a0000-0000-4000-8000-000000000002' }],
  utilizationLabels: false,
};

function doc(annotations: MapAnnotations = ANNOTATIONS): EditorDoc {
  return {
    mode: 'auto',
    positions: new Map([
      ['r1', { x: 160, y: 160 }],
      ['r2', { x: 320, y: 220 }],
      ['far', { x: 900, y: 900 }],
    ]),
    annotations,
  };
}

function run(state: EditorState, ...actions: Parameters<typeof editorReducer>[1][]): EditorState {
  return actions.reduce(editorReducer, state);
}

describe('T-UI-547 editor selection and moving together', () => {
  it('T-UI-547a click replaces, Shift or Ctrl toggles, add keeps', () => {
    let s = initialEditor(doc());
    s = run(s, { type: 'select', keys: [nodeKey('r1')], mode: 'replace' });
    expect([...s.selection]).toEqual(['node:r1']);
    s = run(s, { type: 'select', keys: ['area:a1'], mode: 'toggle' });
    expect([...s.selection].sort()).toEqual(['area:a1', 'node:r1']);
    s = run(s, { type: 'select', keys: ['node:r1'], mode: 'toggle' });
    expect([...s.selection]).toEqual(['area:a1']);
    s = run(s, { type: 'select', keys: ['note:n1', 'area:a1'], mode: 'add' });
    expect([...s.selection].sort()).toEqual(['area:a1', 'note:n1']);
    s = run(s, { type: 'select', keys: [], mode: 'replace' });
    expect(s.selection.size).toBe(0);
    // Selecting is not a change: nothing to undo.
    expect(s.past).toHaveLength(0);
  });

  it('T-UI-547b a marquee takes the devices, notes and sub-maps inside and an area only when whole', () => {
    const d = doc();
    const visible = new Set(['r1', 'r2', 'far']);
    // Inside the area: its devices, not the area.
    expect(keysInRect(d, { x: 120, y: 120, w: 260, h: 160 }, visible).sort()).toEqual([
      'node:r1',
      'node:r2',
    ]);
    // Around the area: the area too.
    expect(keysInRect(d, { x: 90, y: 90, w: 320, h: 220 }, visible).sort()).toEqual([
      'area:a1',
      'node:r1',
      'node:r2',
    ]);
    expect(keysInRect(d, { x: 480, y: 0, w: 300, h: 320 }, visible).sort()).toEqual([
      'note:n1',
      'submap:s1',
    ]);
    // Devices not drawn ("problems only") are not taken.
    expect(keysInRect(d, { x: 120, y: 120, w: 260, h: 160 }, new Set(['r2']))).toEqual(['node:r2']);
  });

  it('T-UI-547c a drag previews from its start, the drop snaps every moved item and is one step', () => {
    let s = initialEditor(doc());
    const keys = ['node:r1', 'area:a1', 'note:n1', 'submap:s1'];
    s = run(s, { type: 'drag', keys, dx: 13, dy: 7 }, { type: 'drag', keys, dx: 27, dy: 31 });
    // The preview is from the start, not cumulative.
    expect(s.doc.positions.get('r1')).toEqual({ x: 187, y: 191 });
    expect(s.past).toHaveLength(0);
    s = run(s, { type: 'dragEnd' });
    expect(s.doc.positions.get('r1')).toEqual({ x: 180, y: 200 });
    expect(s.doc.annotations.areas[0]).toMatchObject({ x: 120, y: 140, w: 300, h: 200 });
    expect(s.doc.annotations.notes[0]).toMatchObject({ x: 520, y: 80 });
    expect(s.doc.annotations.submaps[0]).toMatchObject({ x: 720, y: 340 });
    // Devices that did not move stay, and moving a device makes the layout manual.
    expect(s.doc.positions.get('r2')).toEqual({ x: 320, y: 220 });
    expect(s.doc.mode).toBe('manual');
    expect(s.past).toHaveLength(1);
    expect(s.dragStart).toBeNull();
  });

  it('T-UI-547d Esc puts the drag back; a drag that ends where it began records nothing', () => {
    let s = initialEditor(doc());
    const before = s.doc;
    s = run(s, { type: 'drag', keys: ['node:r1'], dx: 200, dy: 0 }, { type: 'dragCancel' });
    expect(s.doc).toBe(before);
    expect(s.past).toHaveLength(0);
    s = run(s, { type: 'drag', keys: ['node:r1'], dx: 4, dy: 3 }, { type: 'dragEnd' });
    expect(sameDoc(s.doc, before)).toBe(true);
    expect(s.past).toHaveLength(0);
  });

  it('T-UI-547e the group moves rigidly and never leaves 0..10,000', () => {
    const d = doc();
    const left = translate(d, ['node:r1', 'area:a1'], -500, -500);
    // The area (x 100) stops at 0 and the device keeps its distance to it.
    expect(left.annotations.areas[0]).toMatchObject({ x: 0, y: 0 });
    expect(left.positions.get('r1')).toEqual({ x: 60, y: 60 });
    const right = translate(d, ['node:far'], 20_000, 0);
    expect(right.positions.get('far')).toEqual({ x: 10_000, y: 900 });
  });

  it('T-UI-547f keyboard steps move the selection one grid step each and are recorded', () => {
    let s = initialEditor(doc());
    s = run(s, { type: 'nudge', keys: ['node:r1', 'note:n1'], dx: 20, dy: 0 });
    expect(s.doc.positions.get('r1')).toEqual({ x: 180, y: 160 });
    expect(s.doc.annotations.notes[0]).toMatchObject({ x: 520, y: 40 });
    expect(s.past).toHaveLength(1);
  });

  it('T-UI-547g a resize from the corner snaps the size on the grid and is one step', () => {
    let s = initialEditor(doc());
    s = run(s, { type: 'resize', id: 'a1', w: 333, h: 47 }, { type: 'dragEnd' });
    expect(s.doc.annotations.areas[0]).toMatchObject({ w: 340, h: 40 });
    expect(s.past).toHaveLength(1);
    // Never below one grid step.
    s = run(s, { type: 'resize', id: 'a1', w: -50, h: 0 }, { type: 'dragEnd' });
    expect(s.doc.annotations.areas[0]).toMatchObject({ w: 20, h: 20 });
  });

  it('T-UI-547h keys name their kind; every item has one', () => {
    expect(parseKey('submap:s1')).toEqual({ kind: 'submap', id: 's1' });
    expect(parseKey('node:u:abc')).toEqual({ kind: 'node', id: 'u:abc' });
    expect(parseKey('other:x')).toBeNull();
    expect(allKeys(doc())).toEqual([
      'node:r1',
      'node:r2',
      'node:far',
      'area:a1',
      'note:n1',
      'submap:s1',
    ]);
  });
});

describe('T-UI-548 undo and redo', () => {
  it('T-UI-548a undo walks at least 50 steps back and redo forward again', () => {
    let s = initialEditor(doc());
    const start = s.doc;
    for (let i = 0; i < 60; i += 1) {
      s = run(s, { type: 'nudge', keys: ['node:far'], dx: 0, dy: 20 });
    }
    expect(s.past).toHaveLength(60);
    expect(s.doc.positions.get('far')).toEqual({ x: 900, y: 2100 });
    for (let i = 0; i < 60; i += 1) s = run(s, { type: 'undo' });
    expect(sameDoc(s.doc, start)).toBe(true);
    expect(s.future).toHaveLength(60);
    for (let i = 0; i < 60; i += 1) s = run(s, { type: 'redo' });
    expect(s.doc.positions.get('far')).toEqual({ x: 900, y: 2100 });
  });

  it('T-UI-548b the history keeps the last 100 steps', () => {
    let s = initialEditor(doc());
    for (let i = 0; i < HISTORY_LIMIT + 20; i += 1) {
      s = run(s, { type: 'nudge', keys: ['node:r1'], dx: 20, dy: 0 });
    }
    expect(HISTORY_LIMIT).toBeGreaterThanOrEqual(50);
    expect(s.past).toHaveLength(HISTORY_LIMIT);
    for (let i = 0; i < HISTORY_LIMIT + 5; i += 1) s = run(s, { type: 'undo' });
    // The oldest 20 steps are gone: undo stops 20 steps after the start.
    expect(s.doc.positions.get('r1')).toEqual({ x: 160 + 20 * 20, y: 160 });
  });

  it('T-UI-548c a new change after an undo drops the redo steps', () => {
    let s = initialEditor(doc());
    s = run(
      s,
      { type: 'nudge', keys: ['node:r1'], dx: 20, dy: 0 },
      { type: 'nudge', keys: ['node:r1'], dx: 20, dy: 0 },
      { type: 'undo' },
    );
    expect(s.future).toHaveLength(1);
    s = run(s, { type: 'nudge', keys: ['node:r2'], dx: 0, dy: 20 });
    expect(s.future).toHaveLength(0);
    expect(run(s, { type: 'redo' })).toBe(s);
  });

  it('T-UI-548d typing into one field is one step; another field starts another', () => {
    const rename = (name: string) => (d: EditorDoc) => ({
      ...d,
      annotations: {
        ...d.annotations,
        areas: d.annotations.areas.map((a) => ({ ...a, name: untrusted(name) })),
      },
    });
    let s = initialEditor(doc());
    for (const name of ['C', 'Co', 'Cor', 'Core A']) {
      s = run(s, { type: 'change', change: rename(name), typing: 'area:a1:name' });
    }
    expect(s.past).toHaveLength(1);
    s = run(s, {
      type: 'change',
      change: (d) => ({ ...d, annotations: { ...d.annotations, utilizationLabels: true } }),
    });
    expect(s.past).toHaveLength(2);
    s = run(s, { type: 'undo' }, { type: 'undo' });
    expect(String(s.doc.annotations.areas[0]?.name)).toBe('Core');
  });

  it('T-UI-548e undo and a delete keep only the selection that still exists', () => {
    let s = initialEditor(doc(NO_ANNOTATIONS));
    s = run(s, {
      type: 'change',
      change: (d) => ({
        ...d,
        annotations: {
          ...d.annotations,
          notes: [{ id: 'note-1', x: 0, y: 0, text: untrusted('x') }],
        },
      }),
    });
    s = run(s, { type: 'select', keys: ['note:note-1', 'node:r1'], mode: 'replace' });
    s = run(s, { type: 'undo' });
    expect([...s.selection]).toEqual(['node:r1']);
    s = run(s, { type: 'redo' }, { type: 'select', keys: ['note:note-1'], mode: 'add' });
    s = run(s, {
      type: 'change',
      change: (d) => withoutAnnotations(d, new Set(['note:note-1', 'node:r1'])),
    });
    expect(s.doc.annotations.notes).toHaveLength(0);
    // Devices are never deleted by the editor.
    expect(s.doc.positions.has('r1')).toBe(true);
    expect([...s.selection]).toEqual(['node:r1']);
  });
});
