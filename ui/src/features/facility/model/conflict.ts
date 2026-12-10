// SPDX-License-Identifier: Apache-2.0
//
// A save refused with 409 version_conflict (docs/26 4.2, ADR-0011 C-328): someone saved the room
// since this session read it. The server names the stale objects but sends no current values
// (DSN-14-05), so the screen reads the room again and shows, object by object, what this session
// changed (mine) next to what the other save changed (current), without overwriting anything. The
// operator then reapplies their changes on top of the current room (field by field: a moved rack
// keeps the other side's new name; an object the other side deleted cannot be changed any more and
// is dropped) or discards them.
import { untrusted, type Untrusted } from '../../../api/untrusted';

import { type DraftItem, type DraftRack, type DraftRoomFields, type RoomDraft } from './draft';
import { insideRoom, overlaps } from './floor';

export type Change = 'created' | 'updated' | 'deleted' | 'unchanged';

/** The fields the comparison names (a rack's, a structure's or the room's). */
export type ConflictField =
  | 'name'
  | 'place'
  | 'size'
  | 'facing'
  | 'uHeight'
  | 'numbering'
  | 'notes'
  | 'kind'
  | 'label'
  | 'grid';

/** One field changed by one side or both. Values are display text (operator text included). */
export interface FieldChange {
  readonly field: ConflictField;
  readonly base: Untrusted | null;
  readonly mine: Untrusted | null;
  readonly current: Untrusted | null;
}

export interface ConflictRow {
  readonly key: string;
  readonly target: 'room' | 'rack' | 'structure';
  /** The rack's or room's name, or the structure's label (empty: the kind names it). */
  readonly name: Untrusted;
  /** The structure's kind (a structure without a label is named by it). */
  readonly structure: string | null;
  readonly mine: Change;
  readonly current: Change;
  readonly fields: readonly FieldChange[];
  /** Both sides changed it (the same field differently, or one side deleted it). */
  readonly clash: boolean;
}

type Values = Readonly<Partial<Record<ConflictField, string>>>;

function itemValues(item: DraftItem): Values {
  const common = {
    place: `${String(item.x)}, ${String(item.y)}`,
    size: `${String(item.w)} × ${String(item.h)}`,
  };
  return item.kind === 'rack'
    ? {
        ...common,
        name: item.name,
        facing: item.facing,
        uHeight: String(item.uHeight),
        numbering: item.numbering,
        notes: item.notes,
      }
    : { ...common, kind: item.structure, label: item.label };
}

function roomValues(room: DraftRoomFields): Values {
  return {
    name: room.name,
    grid: `${String(room.cols)} × ${String(room.rows)}`,
    notes: room.notes,
  };
}

function changedKeys(a: Values | null, b: Values | null): Set<ConflictField> {
  const out = new Set<ConflictField>();
  if (a === null || b === null) return out;
  for (const key of Object.keys({ ...a, ...b }) as ConflictField[]) {
    if (a[key] !== b[key]) out.add(key);
  }
  return out;
}

function changeOf(was: Values | null, now: Values | null): Change {
  if (was === null && now !== null) return 'created';
  if (was !== null && now === null) return 'deleted';
  if (was === null || now === null) return 'unchanged';
  return changedKeys(was, now).size > 0 ? 'updated' : 'unchanged';
}

function row(
  key: string,
  target: ConflictRow['target'],
  name: string,
  structure: string | null,
  base: Values | null,
  mine: Values | null,
  current: Values | null,
): ConflictRow | null {
  const mineChange = changeOf(base, mine);
  const theirChange = changeOf(base, current);
  if (mineChange === 'unchanged' && theirChange === 'unchanged') return null;
  const minesFields = mineChange === 'created' ? new Set<ConflictField>() : changedKeys(base, mine);
  const theirFields =
    theirChange === 'created' ? new Set<ConflictField>() : changedKeys(base, current);
  const fields = [...new Set([...minesFields, ...theirFields])].map((field): FieldChange => ({
    field,
    base: base?.[field] === undefined ? null : untrusted(base[field]),
    mine: mine?.[field] === undefined ? null : untrusted(mine[field]),
    current: current?.[field] === undefined ? null : untrusted(current[field]),
  }));
  const both = mineChange !== 'unchanged' && theirChange !== 'unchanged';
  const clash =
    both &&
    (mineChange === 'deleted' ||
      theirChange === 'deleted' ||
      [...minesFields].some((f) => theirFields.has(f) && mine?.[f] !== current?.[f]));
  return {
    key,
    target,
    name: untrusted(name),
    structure,
    mine: mineChange,
    current: theirChange,
    fields,
    clash,
  };
}

/**
 * The objects either side changed since `base` was read: the room, then the racks and structures
 * (clashes first, then by name). An object this session created shows as mine only.
 */
export function conflictRows(base: RoomDraft, mine: RoomDraft, current: RoomDraft): ConflictRow[] {
  const rows: ConflictRow[] = [];
  const roomRow = row(
    'room',
    'room',
    current.room.name,
    null,
    roomValues(base.room),
    roomValues(mine.room),
    roomValues(current.room),
  );
  if (roomRow !== null) rows.push(roomRow);
  const byId = (draft: RoomDraft) =>
    new Map(draft.items.flatMap((i) => (i.id === null ? [] : [[i.id, i] as const])));
  const was = byId(base);
  const mineById = byId(mine);
  const now = byId(current);
  const ids = new Set([...was.keys(), ...now.keys()]);
  const items: ConflictRow[] = [];
  for (const id of ids) {
    const b = was.get(id) ?? null;
    const m = b === null ? null : (mineById.get(id) ?? null);
    const c = now.get(id) ?? null;
    const any = c ?? m ?? b;
    if (any === null) continue;
    const r = row(
      id,
      any.kind,
      any.kind === 'rack' ? any.name : any.label,
      any.kind === 'structure' ? any.structure : null,
      b === null ? null : itemValues(b),
      b === null ? (c === null ? null : itemValues(c)) : m === null ? null : itemValues(m),
      c === null ? null : itemValues(c),
    );
    if (r !== null) items.push(b === null ? { ...r, mine: 'unchanged' } : r);
  }
  for (const item of mine.items) {
    if (item.id !== null) continue;
    const r = row(
      item.key,
      item.kind,
      item.kind === 'rack' ? item.name : item.label,
      item.kind === 'structure' ? item.structure : null,
      null,
      itemValues(item),
      null,
    );
    if (r !== null) items.push({ ...r, current: 'unchanged' });
  }
  items.sort(
    (a, b) => Number(b.clash) - Number(a.clash) || String(a.name).localeCompare(String(b.name)),
  );
  return [...rows, ...items];
}

const RACK_FIELDS = [
  'name',
  'x',
  'y',
  'w',
  'h',
  'facing',
  'uHeight',
  'numbering',
  'notes',
] as const;
const STRUCTURE_FIELDS = ['structure', 'label', 'x', 'y', 'w', 'h'] as const;

/**
 * This session's changes applied on top of the current room: the result is the new draft (its
 * base is `current`). Field by field: what this session changed wins, what it did not change keeps
 * the current value. An object the other side deleted cannot be updated: it is dropped (its key in
 * `dropped`). Objects this session created keep their keys.
 */
export function rebase(
  base: RoomDraft,
  mine: RoomDraft,
  current: RoomDraft,
): { readonly draft: RoomDraft; readonly dropped: readonly string[] } {
  const room = { ...current.room };
  for (const field of ['name', 'cols', 'rows', 'notes'] as const) {
    if (mine.room[field] !== base.room[field]) {
      Object.assign(room, { [field]: mine.room[field] });
    }
  }
  const was = new Map(base.items.map((i) => [i.key, i]));
  const mineByKey = new Map(mine.items.map((i) => [i.key, i]));
  const dropped: string[] = [];
  const items: DraftItem[] = [];
  for (const item of current.items) {
    const b = was.get(item.key);
    const m = mineByKey.get(item.key);
    if (b !== undefined && m === undefined) continue; // deleted in this session
    if (b === undefined || m === undefined) {
      items.push(item);
      continue;
    }
    if (item.kind === 'rack' && b.kind === 'rack' && m.kind === 'rack') {
      const changed: Partial<DraftRack> = {};
      for (const f of RACK_FIELDS) {
        if (m[f] !== b[f]) Object.assign(changed, { [f]: m[f] });
      }
      items.push({ ...item, ...changed });
    } else if (item.kind === 'structure' && b.kind === 'structure' && m.kind === 'structure') {
      const changed: Record<string, unknown> = {};
      for (const f of STRUCTURE_FIELDS) {
        if (m[f] !== b[f]) changed[f] = m[f];
      }
      items.push({ ...item, ...changed });
    } else {
      items.push(item);
    }
  }
  const present = new Set(current.items.map((i) => i.key));
  for (const m of mine.items) {
    if (m.id === null) {
      items.push(m);
    } else if (was.has(m.key) && !present.has(m.key)) {
      const b = was.get(m.key);
      // Only an object this session changed is worth reporting.
      if (b !== undefined && JSON.stringify(b) !== JSON.stringify(m)) dropped.push(m.key);
    }
  }
  return {
    draft: { room, items, nextRef: Math.max(mine.nextRef, current.nextRef) },
    dropped,
  };
}

/**
 * The objects of a draft that are not where they may be: outside the grid or on another object
 * (after a rebase, a CSV load or a smaller grid). Empty when the layout is valid.
 */
export function layoutProblems(draft: RoomDraft): Map<string, 'outside' | 'overlap'> {
  const out = new Map<string, 'outside' | 'overlap'>();
  const grid = { cols: draft.room.cols, rows: draft.room.rows };
  draft.items.forEach((item, i) => {
    if (!insideRoom(item, grid)) out.set(item.key, 'outside');
    for (let j = i + 1; j < draft.items.length; j += 1) {
      const other = draft.items[j];
      if (other !== undefined && overlaps(item, other)) {
        out.set(item.key, 'overlap');
        out.set(other.key, 'overlap');
      }
    }
  });
  return out;
}
