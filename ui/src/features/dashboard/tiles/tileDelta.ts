// SPDX-License-Identifier: Apache-2.0
//
// The delta text of a dashboard summary tile (ADR-0010 C-211 (3)): without a comparison value (the
// server sends null when the comparison period has no value or a 0 value, docs/14 dashboard_get)
// the tile says "No comparison data" instead of a percent; a change of ten times or more reads as
// a multiple ("×12", utils/format formatRelativeChange: a percent against a basis near 0 is
// noise, not information) and a drop below −999 % (signed values only) as "<−999%"; for both the
// two raw values go to the tooltip. The comparison value of a relative change is recovered from
// the current value and the change: previous = current / (1 + change).
// Round 4 (docs/15 §13.1 "비율의 차이는 %p"): the error rate's change is a difference of two
// ratios and reads in percentage points ("−0.02pp", not "−0.02%", which looked relative), and a
// change too small to matter (below 1 % relative, below 0.1 pp) keeps its arrow and sign but not
// the good/bad colour: "+0.7%" in red and "−0.02%" in green said more than the data does.
import type { GoodDirection } from '../../../components/DeltaValue';
import {
  CHANGE_MULTIPLE_FROM,
  formatRelativeChange,
  formatSignedPoints,
  formatValue,
  roundPointsChange,
  type ValueUnit,
} from '../../../utils/format';

/** The largest relative change shown as a number: 9.99 = +999 %. */
export const TILE_DELTA_LIMIT = 9.99;

const MINUS = '−';

/** What a tile shows for its delta. */
export type TileDeltaDisplay =
  | { readonly kind: 'none' }
  | {
      readonly kind: 'value';
      /** The formatted change (relative: signed percent, a multiple or clamped). */
      readonly text: string | null;
      /** The change is shown as a multiple ("×12") or clamped ("<−999%"): raw values in the tooltip. */
      readonly clamped: boolean;
      /** The comparison period's value (relative mode), null when it cannot be recovered. */
      readonly previous: number | null;
    };

/**
 * The display of a relative change `ratio` (0.12 = +12 %) against a current value. Null, NaN or
 * infinite changes are "none" (no comparison data).
 */
export function relativeTileDelta(
  ratio: number | null | undefined,
  current: number | null | undefined,
  locale: string,
): TileDeltaDisplay {
  if (ratio === null || ratio === undefined || !Number.isFinite(ratio)) {
    return { kind: 'none' };
  }
  const previous =
    current === null || current === undefined || !Number.isFinite(current) || 1 + ratio === 0
      ? null
      : current / (1 + ratio);
  if (1 + ratio >= CHANGE_MULTIPLE_FROM) {
    return { kind: 'value', text: formatRelativeChange(ratio, locale), clamped: true, previous };
  }
  if (ratio < -TILE_DELTA_LIMIT) {
    return { kind: 'value', text: `<${MINUS}999%`, clamped: true, previous };
  }
  return { kind: 'value', text: formatRelativeChange(ratio, locale), clamped: false, previous };
}

/**
 * A raw tile value for the tooltip of a clamped change: as the tile formats it, except that a
 * rate or a duration below 1 keeps 3 significant digits (the comparison value of a clamped change
 * is near 0 by definition, and "0/s" would hide it).
 */
export function formatTileRaw(value: number, unit: ValueUnit, locale: string): string {
  if (value !== 0 && Math.abs(value) < 1 && (unit === 'rate' || unit === 'ms')) {
    const text = new Intl.NumberFormat(locale, { maximumSignificantDigits: 3 }).format(value);
    return unit === 'rate' ? `${text}/s` : `${text}ms`;
  }
  return formatValue(value, unit, locale);
}

/** Below this relative change (1 %) a tile's change is neutral (no good or bad colour). */
export const TILE_NEUTRAL_RELATIVE = 0.01;

/** Below this difference of two ratios (0.1 percentage points) an error-rate change is neutral. */
export const TILE_NEUTRAL_POINTS = 0.001;

/**
 * The direction that colours a tile's change: the metric's own, or neutral when the change is too
 * small to matter (relative below 1 %, a ratio difference below 0.1 pp). The arrow and the sign
 * stay; a change that rounds to zero is neutral anyway (DeltaValue).
 */
export function tileGoodWhen(
  change: number | null | undefined,
  mode: 'relative' | 'absolute',
  goodWhen: GoodDirection,
): GoodDirection {
  if (change === null || change === undefined || !Number.isFinite(change)) {
    return goodWhen;
  }
  const limit = mode === 'relative' ? TILE_NEUTRAL_RELATIVE : TILE_NEUTRAL_POINTS;
  return Math.abs(change) < limit ? 'neutral' : goodWhen;
}

/**
 * A difference of two ratios in percentage points: the value rounded to the shown 0.01 pp (so a
 * change shown as "0" is neutral) and its signed number without the unit ("+0.14", "−0.02").
 */
export function pointsTileDelta(
  difference: number,
  locale: string,
): { readonly value: number; readonly number: string } {
  return { value: roundPointsChange(difference), number: formatSignedPoints(difference, locale) };
}
