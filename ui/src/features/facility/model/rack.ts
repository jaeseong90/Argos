// SPDX-License-Identifier: Apache-2.0
//
// The rack elevation (docs/25 §3.2, §3.3, ADR-0011 C-322), kept apart from React so it is tested
// without a DOM: rack units numbered either way (`bottom_up`: U1 at the bottom, the default;
// `top_down`: U1 at the top), the front and rear columns (a `full` item fills both at the same
// height), where an item sits on the drawing, the checks the editor applies before it asks the
// server (inside the rack, no two items of one face, or a full item and anything, share a unit:
// the server checks again), moving an item by units, the free starts of a new item and the
// occupancy. Item labels and entity names are operator-typed or collected text: Untrusted,
// rendered with SafeText or SafeSvgText only (SEC-131). An entity the viewer may not see is a
// "hidden" block without name, state or figures (SEC-132).
import type { Untrusted } from '../../../api/untrusted';

import type { Health } from './floor';

export const U_HEIGHT_MIN = 1;
export const U_HEIGHT_MAX = 60;
export const U_HEIGHT_DEFAULT = 42;
export const ITEM_U_MAX = 20;
/** Items of one rack (docs/25 §1). */
export const RACK_ITEMS_MAX = 120;

export const NUMBERINGS = ['bottom_up', 'top_down'] as const;
export type Numbering = (typeof NUMBERINGS)[number];

export const FACES = ['front', 'rear', 'full'] as const;
export type Face = (typeof FACES)[number];

/** The two columns of the drawing. */
export type Side = 'front' | 'rear';

export const ITEM_KINDS = ['device', 'patch_panel', 'blank', 'pdu', 'other'] as const;
export type ItemKind = (typeof ITEM_KINDS)[number];

/** Entities an item can stand for (docs/25 §1). */
export const ENTITY_KINDS = ['network_device', 'host', 'database'] as const;
export type EntityKind = (typeof ENTITY_KINDS)[number];

/** One key figure of a mounted entity (docs/25 §3.2), chosen by the server per entity kind. */
export interface ItemFigure {
  /** cpu, memory, temperature, interfaces, alerts, disk, instances, collection, load, blocked */
  readonly key: string;
  readonly value: number | null;
  /** percent, celsius, count, ratio (`interfaces`: up of total), or a word (collection state) */
  readonly unit: string;
  /** For `interfaces`: the total (value = up). */
  readonly total?: number | null;
  /** For `collection`: the state word key. */
  readonly text?: string | null;
}

export interface RackEntity {
  readonly id: string;
  readonly kind: EntityKind;
  readonly name: Untrusted;
  readonly health: Health;
  readonly figures: readonly ItemFigure[];
}

export interface RackItem {
  readonly id: string;
  readonly uStart: number;
  readonly uSize: number;
  readonly face: Face;
  readonly kind: ItemKind;
  /** The operator's label; for an item whose entity was deleted, the entity's last name. */
  readonly label: Untrusted | null;
  /** The mounted entity (null: a label item, or the entity is gone or hidden). */
  readonly entity: RackEntity | null;
  /** The entity exists but the viewer may not see it (SEC-132). */
  readonly hidden: boolean;
  /** The item referred to an entity that was deleted. */
  readonly deleted: boolean;
  readonly notes: Untrusted | null;
  readonly version: number;
}

export interface Rack {
  readonly id: string;
  readonly name: Untrusted;
  readonly uHeight: number;
  readonly numbering: Numbering;
}

/** The unit number shown on row `row` (0 = the top row). */
export function uLabel(row: number, height: number, numbering: Numbering): number {
  return numbering === 'bottom_up' ? height - row : row + 1;
}

/** The top row (0 = top) of an item that starts at `uStart` and spans `uSize` units. */
export function topRow(
  uStart: number,
  uSize: number,
  height: number,
  numbering: Numbering,
): number {
  return numbering === 'bottom_up' ? height - (uStart + uSize - 1) : uStart - 1;
}

/** The start unit of an item whose top edge is on row `row` (the inverse of topRow). */
export function startAtRow(
  row: number,
  uSize: number,
  height: number,
  numbering: Numbering,
): number {
  return numbering === 'bottom_up' ? height - row - uSize + 1 : row + 1;
}

/** The columns an item is drawn in. */
export function sidesOf(face: Face): readonly Side[] {
  return face === 'full' ? ['front', 'rear'] : [face];
}

/** Whether items of these faces compete for the same units. */
export function facesShare(a: Face, b: Face): boolean {
  return a === 'full' || b === 'full' || a === b;
}

/** Whether two unit ranges share a unit. */
export function unitsOverlap(
  a: Pick<RackItem, 'uStart' | 'uSize'>,
  b: Pick<RackItem, 'uStart' | 'uSize'>,
): boolean {
  return a.uStart < b.uStart + b.uSize && b.uStart < a.uStart + a.uSize;
}

export type MountProblem = 'size' | 'below' | 'above' | 'overlap';

/**
 * Why an item cannot be mounted there (null: it can): a size outside 1..20, a start below U1, an
 * end above the rack's top unit, or a unit another item of a shared face already holds (the item
 * `exceptId`, the one being moved, does not count).
 */
export function mountProblem(
  item: Pick<RackItem, 'uStart' | 'uSize' | 'face'>,
  rack: Pick<Rack, 'uHeight'>,
  items: readonly Pick<RackItem, 'id' | 'uStart' | 'uSize' | 'face'>[],
  exceptId: string | null = null,
): MountProblem | null {
  if (!Number.isInteger(item.uSize) || item.uSize < 1 || item.uSize > ITEM_U_MAX) {
    return 'size';
  }
  if (!Number.isInteger(item.uStart) || item.uStart < 1) {
    return 'below';
  }
  if (item.uStart + item.uSize - 1 > rack.uHeight) {
    return 'above';
  }
  const clash = items.some(
    (other) =>
      other.id !== exceptId && facesShare(item.face, other.face) && unitsOverlap(item, other),
  );
  return clash ? 'overlap' : null;
}

/** The item moved to start at `uStart` when it fits there, else null. */
export function moveToUnit<T extends RackItem>(
  item: T,
  uStart: number,
  rack: Pick<Rack, 'uHeight'>,
  items: readonly RackItem[],
): T | null {
  const next = { ...item, uStart };
  return mountProblem(next, rack, items, item.id) === null ? next : null;
}

/**
 * The item moved one unit up or down the drawing (ArrowUp / ArrowDown: the keyboard alternative
 * to dragging). "Up" is towards the top of the rack whatever the numbering.
 */
export function nudgeUnit<T extends RackItem>(
  item: T,
  key: string,
  rack: Rack,
  items: readonly RackItem[],
): T | null {
  if (key !== 'ArrowUp' && key !== 'ArrowDown') {
    return null;
  }
  const upward = key === 'ArrowUp';
  const delta = (rack.numbering === 'bottom_up') === upward ? 1 : -1;
  return moveToUnit(item, item.uStart + delta, rack, items);
}

/** Every start unit where a new item of this face and size fits, lowest first. */
export function freeStarts(
  rack: Pick<Rack, 'uHeight'>,
  items: readonly Pick<RackItem, 'id' | 'uStart' | 'uSize' | 'face'>[],
  face: Face,
  uSize: number,
): number[] {
  const out: number[] = [];
  for (let u = 1; u + uSize - 1 <= rack.uHeight; u += 1) {
    if (mountProblem({ uStart: u, uSize, face }, rack, items) === null) {
      out.push(u);
    }
  }
  return out;
}

/** Units in use on each side and free on each side. */
export function occupancy(
  rack: Pick<Rack, 'uHeight'>,
  items: readonly Pick<RackItem, 'uStart' | 'uSize' | 'face'>[],
): {
  readonly front: number;
  readonly rear: number;
  readonly freeFront: number;
  readonly freeRear: number;
} {
  const used: Record<Side, Set<number>> = { front: new Set(), rear: new Set() };
  for (const item of items) {
    for (const side of sidesOf(item.face)) {
      for (let u = item.uStart; u < item.uStart + item.uSize; u += 1) {
        if (u >= 1 && u <= rack.uHeight) used[side].add(u);
      }
    }
  }
  return {
    front: used.front.size,
    rear: used.rear.size,
    freeFront: rack.uHeight - used.front.size,
    freeRear: rack.uHeight - used.rear.size,
  };
}

/** The items drawn in one column, top first. */
export function itemsOfSide<T extends Pick<RackItem, 'face' | 'uStart' | 'uSize'>>(
  items: readonly T[],
  side: Side,
  rack: Pick<Rack, 'uHeight' | 'numbering'>,
): T[] {
  return items
    .filter((item) => sidesOf(item.face).includes(side))
    .sort(
      (a, b) =>
        topRow(a.uStart, a.uSize, rack.uHeight, rack.numbering) -
        topRow(b.uStart, b.uSize, rack.uHeight, rack.numbering),
    );
}

/** How an item is named on the drawing (docs/25 §1, SEC-132). */
export type ItemTitle =
  | { readonly kind: 'entity'; readonly name: Untrusted }
  | { readonly kind: 'label'; readonly name: Untrusted }
  | { readonly kind: 'deleted'; readonly name: Untrusted | null }
  | { readonly kind: 'hidden' }
  | { readonly kind: 'kind'; readonly itemKind: ItemKind };

export function itemTitle(item: RackItem): ItemTitle {
  if (item.hidden) {
    return { kind: 'hidden' };
  }
  if (item.entity !== null) {
    return { kind: 'entity', name: item.entity.name };
  }
  if (item.deleted) {
    return { kind: 'deleted', name: item.label };
  }
  if (item.label !== null && String(item.label) !== '') {
    return { kind: 'label', name: item.label };
  }
  return { kind: 'kind', itemKind: item.kind };
}

/** The state of an item: its entity's, hidden and deleted ones unknown, label items none. */
export function itemHealth(item: RackItem): Health {
  if (item.hidden || item.deleted) {
    return 'unknown';
  }
  return item.entity?.health ?? 'empty';
}
