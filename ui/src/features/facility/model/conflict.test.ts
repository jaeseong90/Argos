// SPDX-License-Identifier: Apache-2.0
//
// T-UI-538 (C-328, docs/26 4.2): a save refused with 409 version_conflict: the objects either
// side changed since the session read the room (mine next to current, field by field, clashes
// first), objects this session created shown as mine only, and "reapply my changes on top": what
// this session changed wins field by field, the other side's other changes stay, an object the
// other side deleted is dropped and reported, and an overlap the merge produces is found before
// the next save.
// Requirements (test/README.md §5): { type: 'req', description: 'C-328' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { draftRack, roomDraft } from '../testing/editorFixtures';

import { conflictRows, layoutProblems, rebase } from './conflict';
import { addItems, moveItems, removeItems, updateRacks, type RoomDraft } from './draft';

function ok(result: ReturnType<typeof moveItems>): RoomDraft {
  if (!result.ok) throw new Error(result.problem);
  return result.draft;
}

describe('T-UI-538 conflict diff and rebase', () => {
  const base = roomDraft();
  // This session: A01 moved right by 5, a new rack B01.
  const mine = ok(
    addItems(ok(moveItems(base, ['r-a01'], 5, 0)), [
      { kind: 'rack', name: 'B01', x: 8, y: 5, w: 1, h: 1, facing: 'S' },
    ]),
  );
  // The other save: A01 renamed (version 4), A02 deleted, the room renamed.
  const current: RoomDraft = {
    ...base,
    room: { ...base.room, name: untrusted('Hall 1 east') },
    items: [
      draftRack('r-a01', 1, 1, { name: 'A01-core', version: 4 }),
      base.items[2] ?? draftRack('x', 0, 0),
    ],
  };

  it('lists what each side changed, object by object', () => {
    const rows = conflictRows(base, mine, current);
    const byKey = new Map(rows.map((r) => [r.key, r]));
    expect(byKey.get('room')).toMatchObject({ mine: 'unchanged', current: 'updated' });
    expect(byKey.get('r-a01')).toMatchObject({
      target: 'rack',
      mine: 'updated',
      current: 'updated',
      clash: false,
    });
    expect(byKey.get('r-a01')?.fields.map((f) => [f.field, f.mine, f.current])).toEqual(
      expect.arrayContaining([
        ['place', '6, 1', '1, 1'],
        ['name', 'A01', 'A01-core'],
      ]),
    );
    expect(byKey.get('r-a02')).toMatchObject({ mine: 'unchanged', current: 'deleted' });
    expect(byKey.get('n1')).toMatchObject({ mine: 'created', current: 'unchanged' });
    expect(byKey.has('s-aisle')).toBe(false);
  });

  it('flags an object both sides changed differently or one side deleted', () => {
    const mineMovesA02 = ok(moveItems(base, ['r-a02'], 0, 4));
    const rows = conflictRows(base, mineMovesA02, current);
    expect(rows[1]).toMatchObject({
      key: 'r-a02',
      mine: 'updated',
      current: 'deleted',
      clash: true,
    });
    const both = updateRacks(base, ['r-a01'], { name: untrusted('A01-edge') });
    if (!both.ok) throw new Error(both.problem);
    const clash = conflictRows(base, both.draft, current).find((r) => r.key === 'r-a01');
    expect(clash?.clash).toBe(true);
  });

  it('reapplies my changes on top of the current room', () => {
    const result = rebase(base, mine, current);
    const a01 = result.draft.items.find((i) => i.key === 'r-a01');
    // My move wins, their new name and version stay.
    expect(a01).toMatchObject({ x: 6, y: 1, name: 'A01-core', version: 4 });
    expect(result.draft.items.some((i) => i.key === 'r-a02')).toBe(false);
    expect(result.draft.items.some((i) => i.key === 'n1')).toBe(true);
    expect(result.draft.room.name).toBe('Hall 1 east');
    expect(result.dropped).toEqual([]);
    expect(layoutProblems(result.draft).size).toBe(0);
  });

  it('drops a change to an object the other side deleted and finds a new overlap', () => {
    const mineMovesA02 = ok(moveItems(base, ['r-a02'], 0, 4));
    expect(rebase(base, mineMovesA02, current).dropped).toEqual(['r-a02']);
    // Their save put a rack where mine moved A01.
    const busy: RoomDraft = {
      ...current,
      items: [...current.items, draftRack('r-new', 6, 1, { name: 'Z01' })],
    };
    const merged = rebase(base, mine, busy).draft;
    expect(layoutProblems(merged).get('r-a01')).toBe('overlap');
    expect(layoutProblems(merged).get('r-new')).toBe('overlap');
    // A delete in this session stays a delete.
    const deleted = rebase(base, removeItems(base, ['r-a01']), current).draft;
    expect(deleted.items.some((i) => i.key === 'r-a01')).toBe(false);
  });
});
