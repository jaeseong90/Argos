// SPDX-License-Identifier: Apache-2.0
//
// The editing session of a saved topology map (docs/26 §3.3 "편집기", the session rules of §4.1,
// ADR-0011 C-327): one document (layout mode, node positions, annotations) changed in memory and
// saved once with the map's version. Kept apart from React so it is tested without a DOM:
//   - selection: items are keyed `node:<id>`, `area:<id>`, `note:<id>`, `submap:<id>`; a click
//     replaces it, Shift or Ctrl/⌘ toggles, a marquee adds what it covers;
//   - moving: a drag previews from the document at its start (no history per pointer move), the
//     drop snaps every moved item to the grid and records one step; Esc puts the start back; the
//     selection moves together and never leaves the 0..10,000 range;
//   - history: every change is one step, undo and redo walk HISTORY_LIMIT (100 ≥ 50) steps, a new
//     change after an undo drops the redo steps.
import { COORD_MAX, type MapAnnotations } from './annotations';
import { GRID, snapToGrid, type Point } from './layout';

/** Steps kept for undo (docs/26: at least 50). */
export const HISTORY_LIMIT = 100;

export interface EditorDoc {
  readonly mode: 'auto' | 'manual';
  readonly positions: ReadonlyMap<string, Point>;
  readonly annotations: MapAnnotations;
}

export interface EditorState {
  readonly doc: EditorDoc;
  readonly past: readonly EditorDoc[];
  readonly future: readonly EditorDoc[];
  /** The document when the running drag began (null when nothing is dragged). */
  readonly dragStart: EditorDoc | null;
  /** The keys the running drag moves (snapped on the grid when it ends). */
  readonly dragKeys: readonly string[];
  /** The field the last change typed into (typing more there extends the same step). */
  readonly typing: string | null;
  readonly selection: ReadonlySet<string>;
}

export type SelectMode = 'replace' | 'toggle' | 'add';

export type EditorAction =
  | { readonly type: 'select'; readonly keys: readonly string[]; readonly mode: SelectMode }
  /** A drag preview: the keys moved by (dx, dy) from the drag's start. */
  | {
      readonly type: 'drag';
      readonly keys: readonly string[];
      readonly dx: number;
      readonly dy: number;
    }
  /** A resize preview of an area box from the drag's start. */
  | { readonly type: 'resize'; readonly id: string; readonly w: number; readonly h: number }
  | { readonly type: 'dragEnd' }
  | { readonly type: 'dragCancel' }
  /** One step move (keyboard): the keys by (dx, dy), recorded. */
  | {
      readonly type: 'nudge';
      readonly keys: readonly string[];
      readonly dx: number;
      readonly dy: number;
    }
  /**
   * Any other change, recorded as one step (the document it returns replaces the current one).
   * `typing` names a text field: further typing into the same field extends the same step, so
   * undo takes a whole word back, not one character.
   */
  | {
      readonly type: 'change';
      readonly change: (doc: EditorDoc) => EditorDoc;
      readonly typing?: string;
    }
  | { readonly type: 'undo' }
  | { readonly type: 'redo' };

export function nodeKey(id: string): string {
  return `node:${id}`;
}

/** The kind and id of an editor key. */
export function parseKey(
  key: string,
): { readonly kind: 'node' | 'area' | 'note' | 'submap'; readonly id: string } | null {
  const at = key.indexOf(':');
  if (at <= 0) return null;
  const kind = key.slice(0, at);
  const id = key.slice(at + 1);
  if (kind === 'node' || kind === 'area' || kind === 'note' || kind === 'submap') {
    return { kind, id };
  }
  return null;
}

export function initialEditor(doc: EditorDoc): EditorState {
  return {
    doc,
    past: [],
    future: [],
    dragStart: null,
    dragKeys: [],
    typing: null,
    selection: new Set(),
  };
}

/** The anchor point of an item of the document (top-left of an area or note, centre otherwise). */
export function anchorOf(doc: EditorDoc, key: string): Point | null {
  const k = parseKey(key);
  if (k === null) return null;
  switch (k.kind) {
    case 'node':
      return doc.positions.get(k.id) ?? null;
    case 'area':
      return doc.annotations.areas.find((a) => a.id === k.id) ?? null;
    case 'note':
      return doc.annotations.notes.find((n) => n.id === k.id) ?? null;
    case 'submap':
      return doc.annotations.submaps.find((s) => s.id === k.id) ?? null;
  }
}

/** Every item key of the document (nodes in their drawing order, then areas, notes, sub-maps). */
export function allKeys(doc: EditorDoc): string[] {
  return [
    ...[...doc.positions.keys()].map(nodeKey),
    ...doc.annotations.areas.map((a) => `area:${a.id}`),
    ...doc.annotations.notes.map((n) => `note:${n.id}`),
    ...doc.annotations.submaps.map((s) => `submap:${s.id}`),
  ];
}

/** The delta clamped so every moved anchor stays inside 0..COORD_MAX (the group moves rigidly). */
function clampDelta(doc: EditorDoc, keys: readonly string[], dx: number, dy: number): Point {
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const key of keys) {
    const p = anchorOf(doc, key);
    if (p === null) continue;
    minX = Math.min(minX, p.x);
    minY = Math.min(minY, p.y);
    maxX = Math.max(maxX, p.x);
    maxY = Math.max(maxY, p.y);
  }
  if (minX === Infinity) return { x: 0, y: 0 };
  return {
    x: Math.min(COORD_MAX - maxX, Math.max(-minX, dx)),
    y: Math.min(COORD_MAX - maxY, Math.max(-minY, dy)),
  };
}

/** The document with the keys moved by (dx, dy); `snap` puts every moved item on the grid. */
export function translate(
  doc: EditorDoc,
  keys: readonly string[],
  dx: number,
  dy: number,
  snap = false,
): EditorDoc {
  const d = clampDelta(doc, keys, dx, dy);
  const wanted = new Set(keys);
  const move = (p: Point): Point => {
    const next = { x: p.x + d.x, y: p.y + d.y };
    return snap ? snapToGrid(next) : next;
  };
  const positions = new Map(doc.positions);
  let nodesMoved = false;
  for (const [id, p] of doc.positions) {
    if (wanted.has(nodeKey(id))) {
      positions.set(id, move(p));
      nodesMoved = true;
    }
  }
  const a = doc.annotations;
  const annotations: MapAnnotations = {
    ...a,
    areas: a.areas.map((x) => (wanted.has(`area:${x.id}`) ? { ...x, ...move(x) } : x)),
    notes: a.notes.map((x) => (wanted.has(`note:${x.id}`) ? { ...x, ...move(x) } : x)),
    submaps: a.submaps.map((x) => (wanted.has(`submap:${x.id}`) ? { ...x, ...move(x) } : x)),
  };
  // Moving a node makes the layout manual (its place is now the operator's).
  return { mode: nodesMoved ? 'manual' : doc.mode, positions, annotations };
}

/** The keys a drag moved, snapped on the grid (the drop). */
function snapKeys(doc: EditorDoc, keys: readonly string[]): EditorDoc {
  return translate(doc, keys, 0, 0, true);
}

function record(state: EditorState, previous: EditorDoc, doc: EditorDoc): EditorState {
  if (doc === previous) return state;
  const past = [...state.past, previous];
  return {
    ...state,
    doc,
    past: past.length > HISTORY_LIMIT ? past.slice(past.length - HISTORY_LIMIT) : past,
    future: [],
    dragStart: null,
    dragKeys: [],
    typing: null,
  };
}

/** Keys of the selection that still exist (after an undo or a delete). */
function liveSelection(doc: EditorDoc, selection: ReadonlySet<string>): ReadonlySet<string> {
  let changed = false;
  const out = new Set<string>();
  for (const key of selection) {
    if (anchorOf(doc, key) === null) changed = true;
    else out.add(key);
  }
  return changed ? out : selection;
}

export function editorReducer(state: EditorState, action: EditorAction): EditorState {
  switch (action.type) {
    case 'select': {
      let next: Set<string>;
      if (action.mode === 'replace') {
        next = new Set(action.keys);
      } else {
        next = new Set(state.selection);
        for (const key of action.keys) {
          if (action.mode === 'toggle' && next.has(key)) next.delete(key);
          else next.add(key);
        }
      }
      return { ...state, selection: next, typing: null };
    }
    case 'drag': {
      const start = state.dragStart ?? state.doc;
      return {
        ...state,
        dragStart: start,
        dragKeys: action.keys,
        doc: translate(start, action.keys, action.dx, action.dy),
      };
    }
    case 'resize': {
      const start = state.dragStart ?? state.doc;
      const w = Math.min(COORD_MAX, Math.max(GRID, action.w));
      const h = Math.min(COORD_MAX, Math.max(GRID, action.h));
      return {
        ...state,
        dragStart: start,
        dragKeys: [],
        doc: {
          ...start,
          annotations: {
            ...start.annotations,
            areas: start.annotations.areas.map((a) => (a.id === action.id ? { ...a, w, h } : a)),
          },
        },
      };
    }
    case 'dragEnd': {
      if (state.dragStart === null) return state;
      const start = state.dragStart;
      const dropped =
        state.dragKeys.length > 0
          ? snapKeys(state.doc, state.dragKeys)
          : snapAreaSizes(state.doc, start);
      // A device dropped back on its own place did not move: the layout keeps its mode.
      const doc =
        dropped.mode !== start.mode && samePositions(start, dropped)
          ? { ...dropped, mode: start.mode }
          : dropped;
      return sameDoc(start, doc)
        ? { ...state, doc: start, dragStart: null, dragKeys: [] }
        : record(state, start, doc);
    }
    case 'dragCancel':
      return state.dragStart === null
        ? state
        : { ...state, doc: state.dragStart, dragStart: null, dragKeys: [] };
    case 'nudge': {
      const doc = translate(state.doc, action.keys, action.dx, action.dy, true);
      return sameDoc(state.doc, doc) ? state : record(state, state.doc, doc);
    }
    case 'change': {
      const doc = action.change(state.doc);
      if (doc === state.doc) return state;
      const typing = action.typing ?? null;
      if (typing !== null && state.typing === typing && state.past.length > 0) {
        // More typing into the same field: the step that began the typing now ends here.
        return { ...state, doc, future: [], selection: liveSelection(doc, state.selection) };
      }
      const next = record(state, state.doc, doc);
      return { ...next, typing, selection: liveSelection(doc, next.selection) };
    }
    case 'undo': {
      const previous = state.past[state.past.length - 1];
      if (previous === undefined || state.dragStart !== null) return state;
      return {
        ...state,
        typing: null,
        doc: previous,
        past: state.past.slice(0, -1),
        future: [state.doc, ...state.future],
        selection: liveSelection(previous, state.selection),
      };
    }
    case 'redo': {
      const next = state.future[0];
      if (next === undefined || state.dragStart !== null) return state;
      return {
        ...state,
        typing: null,
        doc: next,
        past: [...state.past, state.doc],
        future: state.future.slice(1),
        selection: liveSelection(next, state.selection),
      };
    }
  }
}

/** The sizes of the areas a resize changed, on the grid. */
function snapAreaSizes(doc: EditorDoc, start: EditorDoc): EditorDoc {
  const areas = doc.annotations.areas;
  const before = new Map(start.annotations.areas.map((a) => [a.id, a]));
  const next = areas.map((a) => {
    const was = before.get(a.id);
    if (was !== undefined && was.w === a.w && was.h === a.h) return a;
    const w = Math.max(GRID, Math.round(a.w / GRID) * GRID);
    const h = Math.max(GRID, Math.round(a.h / GRID) * GRID);
    if (w === a.w && h === a.h) return a;
    return { ...a, w, h };
  });
  const changed = next.some((a, i) => a !== areas[i]);
  return changed ? { ...doc, annotations: { ...doc.annotations, areas: next } } : doc;
}

/** Two documents draw the same picture (positions and annotations by value). */
export function sameDoc(a: EditorDoc, b: EditorDoc): boolean {
  if (a === b) return true;
  if (a.mode !== b.mode || !samePositions(a, b)) return false;
  return JSON.stringify(a.annotations) === JSON.stringify(b.annotations);
}

/** Every device of two documents at the same place. */
function samePositions(a: EditorDoc, b: EditorDoc): boolean {
  if (a.positions.size !== b.positions.size) return false;
  for (const [id, p] of a.positions) {
    const q = b.positions.get(id);
    if (q === undefined || q.x !== p.x || q.y !== p.y) return false;
  }
  return true;
}

/** The editor keys whose item lies inside the rectangle (world px; a marquee selection). */
export function keysInRect(
  doc: EditorDoc,
  rect: { readonly x: number; readonly y: number; readonly w: number; readonly h: number },
  visibleNodes: ReadonlySet<string>,
): string[] {
  const x2 = rect.x + rect.w;
  const y2 = rect.y + rect.h;
  const inside = (p: Point): boolean => p.x >= rect.x && p.x <= x2 && p.y >= rect.y && p.y <= y2;
  const out: string[] = [];
  for (const [id, p] of doc.positions) {
    if (visibleNodes.has(id) && inside(p)) out.push(nodeKey(id));
  }
  // An area is taken only when the marquee covers it whole (a marquee drawn inside an area picks
  // the devices in it, not the area).
  for (const a of doc.annotations.areas) {
    if (inside(a) && inside({ x: a.x + a.w, y: a.y + a.h })) out.push(`area:${a.id}`);
  }
  for (const n of doc.annotations.notes) {
    if (inside(n)) out.push(`note:${n.id}`);
  }
  for (const s of doc.annotations.submaps) {
    if (inside(s)) out.push(`submap:${s.id}`);
  }
  return out;
}

/** The document without the annotations of the keys (devices are never deleted by the editor). */
export function withoutAnnotations(doc: EditorDoc, keys: ReadonlySet<string>): EditorDoc {
  const a = doc.annotations;
  return {
    ...doc,
    annotations: {
      ...a,
      areas: a.areas.filter((x) => !keys.has(`area:${x.id}`)),
      notes: a.notes.filter((x) => !keys.has(`note:${x.id}`)),
      submaps: a.submaps.filter((x) => !keys.has(`submap:${x.id}`)),
    },
  };
}
