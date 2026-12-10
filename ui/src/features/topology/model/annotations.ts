// SPDX-License-Identifier: Apache-2.0
//
// The annotations of a saved topology map (docs/26 §3.3 and §3.4, docs/14 §4.28, ADR-0011 C-327):
// area boxes (a name and one of six colours, drawn behind the devices), text notes (up to 256
// characters, new lines allowed), sub-map nodes (a node that opens another saved map and shows its
// worst state) and the utilisation labels switch. Kept apart from React and from the wire format:
// the editor works on these types, `toAnnotations` reads an answer and `annotationsRequestOf`
// writes the request (absent = none, so an empty set is left out).
//
// Coordinates are the map's world pixels, like the node positions of the layout: an area and a
// note are placed by their top-left corner, a sub-map node by its centre. The server keeps them in
// 0..10,000 (sizes 1..10,000), at most 50 of each kind, ids [A-Za-z0-9_-]{1,32} unique across the
// kinds. Names and texts are typed by operators: text only on screen (SEC-131, SEC-136).
import type {
  TopologyAnnotations,
  TopologyAnnotationsRequest,
  TopologySubmapStatus,
} from '../../../api/topology';
import { untrusted, type Untrusted } from '../../../api/untrusted';
import { hasControlCharacter } from '../../../state/urlState';

/** The colours of an area box (docs/14 §4.28). */
export const AREA_COLORS = ['blue', 'green', 'orange', 'red', 'purple', 'gray'] as const;
export type AreaColor = (typeof AREA_COLORS)[number];

/** Most annotations of one kind on a map. */
export const MAX_ANNOTATIONS = 50;
export const MAX_AREA_NAME = 64;
export const MAX_NOTE_TEXT = 256;
/** The largest coordinate and size the server keeps. */
export const COORD_MAX = 10_000;
/** The size of a new area box (world px). */
export const NEW_AREA = { w: 360, h: 220 } as const;

export interface AreaBox {
  readonly id: string;
  readonly x: number;
  readonly y: number;
  readonly w: number;
  readonly h: number;
  /** Typed by an operator: drawn as text only (SafeSvgText, SafeText). */
  readonly name: Untrusted;
  readonly color: AreaColor;
}

export interface TextNote {
  readonly id: string;
  readonly x: number;
  readonly y: number;
  /** Typed by an operator, new lines allowed: drawn as text only. */
  readonly text: Untrusted;
}

export interface SubmapNode {
  readonly id: string;
  readonly x: number;
  readonly y: number;
  /** The saved map it opens ('' while the editor has not chosen one). */
  readonly mapId: string;
}

export interface MapAnnotations {
  readonly areas: readonly AreaBox[];
  readonly notes: readonly TextNote[];
  readonly submaps: readonly SubmapNode[];
  readonly utilizationLabels: boolean;
}

/** The state of the map a sub-map node opens (computed by the server from the visible devices). */
export const SUBMAP_STATUSES = ['down', 'warning', 'ok', 'unknown', 'deleted'] as const;
export type SubmapStatusName = (typeof SUBMAP_STATUSES)[number];

export interface SubmapState {
  readonly id: string;
  readonly mapId: string;
  readonly name: Untrusted | null;
  readonly status: SubmapStatusName;
  readonly devices: number;
  readonly down: number;
  readonly warning: number;
}

export const NO_ANNOTATIONS: MapAnnotations = {
  areas: [],
  notes: [],
  submaps: [],
  utilizationLabels: false,
};

export type AnnotationKind = 'area' | 'note' | 'submap';

/** True when the map has no annotation and the labels are off. */
export function isEmpty(a: MapAnnotations): boolean {
  return (
    a.areas.length === 0 && a.notes.length === 0 && a.submaps.length === 0 && !a.utilizationLabels
  );
}

function colorOf(value: string): AreaColor {
  return (AREA_COLORS as readonly string[]).includes(value) ? (value as AreaColor) : 'blue';
}

/** The annotations of an answer (servers before C-327 send none). */
export function toAnnotations(wire: TopologyAnnotations | null | undefined): MapAnnotations {
  if (wire === null || wire === undefined) return NO_ANNOTATIONS;
  return {
    areas: wire.areas.map((a) => ({
      id: a.id,
      x: a.x,
      y: a.y,
      w: a.w,
      h: a.h,
      name: a.name,
      color: colorOf(a.color),
    })),
    notes: wire.notes.map((n) => ({ id: n.id, x: n.x, y: n.y, text: n.text })),
    submaps: wire.submaps.map((s) => ({ id: s.id, x: s.x, y: s.y, mapId: s.map_id })),
    utilizationLabels: wire.utilization_labels,
  };
}

/** The sub-map states of an answer, by sub-map node id. */
export function toSubmapStates(
  wire: readonly TopologySubmapStatus[] | null | undefined,
): ReadonlyMap<string, SubmapState> {
  const out = new Map<string, SubmapState>();
  for (const s of wire ?? []) {
    const status = SUBMAP_STATUSES.find((x) => x === s.status) ?? 'unknown';
    out.set(s.id, {
      id: s.id,
      mapId: s.map_id,
      name: s.name ?? null,
      status,
      devices: s.devices,
      down: s.down,
      warning: s.warning,
    });
  }
  return out;
}

function clampCoord(n: number, min: number): number {
  return Math.min(COORD_MAX, Math.max(min, Math.round(n)));
}

/**
 * The request of the annotations (null when the map has none: absent is none). Coordinates are
 * rounded into the server's range; texts are trimmed as the server stores them.
 */
export function annotationsRequestOf(a: MapAnnotations): TopologyAnnotationsRequest | null {
  if (isEmpty(a)) return null;
  return {
    areas: a.areas.map((x) => ({
      id: x.id,
      x: clampCoord(x.x, 0),
      y: clampCoord(x.y, 0),
      w: clampCoord(x.w, 1),
      h: clampCoord(x.h, 1),
      name: String(x.name).trim(),
      color: x.color,
    })),
    notes: a.notes.map((x) => ({
      id: x.id,
      x: clampCoord(x.x, 0),
      y: clampCoord(x.y, 0),
      text: String(x.text).trim(),
    })),
    submaps: a.submaps.map((x) => ({
      id: x.id,
      x: clampCoord(x.x, 0),
      y: clampCoord(x.y, 0),
      map_id: x.mapId,
    })),
    utilization_labels: a.utilizationLabels,
  };
}

/** The editor key of an annotation (node keys are `node:<id>`). */
export function annotationKey(kind: AnnotationKind, id: string): string {
  return `${kind}:${id}`;
}

/** A new id of the kind, unique across every annotation of the map ([A-Za-z0-9_-]{1,32}). */
export function newAnnotationId(kind: AnnotationKind, a: MapAnnotations): string {
  const taken = new Set([
    ...a.areas.map((x) => x.id),
    ...a.notes.map((x) => x.id),
    ...a.submaps.map((x) => x.id),
  ]);
  const prefix = kind === 'area' ? 'area' : kind === 'note' ? 'note' : 'sub';
  for (let n = 1; ; n += 1) {
    const id = `${prefix}-${String(n)}`;
    if (!taken.has(id)) return id;
  }
}

/** How many of a kind the map has, and whether one more is allowed. */
export function countOf(a: MapAnnotations, kind: AnnotationKind): number {
  return kind === 'area' ? a.areas.length : kind === 'note' ? a.notes.length : a.submaps.length;
}

// ---------------------------------------------------------------------------------------------
// Validation (the server's rules, said before anything is sent)
// ---------------------------------------------------------------------------------------------

export type AnnotationProblemReason =
  'required' | 'length' | 'control' | 'map' | 'mapGone' | 'tooMany';

export interface AnnotationProblem {
  /** The editor key of the annotation, or the kind for a count over the limit. */
  readonly key: string;
  readonly field: 'name' | 'text' | 'map' | 'count';
  readonly reason: AnnotationProblemReason;
}

/**
 * The length the server checks (UTF-16 code units, as Java's String.length()), so the counter and
 * the server agree on where the limit is.
 */
export function charCount(text: string): number {
  return text.length;
}

/** The problem of an area name, or null. */
export function areaNameProblem(name: string): AnnotationProblemReason | null {
  const s = name.trim();
  if (s === '') return 'required';
  if (s.length > MAX_AREA_NAME) return 'length';
  if (hasControlCharacter(s)) return 'control';
  return null;
}

/** The problem of a note text (new lines and tabs allowed), or null. */
export function noteTextProblem(text: string): AnnotationProblemReason | null {
  const s = text.trim();
  if (s === '') return 'required';
  if (s.length > MAX_NOTE_TEXT) return 'length';
  if (hasControlCharacter(s.replace(/[\n\t]/g, '').replace(/\r/g, ''))) return 'control';
  return null;
}

/**
 * Every problem of the annotations: names and texts, sub-map nodes without a map or whose map is
 * gone (`knownMaps`: the ids of the saved maps), more than 50 of a kind.
 */
export function annotationProblems(
  a: MapAnnotations,
  knownMaps: ReadonlySet<string> | null = null,
): AnnotationProblem[] {
  const out: AnnotationProblem[] = [];
  for (const kind of ['area', 'note', 'submap'] as const) {
    if (countOf(a, kind) > MAX_ANNOTATIONS) {
      out.push({ key: kind, field: 'count', reason: 'tooMany' });
    }
  }
  for (const area of a.areas) {
    const reason = areaNameProblem(String(area.name));
    if (reason !== null) out.push({ key: annotationKey('area', area.id), field: 'name', reason });
  }
  for (const note of a.notes) {
    const reason = noteTextProblem(String(note.text));
    if (reason !== null) out.push({ key: annotationKey('note', note.id), field: 'text', reason });
  }
  for (const sub of a.submaps) {
    if (sub.mapId === '') {
      out.push({ key: annotationKey('submap', sub.id), field: 'map', reason: 'map' });
    } else if (knownMaps !== null && !knownMaps.has(sub.mapId)) {
      out.push({ key: annotationKey('submap', sub.id), field: 'map', reason: 'mapGone' });
    }
  }
  return out;
}

// ---------------------------------------------------------------------------------------------
// Drawing sizes (world px)
// ---------------------------------------------------------------------------------------------

/** Lines of a note drawn on the map (the rest is cut with an ellipsis line). */
export const NOTE_LINES = 8;
/** Characters of a note line drawn before the ellipsis. */
export const NOTE_LINE_CHARS = 40;
/** Approximate width of a 12 px character (docs/15 §13.2 cut rule). */
const CHAR_PX = 7;
export const NOTE_LINE_HEIGHT = 18;
const NOTE_PAD = 8;

/** The lines a note draws (at most NOTE_LINES, the last one an ellipsis when cut). */
export function noteLines(text: Untrusted): Untrusted[] {
  const lines = String(text).split(/\r?\n/).map(untrusted);
  if (lines.length <= NOTE_LINES) return lines;
  return [...lines.slice(0, NOTE_LINES - 1), untrusted('…')];
}

/** The box of a note on the map. */
export function noteBox(note: TextNote): { width: number; height: number } {
  const lines = noteLines(note.text);
  const longest = Math.max(1, ...lines.map((l) => Math.min(NOTE_LINE_CHARS, charCount(String(l)))));
  return {
    width: Math.max(80, longest * CHAR_PX + NOTE_PAD * 2),
    height: lines.length * NOTE_LINE_HEIGHT + NOTE_PAD * 2,
  };
}

/** Half the size of a sub-map node's square (centre-anchored like a device node). */
export const SUBMAP_HALF = 22;

/** The state mark of a sub-map node next to its colour (never colour alone). */
export function submapGlyph(status: SubmapStatusName): '✕' | '!' | '✓' | '?' | '–' {
  switch (status) {
    case 'down':
      return '✕';
    case 'warning':
      return '!';
    case 'ok':
      return '✓';
    case 'unknown':
      return '?';
    case 'deleted':
      return '–';
  }
}
