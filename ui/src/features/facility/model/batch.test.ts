// SPDX-License-Identifier: Apache-2.0
//
// T-UI-537 (C-328, docs/26 4.2, docs/14 §4.28): one save of an edit session as one batch: deletes,
// partial updates (only the changed fields, with the version read; an emptied note sent as '' to
// clear it), creates with the draft key as client reference, the room patch only when the room
// changed, an unchanged draft sending nothing, and the server's field errors mapped back onto the
// draft's objects. The rack session's batch: delete, partial update (a changed entity, an
// unmount), create of a device type and of an unplaced entity, hidden items never changed.
// Requirements (test/README.md §5): { type: 'req', description: 'C-328' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { draftStructure, roomDraft } from '../testing/editorFixtures';
import { rackItem, rackItems, RACK } from '../testing/fixtures';

import { emptyPlan, mapErrors, roomBatch, ROOM_BATCH_MAX_OPS } from './batch';
import {
  addItems,
  moveItems,
  removeItems,
  updateRacks,
  updateRoom,
  updateStructures,
} from './draft';
import {
  addRackItem,
  changeRackItem,
  rackBatch,
  rackDraftOf,
  removeRackItem,
  sameRackDraft,
} from './rackDraft';

describe('T-UI-537a room batch from the draft', () => {
  it('sends nothing for an unchanged draft', () => {
    const base = roomDraft();
    const plan = roomBatch(base, base, 4);
    expect(plan.ops).toEqual([]);
    expect(plan.room).toBeNull();
    expect(emptyPlan(plan)).toBe(true);
  });

  it('sends only the changed fields with the version read', () => {
    const base = roomDraft();
    const moved = moveItems(base, ['r-a02'], 0, 3);
    if (!moved.ok) throw new Error(moved.problem);
    const renamed = updateRacks(moved.draft, ['r-a01'], {
      name: untrusted('A11'),
      notes: untrusted(''),
    });
    if (!renamed.ok) throw new Error(renamed.problem);
    const plan = roomBatch(base, renamed.draft, 4);
    // A02 moved down (y only); A01 renamed; nothing else.
    expect(plan.ops).toEqual([
      { op: 'update', target: 'rack', id: 'r-a01', version: 3, name: 'A11' },
      { op: 'update', target: 'rack', id: 'r-a02', version: 3, y: 4 },
    ]);
    expect(plan.opKeys).toEqual(['r-a01', 'r-a02']);
    expect(plan.counts).toEqual({ create: 0, update: 2, delete: 0 });
  });

  it('clears a note with an empty string and changes a structure label', () => {
    const base = roomDraft({
      items: [draftStructure('s1', 0, 0, { label: 'Old', w: 3 })],
    });
    const changed = updateStructures(base, ['s1'], { label: untrusted(''), w: 8 });
    if (!changed.ok) throw new Error(changed.problem);
    expect(roomBatch(base, changed.draft, 4).ops).toEqual([
      { op: 'update', target: 'structure', id: 's1', version: 2, w: 8, label: '' },
    ]);
  });

  it('deletes first, then updates, then creates with client references', () => {
    const base = roomDraft();
    const added = addItems(removeItems(base, ['r-a01']), [
      { kind: 'rack', name: 'B01', x: 5, y: 5, w: 1, h: 1, facing: 'N', uHeight: 48 },
      { kind: 'structure', structure: 'wall', x: 0, y: 7, w: 12, h: 1, label: 'North wall' },
    ]);
    if (!added.ok) throw new Error(added.problem);
    const moved = moveItems(added.draft, ['s-aisle'], 1, 0);
    if (!moved.ok) throw new Error(moved.problem);
    const plan = roomBatch(base, moved.draft, 4);
    expect(plan.ops.map((o) => [o.op, o.target, o.id ?? o.ref])).toEqual([
      ['delete', 'rack', 'r-a01'],
      ['update', 'structure', 's-aisle'],
      ['create', 'rack', 'n1'],
      ['create', 'structure', 'n2'],
    ]);
    expect(plan.ops[0]).toEqual({ op: 'delete', target: 'rack', id: 'r-a01', version: 3 });
    expect(plan.ops[2]).toEqual({
      op: 'create',
      target: 'rack',
      ref: 'n1',
      name: 'B01',
      u_height: 48,
      numbering: 'bottom_up',
      x: 5,
      y: 5,
      w: 1,
      h: 1,
      facing: 'N',
    });
    expect(plan.ops[3]).toMatchObject({ kind: 'wall', w: 12, label: 'North wall' });
    expect(plan.counts).toEqual({ create: 2, update: 1, delete: 1 });
  });

  it('adds the room patch only when the room changed', () => {
    const base = roomDraft();
    const grown = updateRoom(base, { cols: 20, notes: untrusted('Raised floor') });
    if (!grown.ok) throw new Error(grown.problem);
    expect(roomBatch(base, grown.draft, 4).room).toEqual({
      name: 'Hall 1',
      grid_cols: 20,
      grid_rows: 8,
      notes: 'Raised floor',
      version: 4,
    });
    // A grid that would leave an object outside is refused before any save.
    expect(updateRoom(base, { cols: 4 })).toMatchObject({ ok: false, problem: 'outside' });
    expect(ROOM_BATCH_MAX_OPS).toBe(500);
  });

  it('maps the server field errors back onto the draft objects', () => {
    const mapped = mapErrors(
      [
        { field: 'ops[1].x', reason: 'overlap' },
        { field: 'ops[1].name', reason: 'taken' },
        { field: 'ops[0].version', reason: 'stale' },
        { field: 'room.grid_cols', reason: 'outside_grid' },
        { field: 'ops', reason: 'too_many' },
        { field: 'ops[9].x', reason: 'outside_grid' },
      ],
      ['r-a01', 'n1'],
    );
    expect(mapped.byKey.get('n1')).toEqual([
      { field: 'x', reason: 'overlap' },
      { field: 'name', reason: 'taken' },
    ]);
    expect(mapped.byKey.get('r-a01')).toEqual([{ field: 'version', reason: 'stale' }]);
    expect(mapped.room).toEqual([{ field: 'grid_cols', reason: 'outside_grid' }]);
    expect(mapped.general).toEqual([
      { field: 'ops', reason: 'too_many' },
      { field: 'ops[9].x', reason: 'outside_grid' },
    ]);
  });
});

describe('T-UI-537b rack batch from the draft', () => {
  const rack = { uHeight: RACK.uHeight };

  it('deletes, updates changed fields and creates device types and entities', () => {
    const base = rackItems();
    const switchItem = base.find((i) => i.id === 'i-sw');
    if (switchItem === undefined) throw new Error('fixture');
    let draft = rackDraftOf(base);
    const moved = changeRackItem(draft, rack, 'i-sw', { uStart: switchItem.uStart - 3 });
    if (!moved.ok) throw new Error(moved.problem);
    draft = removeRackItem(moved.draft, 'i-srv');
    const server = addRackItem(draft, rack, {
      uStart: 5,
      uSize: 2,
      face: 'full',
      kind: 'device',
      label: untrusted('Server 2U'),
      entity: null,
      notes: null,
    });
    if (!server.ok) throw new Error(server.problem);
    const entity = addRackItem(server.draft, rack, {
      uStart: 8,
      uSize: 1,
      face: 'full',
      kind: 'device',
      label: null,
      entity: { id: 'e-host-9', kind: 'host', name: untrusted('db-9'), health: 'ok', figures: [] },
      notes: null,
    });
    if (!entity.ok) throw new Error(entity.problem);
    const plan = rackBatch(base, entity.draft);
    expect(plan.ops).toEqual([
      { op: 'delete', id: 'i-srv', version: base.find((i) => i.id === 'i-srv')?.version },
      { op: 'update', id: 'i-sw', version: switchItem.version, u_start: switchItem.uStart - 3 },
      {
        op: 'create',
        ref: 'new-1',
        u_start: 5,
        u_size: 2,
        face: 'full',
        kind: 'device',
        label: 'Server 2U',
      },
      {
        op: 'create',
        ref: 'new-2',
        u_start: 8,
        u_size: 1,
        face: 'full',
        kind: 'device',
        entity_id: 'e-host-9',
      },
    ]);
    expect(plan.opKeys).toEqual(['i-srv', 'i-sw', 'new-1', 'new-2']);
  });

  it('refuses a mount that overlaps and never changes a hidden item', () => {
    const base = rackItems();
    const draft = rackDraftOf(base);
    const switchItem = base.find((i) => i.id === 'i-sw');
    const clash = addRackItem(draft, rack, {
      uStart: switchItem?.uStart ?? 1,
      uSize: 1,
      face: 'front',
      kind: 'blank',
      label: untrusted('Blank'),
      entity: null,
      notes: null,
    });
    expect(clash).toEqual({ ok: false, problem: 'overlap' });
    const hidden = base.find((i) => i.hidden);
    if (hidden === undefined) throw new Error('fixture');
    expect(changeRackItem(draft, rack, hidden.id, { uStart: 1 })).toEqual({
      ok: false,
      problem: 'hidden',
    });
    expect(removeRackItem(draft, hidden.id)).toBe(draft);
    expect(sameRackDraft(base, draft)).toBe(true);
  });

  it('unmounts an entity with an empty entity id', () => {
    const item = rackItem('only', 10, 1, {
      entity: { id: 'e1', kind: 'host', name: untrusted('h'), health: 'ok', figures: [] },
    });
    const draft = changeRackItem(rackDraftOf([item]), rack, 'only', {
      entity: null,
      label: untrusted('Spare'),
    });
    if (!draft.ok) throw new Error(draft.problem);
    expect(rackBatch([item], draft.draft).ops).toEqual([
      { op: 'update', id: 'only', version: item.version, label: 'Spare', entity_id: '' },
    ]);
  });
});
