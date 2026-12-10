// SPDX-License-Identifier: Apache-2.0
//
// Drafts of the floor plan editor's tests (docs/26 4, ADR-0011 C-328): a 12 × 8 room with racks
// A01 and A02 (saved, one cell wide, two deep) and an aisle, and builders for more. Test-only.
import { untrusted } from '../../../api/untrusted';
import type { DraftRack, DraftStructure, RoomDraft } from '../model/draft';

export function draftRack(
  key: string,
  x: number,
  y: number,
  overrides: Partial<Omit<DraftRack, 'name' | 'notes'>> & {
    readonly name?: string;
    readonly notes?: string;
  } = {},
): DraftRack {
  const { name, notes, ...rest } = overrides;
  return {
    kind: 'rack',
    key,
    id: key,
    version: 3,
    name: untrusted(name ?? key),
    x,
    y,
    w: 1,
    h: 2,
    facing: 'S',
    uHeight: 42,
    numbering: 'bottom_up',
    notes: untrusted(notes ?? ''),
    health: 'ok',
    down: 0,
    warning: 0,
    ...rest,
  };
}

export function draftStructure(
  key: string,
  x: number,
  y: number,
  overrides: Partial<Omit<DraftStructure, 'label'>> & { readonly label?: string } = {},
): DraftStructure {
  const { label, ...rest } = overrides;
  return {
    kind: 'structure',
    key,
    id: key,
    version: 2,
    structure: 'aisle',
    label: untrusted(label ?? ''),
    x,
    y,
    w: 6,
    h: 1,
    ...rest,
  };
}

/** A 12 × 8 room: racks A01 (1,1) and A02 (2,1), an aisle along row 3 from column 0. */
export function roomDraft(overrides: Partial<RoomDraft> = {}): RoomDraft {
  return {
    room: { name: untrusted('Hall 1'), cols: 12, rows: 8, notes: untrusted('') },
    items: [
      draftRack('r-a01', 1, 1, { name: 'A01' }),
      draftRack('r-a02', 2, 1, { name: 'A02' }),
      draftStructure('s-aisle', 0, 3),
    ],
    nextRef: 1,
    ...overrides,
  };
}
