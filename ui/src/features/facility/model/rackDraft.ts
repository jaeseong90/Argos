// SPDX-License-Identifier: Apache-2.0
//
// The draft of a rack edit session (docs/26 4.2, 4.6, ADR-0011 C-328): the rack's mounted items as
// the operator is changing them (device types and unplaced entities added, items moved, resized,
// turned to the other face, relabelled, removed), before one save sends them as one batch of
// `POST /facility/racks/{rackId}/batch` (at most 200 operations). A new item's id is a client
// reference (`new-1`, ...); every change is checked with the rack model's mount rules first. An item
// whose entity the user may not see (hidden) is never changed.
import type { FacilityRackBatchOp } from '../../../api/facility';

import { mountProblem, type Face, type MountProblem, type Rack, type RackItem } from './rack';

export const NEW_ITEM_PREFIX = 'new-';

export interface RackDraft {
  readonly items: readonly RackItem[];
  readonly nextRef: number;
}

export function rackDraftOf(items: readonly RackItem[]): RackDraft {
  return { items: [...items], nextRef: 1 };
}

export function isNewItem(id: string): boolean {
  return id.startsWith(NEW_ITEM_PREFIX);
}

export type RackEdit =
  | { readonly ok: true; readonly draft: RackDraft; readonly id: string }
  | { readonly ok: false; readonly problem: MountProblem | 'hidden' };

/** A new item (no id or version yet) added where it fits. */
export function addRackItem(
  draft: RackDraft,
  rack: Pick<Rack, 'uHeight'>,
  item: Omit<RackItem, 'id' | 'version' | 'hidden' | 'deleted'>,
): RackEdit {
  const problem = mountProblem(item, rack, draft.items);
  if (problem !== null) return { ok: false, problem };
  const id = `${NEW_ITEM_PREFIX}${String(draft.nextRef)}`;
  const full: RackItem = { ...item, id, version: 0, hidden: false, deleted: false };
  return { ok: true, draft: { items: [...draft.items, full], nextRef: draft.nextRef + 1 }, id };
}

/** An item with changed fields, checked where it lands. */
export function changeRackItem(
  draft: RackDraft,
  rack: Pick<Rack, 'uHeight'>,
  id: string,
  fields: Partial<
    Pick<RackItem, 'uStart' | 'uSize' | 'face' | 'kind' | 'label' | 'notes' | 'entity'>
  >,
): RackEdit {
  const item = draft.items.find((i) => i.id === id);
  if (item === undefined) return { ok: false, problem: 'overlap' };
  if (item.hidden) return { ok: false, problem: 'hidden' };
  const next = { ...item, ...fields };
  const problem = mountProblem(next, rack, draft.items, id);
  if (problem !== null) return { ok: false, problem };
  return {
    ok: true,
    draft: { ...draft, items: draft.items.map((i) => (i.id === id ? next : i)) },
    id,
  };
}

export function removeRackItem(draft: RackDraft, id: string): RackDraft {
  const item = draft.items.find((i) => i.id === id);
  if (item === undefined || item.hidden) return draft;
  return { ...draft, items: draft.items.filter((i) => i.id !== id) };
}

/** The face an item turns to with R: front → rear → full → front. */
export function nextFace(face: Face): Face {
  return face === 'front' ? 'rear' : face === 'rear' ? 'full' : 'front';
}

export interface RackBatchPlan {
  readonly ops: FacilityRackBatchOp[];
  readonly opKeys: string[];
  readonly counts: { readonly create: number; readonly update: number; readonly delete: number };
}

/** The batch of a rack draft against the items read: deletes, updates (changed fields), creates. */
export function rackBatch(base: readonly RackItem[], draft: RackDraft): RackBatchPlan {
  const ops: FacilityRackBatchOp[] = [];
  const opKeys: string[] = [];
  const counts = { create: 0, update: 0, delete: 0 };
  const now = new Map(draft.items.map((i) => [i.id, i]));
  for (const was of base) {
    if (now.has(was.id)) continue;
    ops.push({ op: 'delete', id: was.id, version: was.version });
    opKeys.push(was.id);
    counts.delete += 1;
  }
  const before = new Map(base.map((i) => [i.id, i]));
  for (const item of draft.items) {
    const was = before.get(item.id);
    if (was === undefined || isNewItem(item.id)) continue;
    const op: FacilityRackBatchOp = { op: 'update', id: item.id, version: item.version };
    let changed = false;
    if (was.uStart !== item.uStart) {
      op.u_start = item.uStart;
      changed = true;
    }
    if (was.uSize !== item.uSize) {
      op.u_size = item.uSize;
      changed = true;
    }
    if (was.face !== item.face) {
      op.face = item.face;
      changed = true;
    }
    if (was.kind !== item.kind) {
      op.kind = item.kind;
      changed = true;
    }
    if ((was.label ?? '') !== (item.label ?? '')) {
      op.label = item.label ?? '';
      changed = true;
    }
    if ((was.notes ?? '') !== (item.notes ?? '')) {
      op.notes = item.notes ?? '';
      changed = true;
    }
    if ((was.entity?.id ?? null) !== (item.entity?.id ?? null)) {
      op.entity_id = item.entity?.id ?? '';
      changed = true;
    }
    if (!changed) continue;
    ops.push(op);
    opKeys.push(item.id);
    counts.update += 1;
  }
  for (const item of draft.items) {
    if (!isNewItem(item.id)) continue;
    ops.push({
      op: 'create',
      ref: item.id,
      u_start: item.uStart,
      u_size: item.uSize,
      face: item.face,
      kind: item.kind,
      ...(item.entity === null ? {} : { entity_id: item.entity.id }),
      ...(item.label === null || item.label === '' ? {} : { label: item.label }),
      ...(item.notes === null || item.notes === '' ? {} : { notes: item.notes }),
    });
    opKeys.push(item.id);
    counts.create += 1;
  }
  return { ops, opKeys, counts };
}

/** True when two rack drafts hold the same items (a save would change nothing). */
export function sameRackDraft(base: readonly RackItem[], draft: RackDraft): boolean {
  return rackBatch(base, draft).ops.length === 0;
}

/**
 * This session's changes applied on top of the rack as it is now (a save refused with 409): what
 * this session changed wins field by field, items it removed stay removed, items it added are
 * added; an item the other side removed cannot be changed any more and is dropped (its id in
 * `dropped`). The caller checks the result with mountProblems before the next save.
 */
export function rebaseRack(
  base: readonly RackItem[],
  mine: RackDraft,
  current: readonly RackItem[],
): { readonly draft: RackDraft; readonly dropped: readonly string[] } {
  const was = new Map(base.map((i) => [i.id, i]));
  const mineById = new Map(mine.items.map((i) => [i.id, i]));
  const items: RackItem[] = [];
  for (const item of current) {
    const b = was.get(item.id);
    const m = mineById.get(item.id);
    if (b !== undefined && m === undefined) continue;
    if (b === undefined || m === undefined) {
      items.push(item);
      continue;
    }
    const changed: Partial<RackItem> = {};
    for (const f of ['uStart', 'uSize', 'face', 'kind', 'label', 'notes', 'entity'] as const) {
      if (f === 'entity' ? (m.entity?.id ?? null) !== (b.entity?.id ?? null) : m[f] !== b[f]) {
        Object.assign(changed, { [f]: m[f] });
      }
    }
    items.push({ ...item, ...changed });
  }
  const present = new Set(current.map((i) => i.id));
  const dropped: string[] = [];
  for (const m of mine.items) {
    if (isNewItem(m.id)) items.push(m);
    else if (was.has(m.id) && !present.has(m.id) && was.get(m.id) !== m) dropped.push(m.id);
  }
  return { draft: { items, nextRef: mine.nextRef }, dropped };
}

/** The items of a draft that overlap another or leave the rack (after a rebase). */
export function mountProblems(
  rack: Pick<Rack, 'uHeight'>,
  draft: RackDraft,
): Map<string, MountProblem> {
  const out = new Map<string, MountProblem>();
  for (const item of draft.items) {
    const problem = mountProblem(item, rack, draft.items, item.id);
    if (problem !== null) out.set(item.id, problem);
  }
  return out;
}
