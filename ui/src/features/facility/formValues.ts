// SPDX-License-Identifier: Apache-2.0
//
// The starting values of the facility forms (ADR-0011 C-322, docs/25 §3.4). Names, labels and notes
// are typed by operators but come back from the API as collected text (Untrusted): an edit form
// shows them as the plain value of its own text box, never as markup.
import type { FacilityRack, FacilityRoom, FacilitySite } from '../../api/facility';
import type { Untrusted } from '../../api/untrusted';

import type { EntityChoice, FormValues } from './FacilityForm';
import type { FloorStructure } from './model/floor';
import type { RackEntity, RackItem } from './model/rack';

/** The text of an optional name, label or note ('' when there is none). */
export function textOf(value: Untrusted | string | null | undefined): string {
  return value === null || value === undefined ? '' : String(value);
}

/** A new site (null) or an existing one. */
export function siteValues(site: FacilitySite | null): FormValues {
  return site === null
    ? { name: '', description: '' }
    : { name: textOf(site.name), description: textOf(site.description) };
}

export function roomValues(room: FacilityRoom): FormValues {
  return {
    name: textOf(room.name),
    grid_cols: String(room.grid_cols),
    grid_rows: String(room.grid_rows),
    notes: textOf(room.notes),
  };
}

export function rackValues(rack: FacilityRack): FormValues {
  return {
    name: textOf(rack.name),
    u_height: String(rack.u_height),
    numbering: rack.numbering,
    facing: rack.facing,
    notes: textOf(rack.notes),
  };
}

export function itemValues(item: RackItem): FormValues {
  return {
    kind: item.kind,
    entity_id: item.entity?.id ?? '',
    label: textOf(item.label),
    u_start: String(item.uStart),
    u_size: String(item.uSize),
    face: item.face,
    notes: textOf(item.notes),
  };
}

/** A new structure (null: an aisle of one cell) or an existing one. */
export function structureValues(structure: FloorStructure | null): FormValues {
  return structure === null
    ? { kind: 'aisle', label: '', w: '1', h: '1' }
    : {
        kind: structure.structure,
        label: textOf(structure.label),
        w: String(structure.w),
        h: String(structure.h),
      };
}

/** The equipment an item is mounted with, as the form's chosen entity. */
export function entityChoiceOf(entity: RackEntity | null): EntityChoice | null {
  return entity === null
    ? null
    : { id: entity.id, kind: entity.kind, name: entity.name, detail: null };
}
