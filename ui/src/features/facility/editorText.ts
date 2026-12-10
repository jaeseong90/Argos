// SPDX-License-Identifier: Apache-2.0
//
// Words of the floor plan and rack editors (docs/26 4, ADR-0011 C-328) that several components
// share: a structure kind's name (wall included), why a place or a field was refused (local checks
// and the server's error reasons) and a field's name. Trusted text only (translations); operator
// text never goes through here.
import type { TFunction } from 'i18next';

import type { ConflictField } from './model/conflict';
import { STRUCTURE_KINDS, type StructureKind } from './model/floor';

type T = TFunction<['common', 'topology']>;

const STRUCTURE_KEYS = {
  aisle: 'topology:facilityEditor.structure.aisle',
  wall: 'topology:facilityEditor.structure.wall',
  door: 'topology:facilityEditor.structure.door',
  ups: 'topology:facilityEditor.structure.ups',
  cooling: 'topology:facilityEditor.structure.cooling',
  pillar: 'topology:facilityEditor.structure.pillar',
  pdu: 'topology:facilityEditor.structure.pdu',
  other: 'topology:facilityEditor.structure.other',
} as const satisfies Record<StructureKind, string>;

function isStructureKind(kind: string): kind is StructureKind {
  return (STRUCTURE_KINDS as readonly string[]).includes(kind);
}

/** The name of a structure kind (`Aisle`, `Wall`, ...); an unknown kind is "Other". */
export function structureName(t: T, kind: string): string {
  return t(STRUCTURE_KEYS[isStructureKind(kind) ? kind : 'other']);
}

/** Reasons the editors explain; anything else is "refused". */
const REASON_KEYS = {
  outside: 'topology:facilityEditor.reason.outside',
  overlap: 'topology:facilityEditor.reason.overlap',
  size: 'topology:facilityEditor.reason.size',
  taken: 'topology:facilityEditor.reason.taken',
  invalid: 'topology:facilityEditor.reason.invalid',
  required: 'topology:facilityEditor.reason.required',
  tooLong: 'topology:facilityEditor.reason.tooLong',
  tilde: 'topology:facilityEditor.reason.tilde',
  control: 'topology:facilityEditor.reason.control',
  stale: 'topology:facilityEditor.reason.stale',
  gone: 'topology:facilityEditor.reason.gone',
  outside_grid: 'topology:facilityEditor.reason.outside_grid',
  out_of_range: 'topology:facilityEditor.reason.out_of_range',
  outside_rack: 'topology:facilityEditor.reason.outside_rack',
  entity_not_found: 'topology:facilityEditor.reason.entity_not_found',
  length: 'topology:facilityEditor.reason.length',
  control_character: 'topology:facilityEditor.reason.control_character',
  // The server's too_many (a key name i18next would read as a plural form).
  too_many: 'topology:facilityEditor.reason.tooMany',
  below: 'topology:facilityEditor.reason.below',
  above: 'topology:facilityEditor.reason.above',
  hidden: 'topology:facilityEditor.reason.hidden',
  name: 'topology:facilityEditor.reason.name',
} as const;

function known<K extends string>(map: Readonly<Record<K, string>>, key: string): key is K {
  return Object.prototype.hasOwnProperty.call(map, key);
}

/** Why something was refused, in words (a local check or a server reason of docs/14 §4.28). */
export function reasonText(t: T, reason: string): string {
  return known(REASON_KEYS, reason)
    ? t(REASON_KEYS[reason])
    : t('topology:facilityEditor.reason.refused');
}

const FIELD_KEYS = {
  name: 'topology:facilityEditor.field.name',
  x: 'topology:facilityEditor.field.x',
  y: 'topology:facilityEditor.field.y',
  w: 'topology:facilityEditor.field.w',
  h: 'topology:facilityEditor.field.h',
  facing: 'topology:facilityEditor.field.facing',
  u_height: 'topology:facilityEditor.field.u_height',
  numbering: 'topology:facilityEditor.field.numbering',
  notes: 'topology:facilityEditor.field.notes',
  kind: 'topology:facilityEditor.field.kind',
  label: 'topology:facilityEditor.field.label',
  version: 'topology:facilityEditor.field.version',
  id: 'topology:facilityEditor.field.id',
  grid_cols: 'topology:facilityEditor.field.grid_cols',
  grid_rows: 'topology:facilityEditor.field.grid_rows',
  u_start: 'topology:facilityEditor.field.u_start',
  u_size: 'topology:facilityEditor.field.u_size',
  face: 'topology:facilityEditor.field.face',
  entity_id: 'topology:facilityEditor.field.entity_id',
} as const;

/** A field of a batch operation in words (`x` → "Place"). */
export function fieldText(t: T, field: string): string {
  return known(FIELD_KEYS, field) ? t(FIELD_KEYS[field]) : t('topology:facilityEditor.field.other');
}

const CONFLICT_FIELD_KEYS = {
  name: 'topology:facilityEditor.conflict.fields.name',
  place: 'topology:facilityEditor.conflict.fields.place',
  size: 'topology:facilityEditor.conflict.fields.size',
  facing: 'topology:facilityEditor.conflict.fields.facing',
  uHeight: 'topology:facilityEditor.conflict.fields.uHeight',
  numbering: 'topology:facilityEditor.conflict.fields.numbering',
  notes: 'topology:facilityEditor.conflict.fields.notes',
  kind: 'topology:facilityEditor.conflict.fields.kind',
  label: 'topology:facilityEditor.conflict.fields.label',
  grid: 'topology:facilityEditor.conflict.fields.grid',
} as const satisfies Record<ConflictField, string>;

/** A field of the conflict comparison in words. */
export function conflictFieldText(t: T, field: ConflictField): string {
  return t(CONFLICT_FIELD_KEYS[field]);
}

const FACING_KEYS = {
  N: 'topology:facility.form.facings.N',
  E: 'topology:facility.form.facings.E',
  S: 'topology:facility.form.facings.S',
  W: 'topology:facility.form.facings.W',
} as const;

/** A facing (`N`) in words ("North"); anything else as it is. */
export function facingText(t: T, facing: string): string {
  return known(FACING_KEYS, facing) ? t(FACING_KEYS[facing]) : facing;
}

const NUMBERING_KEYS = {
  bottom_up: 'topology:facility.form.numberings.bottom_up',
  top_down: 'topology:facility.form.numberings.top_down',
} as const;

/** A U numbering (`bottom_up`) in words; anything else as it is. */
export function numberingText(t: T, numbering: string): string {
  return known(NUMBERING_KEYS, numbering) ? t(NUMBERING_KEYS[numbering]) : numbering;
}
