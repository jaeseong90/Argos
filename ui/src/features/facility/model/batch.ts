// SPDX-License-Identifier: Apache-2.0
//
// One save of an edit session as one batch call (docs/26 4.2, docs/14 §4.28, ADR-0011 C-328): the
// difference between the room as it was read (the base) and the draft becomes the operations of
// `POST /facility/rooms/{roomId}/batch` (delete, update with only the fields that changed and the
// version read, create with a client reference) and the room patch; a draft with more operations
// than one batch takes (500 for a room, 200 for a rack) is refused, never split into several
// transactions. The server's field errors (`ops[3].x: overlap`, `room.grid_cols: outside_grid`)
// are mapped back onto the draft's objects so the editor can mark them.
import type { ErrorDetail } from '../../../api/errors';
import type { FacilityRoomBatchOp, FacilityRoomPatch } from '../../../api/facility';

import type { DraftItem, DraftRack, DraftStructure, RoomDraft } from './draft';

/** Most operations of one room batch and one rack batch (docs/14 §4.28). */
export const ROOM_BATCH_MAX_OPS = 500;
export const RACK_BATCH_MAX_OPS = 200;

/** One operation of a room batch and the room fields it replaces (generated contract types). */
export type RoomBatchOp = FacilityRoomBatchOp;
export type RoomPatch = FacilityRoomPatch;

export interface RoomBatchPlan {
  readonly ops: RoomBatchOp[];
  /** The draft key of each operation (index = op index). */
  readonly opKeys: string[];
  readonly room: RoomPatch | null;
  readonly counts: { readonly create: number; readonly update: number; readonly delete: number };
}

function rackFields(rack: DraftRack): Omit<RoomBatchOp, 'op' | 'target'> {
  return {
    name: rack.name,
    u_height: rack.uHeight,
    numbering: rack.numbering,
    x: rack.x,
    y: rack.y,
    w: rack.w,
    h: rack.h,
    facing: rack.facing,
    ...(rack.notes === '' ? {} : { notes: rack.notes }),
  };
}

function structureFields(structure: DraftStructure): Omit<RoomBatchOp, 'op' | 'target'> {
  return {
    kind: structure.structure,
    x: structure.x,
    y: structure.y,
    w: structure.w,
    h: structure.h,
    ...(structure.label === '' ? {} : { label: structure.label }),
  };
}

/** The fields of `now` that differ from `was` (an empty notes or label clears it: ''). */
function changedFields(was: DraftItem, now: DraftItem): Omit<RoomBatchOp, 'op' | 'target'> {
  const out: Omit<RoomBatchOp, 'op' | 'target'> = {};
  if (was.x !== now.x) out.x = now.x;
  if (was.y !== now.y) out.y = now.y;
  if (was.w !== now.w) out.w = now.w;
  if (was.h !== now.h) out.h = now.h;
  if (was.kind === 'rack' && now.kind === 'rack') {
    if (was.name !== now.name) out.name = now.name;
    if (was.uHeight !== now.uHeight) out.u_height = now.uHeight;
    if (was.numbering !== now.numbering) out.numbering = now.numbering;
    if (was.facing !== now.facing) out.facing = now.facing;
    if (was.notes !== now.notes) out.notes = now.notes;
  } else if (was.kind === 'structure' && now.kind === 'structure') {
    if (was.structure !== now.structure) out.kind = now.structure;
    if (was.label !== now.label) out.label = now.label;
  }
  return out;
}

/**
 * The batch of a draft against its base: deletes first, then updates (changed fields only, with
 * the version read), then creates (with the draft key as the client reference), and the room
 * patch when the room's name, grid or notes changed.
 */
export function roomBatch(base: RoomDraft, draft: RoomDraft, roomVersion: number): RoomBatchPlan {
  const ops: RoomBatchOp[] = [];
  const opKeys: string[] = [];
  const now = new Map(draft.items.map((i) => [i.key, i]));
  const counts = { create: 0, update: 0, delete: 0 };
  for (const was of base.items) {
    if (was.id === null || now.has(was.key)) continue;
    ops.push({ op: 'delete', target: was.kind, id: was.id, version: was.version ?? 0 });
    opKeys.push(was.key);
    counts.delete += 1;
  }
  const before = new Map(base.items.map((i) => [i.key, i]));
  for (const item of draft.items) {
    const was = before.get(item.key);
    if (item.id === null || was === undefined) continue;
    const fields = changedFields(was, item);
    if (Object.keys(fields).length === 0) continue;
    ops.push({
      op: 'update',
      target: item.kind,
      id: item.id,
      version: item.version ?? 0,
      ...fields,
    });
    opKeys.push(item.key);
    counts.update += 1;
  }
  for (const item of draft.items) {
    if (item.id !== null) continue;
    ops.push({
      op: 'create',
      target: item.kind,
      ref: item.key,
      ...(item.kind === 'rack' ? rackFields(item) : structureFields(item)),
    });
    opKeys.push(item.key);
    counts.create += 1;
  }
  const r = draft.room;
  const b = base.room;
  const roomChanged =
    r.name !== b.name || r.cols !== b.cols || r.rows !== b.rows || r.notes !== b.notes;
  return {
    ops,
    opKeys,
    counts,
    room: roomChanged
      ? {
          name: r.name,
          grid_cols: r.cols,
          grid_rows: r.rows,
          // The patch replaces the notes: absent clears them.
          ...(r.notes === '' ? {} : { notes: r.notes }),
          version: roomVersion,
        }
      : null,
  };
}

/** True when the plan changes nothing. */
export function emptyPlan(plan: {
  readonly ops: readonly unknown[];
  readonly room?: unknown;
}): boolean {
  return plan.ops.length === 0 && (plan.room === null || plan.room === undefined);
}

/** A server refusal of one field (`x`, `name`, `version`, ...). */
export interface FieldRefusal {
  readonly field: string;
  readonly reason: string;
}

export interface MappedErrors {
  /** Refusals of the draft's objects, by key. */
  readonly byKey: ReadonlyMap<string, readonly FieldRefusal[]>;
  /** Refusals of the room's own fields (`room.name`, `room.grid_cols`, ...). */
  readonly room: readonly FieldRefusal[];
  /** Everything else (`ops: too_many`, `racks: too_many`, a detail without a field). */
  readonly general: readonly FieldRefusal[];
}

const OP_FIELD = /^ops\[(\d+)\]\.(.+)$/;

/** The server's error details mapped back onto the draft (index of op → its key). */
export function mapErrors(
  details: readonly ErrorDetail[],
  opKeys: readonly string[],
): MappedErrors {
  const byKey = new Map<string, FieldRefusal[]>();
  const room: FieldRefusal[] = [];
  const general: FieldRefusal[] = [];
  for (const detail of details) {
    const field = detail.field ?? '';
    const match = OP_FIELD.exec(field);
    const key = match === null ? undefined : opKeys[Number(match[1])];
    if (match !== null && key !== undefined) {
      const list = byKey.get(key) ?? [];
      list.push({ field: match[2] ?? '', reason: detail.reason });
      byKey.set(key, list);
    } else if (field.startsWith('room.')) {
      room.push({ field: field.slice('room.'.length), reason: detail.reason });
    } else {
      general.push({ field, reason: detail.reason });
    }
  }
  return { byKey, room, general };
}
