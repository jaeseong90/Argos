// SPDX-License-Identifier: Apache-2.0
//
// The facility API's answers mapped onto the drawings' own types (docs/25 §3, ADR-0011 C-322): a
// room's racks and structures on the floor grid, a rack's mounted items with the key figures of
// their entities (the figures the server set for the entity's kind, docs/25 §3.2), and the state
// words. Unknown values become unknown; missing numbers stay null (never 0).
import type {
  FacilityMetrics,
  FacilityRack,
  FacilityRackItem,
  FacilityRoom,
} from '../../../api/facility';
import { untrusted } from '../../../api/untrusted';

import {
  FACINGS,
  STRUCTURE_KINDS,
  healthOf,
  type Facing,
  type FloorItem,
  type Room,
  type StructureKind,
} from './floor';
import {
  ENTITY_KINDS,
  FACES,
  ITEM_KINDS,
  type EntityKind,
  type Face,
  type ItemFigure,
  type ItemKind,
  type Rack,
  type RackItem,
} from './rack';

function oneOf<T extends string>(values: readonly T[], value: string, fallback: T): T {
  return (values as readonly string[]).includes(value) ? (value as T) : fallback;
}

export function facingOf(value: string): Facing {
  return oneOf(FACINGS, value, 'S');
}

/** A room's grid and its racks and structures. */
export function toFloor(room: FacilityRoom): { readonly room: Room; readonly items: FloorItem[] } {
  const items: FloorItem[] = [
    ...room.racks.map((r): FloorItem => ({
      kind: 'rack',
      id: r.id,
      name: r.name,
      x: r.x,
      y: r.y,
      w: r.w,
      h: r.h,
      facing: facingOf(r.facing),
      health: healthOf(r.status),
      down: r.counts.down,
      warning: r.counts.warning,
      version: r.version,
    })),
    ...room.structures.map((s): FloorItem => ({
      kind: 'structure',
      id: s.id,
      structure: oneOf<StructureKind>(STRUCTURE_KINDS, s.kind, 'other'),
      label: s.label ?? untrusted(''),
      x: s.x,
      y: s.y,
      w: s.w,
      h: s.h,
      version: s.version,
    })),
  ];
  return { room: { cols: room.grid_cols, rows: room.grid_rows }, items };
}

/** The key figures of a mounted entity, in the order the rack face shows them. */
export function toFigures(
  kind: EntityKind,
  metrics: FacilityMetrics | null | undefined,
): ItemFigure[] {
  if (metrics === null || metrics === undefined) return [];
  const n = (v: number | null | undefined): number | null =>
    v === null || v === undefined || !Number.isFinite(v) ? null : v;
  switch (kind) {
    case 'network_device':
      return [
        { key: 'cpu', value: n(metrics.cpu_percent), unit: 'percent' },
        { key: 'memory', value: n(metrics.memory_percent), unit: 'percent' },
        { key: 'temperature', value: n(metrics.temperature_max_c), unit: 'celsius' },
        {
          key: 'interfaces',
          value: n(metrics.interfaces_up),
          unit: 'ratio',
          total: n(metrics.interfaces_total),
        },
        { key: 'alerts', value: n(metrics.open_alerts), unit: 'count' },
      ];
    case 'host':
      return [
        { key: 'cpu', value: n(metrics.cpu_percent), unit: 'percent' },
        { key: 'memory', value: n(metrics.memory_percent), unit: 'percent' },
        { key: 'disk', value: n(metrics.disk_max_percent), unit: 'percent' },
        { key: 'instances', value: n(metrics.instances), unit: 'count' },
      ];
    case 'database':
      return [
        {
          key: 'collection',
          value: null,
          unit: 'word',
          text: metrics.collection_status ?? null,
        },
        { key: 'load', value: n(metrics.active_sessions), unit: 'count' },
        { key: 'blocked', value: n(metrics.blocked_sessions), unit: 'count' },
      ];
  }
}

/** One mounted item. */
export function toRackItem(item: FacilityRackItem): RackItem {
  const entity = item.entity ?? null;
  const entityKind =
    entity === null ? null : oneOf<EntityKind>(ENTITY_KINDS, entity.kind, 'network_device');
  return {
    id: item.id,
    uStart: item.u_start,
    uSize: item.u_size,
    face: oneOf<Face>(FACES, item.face, 'front'),
    kind: oneOf<ItemKind>(ITEM_KINDS, item.kind, 'other'),
    label: item.label ?? null,
    entity:
      entity === null || entityKind === null || item.target !== 'entity'
        ? null
        : {
            id: entity.id,
            kind: entityKind,
            name: entity.name,
            health: healthOf(item.status ?? null),
            figures: toFigures(entityKind, item.metrics),
          },
    hidden: item.target === 'hidden',
    deleted: item.target === 'deleted',
    notes: item.notes ?? null,
    version: item.version,
  };
}

/** A rack and its mounted items. */
export function toRack(rack: FacilityRack): { readonly rack: Rack; readonly items: RackItem[] } {
  return {
    rack: {
      id: rack.id,
      name: rack.name,
      uHeight: rack.u_height,
      numbering: rack.numbering === 'top_down' ? 'top_down' : 'bottom_up',
    },
    items: rack.items.map(toRackItem),
  };
}
