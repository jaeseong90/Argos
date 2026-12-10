// SPDX-License-Identifier: Apache-2.0
//
// T-UI-546 (ADR-0011 C-327, docs/26 §3.4, docs/14 §4.28 annotations): map annotations as the editor
// keeps them and as the save sends them: names 1 to 64 and notes 1 to 256 characters (counted as
// the server counts them), new lines only in notes, six colours (an unknown one reads as blue), at
// most 50 of each kind, ids unique across kinds, coordinates rounded into 0..10,000, a sub-map
// node needs a map that still exists, no annotations are sent as none, and the sub-map states of
// the graph answer by node id.
// Requirements (test/README.md §5): { type: 'req', description: 'C-327' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';

import {
  annotationProblems,
  annotationsRequestOf,
  areaNameProblem,
  charCount,
  isEmpty,
  MAX_AREA_NAME,
  MAX_NOTE_TEXT,
  NO_ANNOTATIONS,
  newAnnotationId,
  noteLines,
  NOTE_LINES,
  noteTextProblem,
  submapGlyph,
  SUBMAP_STATUSES,
  toAnnotations,
  toSubmapStates,
  type MapAnnotations,
} from './annotations';

const OTHER_MAP = '7a0a0000-0000-4000-8000-000000000002';

describe('T-UI-546 map annotations', () => {
  it('T-UI-546a an area name has 1 to 64 characters and no control characters', () => {
    expect(areaNameProblem('')).toBe('required');
    expect(areaNameProblem('   ')).toBe('required');
    expect(areaNameProblem('x'.repeat(MAX_AREA_NAME))).toBeNull();
    expect(areaNameProblem(` ${'x'.repeat(MAX_AREA_NAME)} `)).toBeNull();
    expect(areaNameProblem('x'.repeat(MAX_AREA_NAME + 1))).toBe('length');
    expect(areaNameProblem('Core\nnetwork')).toBe('control');
    expect(areaNameProblem('Core\u007f')).toBe('control');
    // The count is the server's (UTF-16 units): 32 emoji fill 64.
    expect(charCount('🛰'.repeat(32))).toBe(64);
    expect(areaNameProblem('🛰'.repeat(33))).toBe('length');
  });

  it('T-UI-546b a note has 1 to 256 characters; new lines and tabs are allowed', () => {
    expect(noteTextProblem('')).toBe('required');
    expect(noteTextProblem('Carrier A\nCircuit 42\tprimary\r\nbackup')).toBeNull();
    expect(noteTextProblem('x'.repeat(MAX_NOTE_TEXT))).toBeNull();
    expect(noteTextProblem('x'.repeat(MAX_NOTE_TEXT + 1))).toBe('length');
    expect(noteTextProblem('bell\u0007')).toBe('control');
  });

  it('T-UI-546c an answer without annotations (an older server) reads as none; unknown colours are blue', () => {
    expect(toAnnotations(undefined)).toBe(NO_ANNOTATIONS);
    expect(toAnnotations(null)).toBe(NO_ANNOTATIONS);
    // A colour this UI does not know yet (a newer server).
    const teal: string = 'teal';
    const a = toAnnotations({
      areas: [
        { id: 'a1', x: 0, y: 0, w: 100, h: 50, name: untrusted('DMZ'), color: teal as 'blue' },
      ],
      notes: [{ id: 'n1', x: 5, y: 5, text: untrusted('Line') }],
      submaps: [{ id: 's1', x: 9, y: 9, map_id: OTHER_MAP }],
      utilization_labels: true,
    });
    expect(a.areas[0]?.color).toBe('blue');
    expect(a.submaps[0]?.mapId).toBe(OTHER_MAP);
    expect(a.utilizationLabels).toBe(true);
    expect(isEmpty(a)).toBe(false);
    expect(isEmpty(NO_ANNOTATIONS)).toBe(true);
  });

  it('T-UI-546d the request rounds coordinates into 0..10,000, trims texts and is null when empty', () => {
    expect(annotationsRequestOf(NO_ANNOTATIONS)).toBeNull();
    const a: MapAnnotations = {
      areas: [
        { id: 'a1', x: -4.6, y: 12.4, w: 0, h: 20_000, name: untrusted(' Core '), color: 'red' },
      ],
      notes: [{ id: 'n1', x: 10_000.4, y: 3, text: untrusted(' two\nlines ') }],
      submaps: [{ id: 's1', x: 1, y: 2, mapId: OTHER_MAP }],
      utilizationLabels: false,
    };
    expect(annotationsRequestOf(a)).toEqual({
      areas: [{ id: 'a1', x: 0, y: 12, w: 1, h: 10_000, name: 'Core', color: 'red' }],
      notes: [{ id: 'n1', x: 10_000, y: 3, text: 'two\nlines' }],
      submaps: [{ id: 's1', x: 1, y: 2, map_id: OTHER_MAP }],
      utilization_labels: false,
    });
    // Only the toggle on: still sent.
    expect(annotationsRequestOf({ ...NO_ANNOTATIONS, utilizationLabels: true })).toEqual({
      areas: [],
      notes: [],
      submaps: [],
      utilization_labels: true,
    });
  });

  it('T-UI-546e new ids are unique across every kind and match the server pattern', () => {
    const a: MapAnnotations = {
      areas: [{ id: 'area-1', x: 0, y: 0, w: 1, h: 1, name: untrusted('A'), color: 'blue' }],
      notes: [{ id: 'area-2', x: 0, y: 0, text: untrusted('n') }],
      submaps: [],
      utilizationLabels: false,
    };
    const id = newAnnotationId('area', a);
    expect(id).toBe('area-3');
    expect(id).toMatch(/^[A-Za-z0-9_-]{1,32}$/);
    expect(newAnnotationId('submap', a)).toBe('sub-1');
  });

  it('T-UI-546f problems: names, notes, a sub-map without a map or with a deleted one, more than 50', () => {
    const a: MapAnnotations = {
      areas: Array.from({ length: 51 }, (_, i) => ({
        id: `a${String(i)}`,
        x: 0,
        y: 0,
        w: 10,
        h: 10,
        name: untrusted(i === 0 ? '' : 'Area'),
        color: 'blue' as const,
      })),
      notes: [{ id: 'n1', x: 0, y: 0, text: untrusted('x'.repeat(300)) }],
      submaps: [
        { id: 's1', x: 0, y: 0, mapId: '' },
        { id: 's2', x: 0, y: 0, mapId: OTHER_MAP },
      ],
      utilizationLabels: false,
    };
    expect(annotationProblems(a, new Set())).toEqual([
      { key: 'area', field: 'count', reason: 'tooMany' },
      { key: 'area:a0', field: 'name', reason: 'required' },
      { key: 'note:n1', field: 'text', reason: 'length' },
      { key: 'submap:s1', field: 'map', reason: 'map' },
      { key: 'submap:s2', field: 'map', reason: 'mapGone' },
    ]);
    // The maps not known yet: a chosen map is not judged.
    expect(annotationProblems({ ...a, areas: [] }, null)).toHaveLength(2);
  });

  it('T-UI-546g a note draws at most 8 lines, the last one an ellipsis when cut', () => {
    const lines = noteLines(
      untrusted(Array.from({ length: 12 }, (_, i) => `l${String(i)}`).join('\n')),
    );
    expect(lines).toHaveLength(NOTE_LINES);
    expect(String(lines[NOTE_LINES - 1])).toBe('…');
    expect(noteLines(untrusted('a\r\nb')).map(String)).toEqual(['a', 'b']);
  });

  it('T-UI-546h sub-map states come by node id with a mark next to the colour', () => {
    const states = toSubmapStates([
      {
        id: 's1',
        map_id: OTHER_MAP,
        name: untrusted('Branch'),
        status: 'down',
        devices: 9,
        down: 2,
        warning: 1,
      },
      {
        id: 's2',
        map_id: OTHER_MAP,
        name: null,
        status: 'deleted',
        devices: 0,
        down: 0,
        warning: 0,
      },
    ]);
    expect(states.get('s1')).toMatchObject({ status: 'down', devices: 9, down: 2, warning: 1 });
    expect(states.get('s2')?.name).toBeNull();
    expect(toSubmapStates(undefined).size).toBe(0);
    expect(SUBMAP_STATUSES.map(submapGlyph)).toEqual(['✕', '!', '✓', '?', '–']);
  });
});
