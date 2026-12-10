// SPDX-License-Identifier: Apache-2.0
//
// The rack row tool of the floor plan editor (docs/26 4.3 (1), ADR-0011 C-328): from a start cell
// and a direction, `count` racks side by side, each named by the row rule (prefix + row letter or
// number + `digits` digits from `start`: `A01` .. `A10`), facing one way, one or two cells deep,
// with one U height. The preview marks the racks that would leave the room, land on another object
// or take a name already used; "extend row" adds racks after the last one of a selected row,
// continuing its numbers.
import type { DraftRack, NewRack, RoomDraft } from './draft';
import { problemAt, rackNames } from './draft';
import { overlaps, type Facing, type PlaceProblem } from './floor';
import { nameProblem, rackName, splitName, type NameProblem } from './naming';

/** Most racks one row makes (a room is at most 60 cells wide). */
export const ROW_COUNT_MAX = 60;

export interface RowSpec {
  readonly prefix: string;
  /** The row's letter or number (`A`, `3`); may be empty. */
  readonly row: string;
  readonly digits: number;
  /** The number of the first rack. */
  readonly start: number;
  readonly count: number;
  readonly x: number;
  readonly y: number;
  /** Racks side by side along x (horizontal) or along y (vertical). */
  readonly direction: 'horizontal' | 'vertical';
  readonly facing: Facing;
  /** Cells from front to back: 1 or 2. */
  readonly depth: 1 | 2;
  readonly uHeight: number;
}

/** The racks of a row, in order. */
export function rowRacks(spec: RowSpec): NewRack[] {
  const count = Math.max(0, Math.min(ROW_COUNT_MAX, Math.floor(spec.count)));
  return Array.from({ length: count }, (_, i): NewRack => {
    const horizontal = spec.direction === 'horizontal';
    return {
      kind: 'rack',
      name: rackName(spec.prefix, spec.row, spec.digits, spec.start + i),
      x: horizontal ? spec.x + i : spec.x,
      y: horizontal ? spec.y : spec.y + i,
      w: horizontal ? 1 : spec.depth,
      h: horizontal ? spec.depth : 1,
      facing: spec.facing,
      uHeight: spec.uHeight,
    };
  });
}

/**
 * The facing that suits a direction: a horizontal row faces south (its fronts along the long side),
 * a vertical row east, unless the caller picks one.
 */
export function defaultFacing(direction: RowSpec['direction']): Facing {
  return direction === 'horizontal' ? 'S' : 'E';
}

export type RowProblem = PlaceProblem | NameProblem;

/** The problem of each rack of the row (null: fine), against the draft and the row itself. */
export function rowProblems(racks: readonly NewRack[], draft: RoomDraft): (RowProblem | null)[] {
  const names = rackNames(draft);
  return racks.map((rack, i) => {
    const place = problemAt(rack, draft);
    if (place !== null) return place;
    if (racks.some((other, j) => j < i && overlaps(rack, other))) return 'overlap';
    const earlier = racks.slice(0, i).map((r) => r.name);
    return nameProblem(rack.name, [...names, ...earlier]);
  });
}

/** A row as a line from a start cell to an end cell (the pointer or keyboard drag of the tool). */
export function rowFromLine(
  from: { readonly x: number; readonly y: number },
  to: { readonly x: number; readonly y: number },
): Pick<RowSpec, 'x' | 'y' | 'direction' | 'count'> {
  const dx = to.x - from.x;
  const dy = to.y - from.y;
  if (Math.abs(dy) > Math.abs(dx)) {
    return { x: from.x, y: Math.min(from.y, to.y), direction: 'vertical', count: Math.abs(dy) + 1 };
  }
  return { x: Math.min(from.x, to.x), y: from.y, direction: 'horizontal', count: Math.abs(dx) + 1 };
}

/**
 * `count` more racks after the last of a row (the selected racks, all in one line): same
 * direction, size, facing and U height, names continuing the last rack's number. Null when the
 * selection is not a row (fewer than one rack, or racks not in one line).
 */
export function extendRow(row: readonly DraftRack[], count: number): NewRack[] | null {
  if (row.length === 0) return null;
  const sorted = [...row].sort((a, b) => a.x - b.x || a.y - b.y);
  const first = sorted[0];
  const last = sorted[sorted.length - 1];
  if (first === undefined || last === undefined) return null;
  const horizontal =
    sorted.length === 1 ? first.w <= first.h : sorted.every((r) => r.y === first.y);
  const vertical = sorted.every((r) => r.x === first.x);
  if (sorted.length > 1 && !horizontal && !vertical) return null;
  const split = splitName(last.name);
  const stem = split.number === null ? `${last.name}-` : split.stem;
  const digits = split.number === null ? 1 : split.digits;
  const from = split.number ?? 1;
  return Array.from({ length: Math.max(0, Math.min(ROW_COUNT_MAX, count)) }, (_, i): NewRack => ({
    kind: 'rack',
    name: rackName(stem, '', digits, from + i + 1),
    x: horizontal ? last.x + last.w * (i + 1) : last.x,
    y: horizontal ? last.y : last.y + last.h * (i + 1),
    w: last.w,
    h: last.h,
    facing: last.facing,
    uHeight: last.uHeight,
    numbering: last.numbering,
  }));
}
