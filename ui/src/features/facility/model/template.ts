// SPDX-License-Identifier: Apache-2.0
//
// The room template of the floor plan editor (docs/26 4.3 (2), ADR-0011 C-328): rows × racks per
// row in one go, with the aisles between them and the cooling units and UPS along the walls.
// Aisle modes:
// - hotCold: the rows face each other in pairs across a cold aisle and turn their backs to each
//   other across a hot aisle (row A faces south, row B north, row C south, ...); the outer sides
//   are hot aisles, so R rows have R + 1 aisles.
// - same: every row faces south with an aisle in front of it.
// - none: rows only, a gap between them.
// Cooling units stand along the west wall and UPS along the east wall (each 1 × 2 cells), the door
// at the bottom of the east wall. The layout starts at the top-left cell; the room grows to fit
// (never beyond 60 × 40). Racks are named by the row rule with row letters A, B, C, ...
import type { NewItem } from './draft';
import { ROOM_COLS_MAX, ROOM_COLS_MIN, ROOM_ROWS_MAX, ROOM_ROWS_MIN, type Facing } from './floor';
import { rackName, rowLabel } from './naming';

export const TEMPLATE_ROWS_MAX = 20;
export const TEMPLATE_PER_ROW_MAX = ROOM_COLS_MAX - 2;
export const TEMPLATE_UNITS_MAX = 20;

export type AisleMode = 'hotCold' | 'same' | 'none';

export interface TemplateSpec {
  readonly rackRows: number;
  readonly racksPerRow: number;
  readonly depth: 1 | 2;
  readonly aisle: AisleMode;
  readonly aisleWidth: 1 | 2;
  readonly cooling: number;
  readonly ups: number;
  readonly door: boolean;
  readonly prefix: string;
  readonly digits: number;
  readonly uHeight: number;
  /** Labels of the aisles it draws, in the operator's language. */
  readonly labels: { readonly cold: string; readonly hot: string; readonly aisle: string };
}

export interface TemplateLayout {
  readonly cols: number;
  readonly rows: number;
  readonly items: readonly NewItem[];
}

export type TemplateProblem = 'tooLarge' | 'invalid';

function margins(spec: TemplateSpec): { left: number; right: number } {
  return { left: spec.cooling > 0 ? 2 : 1, right: spec.ups > 0 || spec.door ? 2 : 1 };
}

/** The facing of rack row `index` in an aisle mode. */
export function rowFacing(aisle: AisleMode, index: number): Facing {
  return aisle === 'hotCold' && index % 2 === 1 ? 'N' : 'S';
}

/** The smallest room the template fits in. */
export function templateSize(spec: TemplateSpec): { readonly cols: number; readonly rows: number } {
  const { left, right } = margins(spec);
  const r = spec.rackRows;
  const aw = spec.aisleWidth;
  const racksHigh =
    spec.aisle === 'hotCold'
      ? r * spec.depth + (r + 1) * aw
      : spec.aisle === 'same'
        ? 1 + r * (spec.depth + aw)
        : 2 + r * spec.depth + (r - 1) * aw;
  const wallHigh = Math.max(spec.cooling * 2, spec.ups * 2 + (spec.door ? 1 : 0));
  return {
    cols: Math.max(ROOM_COLS_MIN, left + spec.racksPerRow + right),
    rows: Math.max(ROOM_ROWS_MIN, racksHigh, wallHigh),
  };
}

function valid(spec: TemplateSpec): boolean {
  const int = (n: number, min: number, max: number) => Number.isInteger(n) && n >= min && n <= max;
  return (
    int(spec.rackRows, 1, TEMPLATE_ROWS_MAX) &&
    int(spec.racksPerRow, 1, TEMPLATE_PER_ROW_MAX) &&
    int(spec.cooling, 0, TEMPLATE_UNITS_MAX) &&
    int(spec.ups, 0, TEMPLATE_UNITS_MAX) &&
    int(spec.digits, 1, 4) &&
    int(spec.uHeight, 1, 60)
  );
}

/**
 * The room size and objects of a template in a room of at least `minimum` cells (the room grows
 * to fit the template, never shrinks). Problems: a spec out of range, a room over 60 × 40.
 */
export function templateLayout(
  spec: TemplateSpec,
  minimum: { readonly cols: number; readonly rows: number } = { cols: 0, rows: 0 },
): TemplateLayout | TemplateProblem {
  if (!valid(spec)) return 'invalid';
  const size = templateSize(spec);
  const cols = Math.max(size.cols, Math.min(minimum.cols, ROOM_COLS_MAX));
  const rows = Math.max(size.rows, Math.min(minimum.rows, ROOM_ROWS_MAX));
  if (cols > ROOM_COLS_MAX || rows > ROOM_ROWS_MAX) return 'tooLarge';
  const { left } = margins(spec);
  const aw = spec.aisleWidth;
  const items: NewItem[] = [];
  const aisle = (y: number, label: string) => {
    items.push({
      kind: 'structure',
      structure: 'aisle',
      label,
      x: left,
      y,
      w: spec.racksPerRow,
      h: aw,
    });
  };
  const racks = (index: number, y: number) => {
    for (let i = 0; i < spec.racksPerRow; i += 1) {
      items.push({
        kind: 'rack',
        name: rackName(spec.prefix, rowLabel(index), spec.digits, i + 1),
        x: left + i,
        y,
        w: 1,
        h: spec.depth,
        facing: rowFacing(spec.aisle, index),
        uHeight: spec.uHeight,
      });
    }
  };
  let y = 0;
  if (spec.aisle === 'hotCold') {
    aisle(y, spec.labels.hot);
    y += aw;
    for (let r = 0; r < spec.rackRows; r += 1) {
      racks(r, y);
      y += spec.depth;
      // After a south-facing (even) row its fronts meet the next row's fronts: a cold aisle;
      // after a north-facing (odd) row the backs meet: a hot aisle.
      aisle(y, r % 2 === 0 ? spec.labels.cold : spec.labels.hot);
      y += aw;
    }
  } else {
    y = 1;
    for (let r = 0; r < spec.rackRows; r += 1) {
      racks(r, y);
      y += spec.depth;
      if (spec.aisle === 'same') {
        aisle(y, spec.labels.aisle);
        y += aw;
      } else {
        y += aw;
      }
    }
  }
  for (let i = 0; i < spec.cooling; i += 1) {
    items.push({ kind: 'structure', structure: 'cooling', x: 0, y: i * 2, w: 1, h: 2 });
  }
  for (let i = 0; i < spec.ups; i += 1) {
    items.push({ kind: 'structure', structure: 'ups', x: cols - 1, y: i * 2, w: 1, h: 2 });
  }
  if (spec.door) {
    items.push({ kind: 'structure', structure: 'door', x: cols - 1, y: rows - 1, w: 1, h: 1 });
  }
  return { cols, rows, items };
}
