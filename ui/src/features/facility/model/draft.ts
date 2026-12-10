// SPDX-License-Identifier: Apache-2.0
//
// The draft of a floor plan edit session (docs/26 4.2 .. 4.4, ADR-0011 C-328): the room's name,
// grid and notes and its racks and structures as the operator is changing them, before one save
// sends them as one batch. Every object has a key: its id, or a client reference (`n1`, `n2`, ...)
// for an object the save will create. The edits (add, move, resize, turn, delete, copy, set
// fields) check the place before they change anything (inside the room, the size limits of the
// kind, no overlap) and return the problem instead of a new draft. Names, labels and notes are
// operator text: Untrusted, rendered with SafeText or SafeSvgText only (SEC-131).
import type { FacilityRoom } from '../../../api/facility';
import { untrusted, type Untrusted } from '../../../api/untrusted';

import {
  FACINGS,
  STRUCTURE_KINDS,
  healthOf,
  nextFacing,
  overlaps,
  sizeAllowed,
  insideRoom,
  type Facing,
  type Health,
  type PlaceProblem,
  type Rect,
  type Room,
  type SizedRect,
  type StructureKind,
} from './floor';
import { nextNames } from './naming';
import { NUMBERINGS, U_HEIGHT_DEFAULT, type Numbering } from './rack';

export interface DraftRack extends Rect {
  readonly kind: 'rack';
  /** The rack's id, or the client reference of a rack the save creates. */
  readonly key: string;
  readonly id: string | null;
  readonly version: number | null;
  readonly name: Untrusted;
  readonly facing: Facing;
  readonly uHeight: number;
  readonly numbering: Numbering;
  readonly notes: Untrusted;
  readonly health: Health;
  readonly down: number;
  readonly warning: number;
}

export interface DraftStructure extends Rect {
  readonly kind: 'structure';
  readonly key: string;
  readonly id: string | null;
  readonly version: number | null;
  readonly structure: StructureKind;
  readonly label: Untrusted;
}

export type DraftItem = DraftRack | DraftStructure;

export interface DraftRoomFields {
  readonly name: Untrusted;
  readonly cols: number;
  readonly rows: number;
  readonly notes: Untrusted;
}

export interface RoomDraft {
  readonly room: DraftRoomFields;
  readonly items: readonly DraftItem[];
  /** The number of the next client reference (`n<nextRef>`). */
  readonly nextRef: number;
}

/** A new rack as a tool makes it (no key, id or state yet). */
export interface NewRack extends Rect {
  readonly kind: 'rack';
  readonly name: string;
  readonly facing: Facing;
  readonly uHeight?: number;
  readonly numbering?: Numbering;
  readonly notes?: string;
}

/** A new structure as a tool makes it. */
export interface NewStructure extends Rect {
  readonly kind: 'structure';
  readonly structure: StructureKind;
  readonly label?: string;
}

export type NewItem = NewRack | NewStructure;

function oneOf<T extends string>(values: readonly T[], value: string, fallback: T): T {
  return (values as readonly string[]).includes(value) ? (value as T) : fallback;
}

/** The draft of a room as the server answered it (the start of an edit session). */
export function draftOf(room: FacilityRoom): RoomDraft {
  const racks = room.racks.map((r): DraftRack => ({
    kind: 'rack',
    key: r.id,
    id: r.id,
    version: r.version,
    name: r.name,
    x: r.x,
    y: r.y,
    w: r.w,
    h: r.h,
    facing: oneOf(FACINGS, r.facing, 'S'),
    uHeight: r.u_height,
    numbering: oneOf(NUMBERINGS, r.numbering, 'bottom_up'),
    notes: r.notes ?? untrusted(''),
    health: healthOf(r.status),
    down: r.counts.down,
    warning: r.counts.warning,
  }));
  const structures = room.structures.map((s): DraftStructure => ({
    kind: 'structure',
    key: s.id,
    id: s.id,
    version: s.version,
    structure: oneOf(STRUCTURE_KINDS, s.kind, 'other'),
    label: s.label ?? untrusted(''),
    x: s.x,
    y: s.y,
    w: s.w,
    h: s.h,
  }));
  return {
    room: {
      name: room.name,
      cols: room.grid_cols,
      rows: room.grid_rows,
      notes: room.notes ?? untrusted(''),
    },
    items: [...racks, ...structures],
    nextRef: 1,
  };
}

export function roomOf(draft: RoomDraft): Room {
  return { cols: draft.room.cols, rows: draft.room.rows };
}

export function itemOf(draft: RoomDraft, key: string): DraftItem | undefined {
  return draft.items.find((i) => i.key === key);
}

/** The racks' names of the draft but those of `except`. */
export function rackNames(draft: RoomDraft, except: ReadonlySet<string> = new Set()): string[] {
  return draft.items.flatMap((i) => (i.kind === 'rack' && !except.has(i.key) ? [i.name] : []));
}

/** Why a rectangle cannot go there among the items not in `except` (null: it can). */
export function problemAt(
  rect: SizedRect,
  draft: RoomDraft,
  except: ReadonlySet<string> = new Set(),
  room: Room = roomOf(draft),
): PlaceProblem | null {
  if (!sizeAllowed(rect)) return 'size';
  if (!insideRoom(rect, room)) return 'outside';
  return draft.items.some((i) => !except.has(i.key) && overlaps(rect, i)) ? 'overlap' : null;
}

/** The items under one cell, topmost (last drawn: racks) first. */
export function itemsAtCell(draft: RoomDraft, x: number, y: number): DraftItem[] {
  const cell = { x, y, w: 1, h: 1 };
  return draft.items.filter((i) => overlaps(cell, i)).sort((a, b) => order(b) - order(a));
}

function order(item: DraftItem): number {
  return item.kind === 'rack' ? 1 : 0;
}

/** The keys of the items a marquee rectangle touches. */
export function keysInRect(draft: RoomDraft, rect: Rect): string[] {
  return draft.items.filter((i) => overlaps(rect, i)).map((i) => i.key);
}

/** The smallest rectangle around the items. */
export function boundsOf(items: readonly Rect[]): Rect | null {
  if (items.length === 0) return null;
  const x = Math.min(...items.map((i) => i.x));
  const y = Math.min(...items.map((i) => i.y));
  const right = Math.max(...items.map((i) => i.x + i.w));
  const bottom = Math.max(...items.map((i) => i.y + i.h));
  return { x, y, w: right - x, h: bottom - y };
}

function materialise(item: NewItem, key: string): DraftItem {
  if (item.kind === 'rack') {
    return {
      kind: 'rack',
      key,
      id: null,
      version: null,
      name: untrusted(item.name),
      x: item.x,
      y: item.y,
      w: item.w,
      h: item.h,
      facing: item.facing,
      uHeight: item.uHeight ?? U_HEIGHT_DEFAULT,
      numbering: item.numbering ?? 'bottom_up',
      notes: untrusted(item.notes ?? ''),
      health: 'empty',
      down: 0,
      warning: 0,
    };
  }
  return {
    kind: 'structure',
    key,
    id: null,
    version: null,
    structure: item.structure,
    label: untrusted(item.label ?? ''),
    x: item.x,
    y: item.y,
    w: item.w,
    h: item.h,
  };
}

export type EditResult =
  | { readonly ok: true; readonly draft: RoomDraft; readonly keys: readonly string[] }
  | {
      readonly ok: false;
      readonly problem: PlaceProblem | 'name';
      /** The index of the first refused item (of the items given or the keys changed). */
      readonly index: number;
    };

/**
 * Adds new items (each checked against the draft and the items added before it); all or none.
 * The result's keys are the new items' keys in order.
 */
export function addItems(draft: RoomDraft, items: readonly NewItem[]): EditResult {
  let next: RoomDraft = draft;
  const keys: string[] = [];
  for (const [index, item] of items.entries()) {
    const problem = problemAt(item, next);
    if (problem !== null) return { ok: false, problem, index };
    if (
      item.kind === 'rack' &&
      rackNames(next).some((n) => n.toLowerCase() === item.name.toLowerCase())
    ) {
      return { ok: false, problem: 'name', index };
    }
    const key = `n${String(next.nextRef)}`;
    keys.push(key);
    next = {
      ...next,
      items: [...next.items, materialise(item, key)],
      nextRef: next.nextRef + 1,
    };
  }
  return { ok: true, draft: next, keys };
}

/** Replaces items by key with changed copies; every changed item is checked; all or none. */
export function replaceItems(draft: RoomDraft, changed: readonly DraftItem[]): EditResult {
  const keys = new Set(changed.map((c) => c.key));
  const others = draft.items.filter((i) => !keys.has(i.key));
  const room = roomOf(draft);
  for (const [index, item] of changed.entries()) {
    if (!sizeAllowed(item)) return { ok: false, problem: 'size', index };
    if (!insideRoom(item, room)) return { ok: false, problem: 'outside', index };
    const clash =
      others.some((o) => overlaps(item, o)) ||
      changed.some((c, j) => j < index && overlaps(item, c));
    if (clash) return { ok: false, problem: 'overlap', index };
  }
  const byKey = new Map(changed.map((c) => [c.key, c]));
  return {
    ok: true,
    draft: { ...draft, items: draft.items.map((i) => byKey.get(i.key) ?? i) },
    keys: [...keys],
  };
}

/** Moves the items by (dx, dy) cells together. */
export function moveItems(
  draft: RoomDraft,
  keys: readonly string[],
  dx: number,
  dy: number,
): EditResult {
  const moved = keys.flatMap((key) => {
    const item = itemOf(draft, key);
    return item === undefined ? [] : [{ ...item, x: item.x + dx, y: item.y + dy }];
  });
  return replaceItems(draft, moved);
}

/**
 * Turns the items a quarter clockwise around their own top-left cell: a rack's front faces the
 * next direction (N → E → S → W); width and depth swap (a square stays as it is).
 */
export function rotateItems(draft: RoomDraft, keys: readonly string[]): EditResult {
  const turned = keys.flatMap((key): DraftItem[] => {
    const item = itemOf(draft, key);
    if (item === undefined) return [];
    return item.kind === 'rack'
      ? [{ ...item, facing: nextFacing(item.facing), w: item.h, h: item.w }]
      : [{ ...item, w: item.h, h: item.w }];
  });
  return replaceItems(draft, turned);
}

/** The item with a new place and size (a resize handle or the properties panel). */
export function resizeItem(draft: RoomDraft, key: string, rect: Rect): EditResult {
  const item = itemOf(draft, key);
  if (item === undefined) return { ok: false, problem: 'outside', index: 0 };
  return replaceItems(draft, [{ ...item, ...rect }]);
}

export function removeItems(draft: RoomDraft, keys: readonly string[]): RoomDraft {
  const gone = new Set(keys);
  return { ...draft, items: draft.items.filter((i) => !gone.has(i.key)) };
}

/** A copy of items for the clipboard (place and fields, no key, id or state). */
export function toNewItems(items: readonly DraftItem[]): NewItem[] {
  return items.map((i): NewItem =>
    i.kind === 'rack'
      ? {
          kind: 'rack',
          name: i.name,
          x: i.x,
          y: i.y,
          w: i.w,
          h: i.h,
          facing: i.facing,
          uHeight: i.uHeight,
          numbering: i.numbering,
          notes: i.notes,
        }
      : {
          kind: 'structure',
          structure: i.structure,
          label: i.label,
          x: i.x,
          y: i.y,
          w: i.w,
          h: i.h,
        },
  );
}

/**
 * Pastes copies of `clip`: rack names get the next free numbers (docs/26 4.4), the group keeps its
 * shape. With `at` the group's top-left goes there; without it, the first place to the right of
 * the originals that fits, then below, then anywhere scanning the room. Null when nothing fits.
 */
export function pasteItems(
  draft: RoomDraft,
  clip: readonly NewItem[],
  at: { readonly x: number; readonly y: number } | null = null,
): EditResult | null {
  const bounds = boundsOf(clip);
  if (bounds === null) return null;
  const racks = clip.filter((c): c is NewRack => c.kind === 'rack');
  const names = nextNames(
    rackNames(draft),
    racks.map((r) => r.name),
  );
  let r = 0;
  const renamed = clip.map((c) => (c.kind === 'rack' ? { ...c, name: names[r++] ?? c.name } : c));
  const shifted = (dx: number, dy: number): NewItem[] =>
    renamed.map((c) => ({ ...c, x: c.x + dx, y: c.y + dy }));
  const candidates: [number, number][] = [];
  if (at !== null) {
    candidates.push([at.x - bounds.x, at.y - bounds.y]);
  } else {
    candidates.push([bounds.w, 0], [0, bounds.h]);
    const room = roomOf(draft);
    for (let y = 0; y + bounds.h <= room.rows; y += 1) {
      for (let x = 0; x + bounds.w <= room.cols; x += 1) {
        candidates.push([x - bounds.x, y - bounds.y]);
      }
    }
  }
  let first: EditResult | null = null;
  for (const [dx, dy] of candidates) {
    const result = addItems(draft, shifted(dx, dy));
    if (result.ok) return result;
    first ??= result;
  }
  return first;
}

/** Sets fields of racks (the properties panel; a bulk edit sets the same values on each). */
export function updateRacks(
  draft: RoomDraft,
  keys: readonly string[],
  fields: Partial<
    Pick<DraftRack, 'name' | 'uHeight' | 'numbering' | 'facing' | 'notes' | 'w' | 'h' | 'x' | 'y'>
  >,
): EditResult {
  const changed = keys.flatMap((key): DraftItem[] => {
    const item = itemOf(draft, key);
    return item?.kind === 'rack' ? [{ ...item, ...fields }] : [];
  });
  return replaceItems(draft, changed);
}

/** Sets fields of structures. */
export function updateStructures(
  draft: RoomDraft,
  keys: readonly string[],
  fields: Partial<Pick<DraftStructure, 'structure' | 'label' | 'w' | 'h' | 'x' | 'y'>>,
): EditResult {
  const changed = keys.flatMap((key): DraftItem[] => {
    const item = itemOf(draft, key);
    return item?.kind === 'structure' ? [{ ...item, ...fields }] : [];
  });
  return replaceItems(draft, changed);
}

/**
 * The room's name, grid and notes changed. A smaller grid that would leave an item outside is
 * refused ('outside', the index of the first such item).
 */
export function updateRoom(draft: RoomDraft, fields: Partial<DraftRoomFields>): EditResult {
  const room = { ...draft.room, ...fields };
  const grid = { cols: room.cols, rows: room.rows };
  const outside = draft.items.findIndex((i) => !insideRoom(i, grid));
  if (outside >= 0) return { ok: false, problem: 'outside', index: outside };
  return { ok: true, draft: { ...draft, room }, keys: [] };
}

/** True when the two drafts describe the same room (what a save would change: nothing). */
export function sameDraft(a: RoomDraft, b: RoomDraft): boolean {
  return JSON.stringify(normal(a)) === JSON.stringify(normal(b));
}

function normal(draft: RoomDraft): unknown {
  return {
    room: draft.room,
    items: [...draft.items]
      .map((i) =>
        i.kind === 'rack'
          ? [i.key, i.name, i.x, i.y, i.w, i.h, i.facing, i.uHeight, i.numbering, i.notes]
          : [i.key, i.structure, i.label, i.x, i.y, i.w, i.h],
      )
      .sort((a, b) => String(a[0]).localeCompare(String(b[0]))),
  };
}
