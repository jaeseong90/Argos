// SPDX-License-Identifier: Apache-2.0
//
// The previous-period comparison of the database screens (docs/26 §2.2 overview and §2.3 query
// detail, ADR-0011 C-326): the same time of yesterday or of last week drawn over the current
// range. The earlier range is read as it is, then each of its points is moved forward by the
// offset and matched to the current bucket it falls in (half a step either side), so a range that
// starts at another second of the minute still lines up; a current bucket without an earlier point
// stays empty (a gap, never a zero).
import type { DbmRange } from '../../../api/dbm';

/** The comparisons offered: none, the same time yesterday, the same time last week. */
export const COMPARE_PERIODS = ['none', 'day', 'week'] as const;
export type ComparePeriod = (typeof COMPARE_PERIODS)[number];

const DAY_MS = 86_400_000;

/** How far back each comparison reads. */
export const COMPARE_OFFSET_MS: Readonly<Record<Exclude<ComparePeriod, 'none'>, number>> = {
  day: DAY_MS,
  week: 7 * DAY_MS,
};

/** The earlier range of a comparison (null: no comparison). */
export function previousRange(range: DbmRange, period: ComparePeriod): DbmRange | null {
  if (period === 'none') {
    return null;
  }
  const offset = COMPARE_OFFSET_MS[period];
  return { from: range.from - offset, to: range.to - offset };
}

/**
 * The earlier values moved forward by `offsetMs` onto the current buckets `ts`: each current
 * bucket takes the earlier point nearest to it within half a step, else null.
 */
export function alignPrevious(
  ts: readonly number[],
  previousTs: readonly number[],
  previousValues: readonly (number | null | undefined)[],
  offsetMs: number,
): (number | null)[] {
  if (ts.length === 0) {
    return [];
  }
  const stepOf = (xs: readonly number[]): number | null =>
    xs.length > 1 ? Math.max(1, ((xs[xs.length - 1] ?? 0) - (xs[0] ?? 0)) / (xs.length - 1)) : null;
  const tolerance = (stepOf(ts) ?? stepOf(previousTs) ?? 60_000) / 2;
  const shifted = previousTs.map((t) => t + offsetMs);
  const out: (number | null)[] = [];
  let j = 0;
  for (const t of ts) {
    while (j < shifted.length && (shifted[j] ?? Number.POSITIVE_INFINITY) < t - tolerance) {
      j++;
    }
    let best: number | null = null;
    let bestDistance = Number.POSITIVE_INFINITY;
    for (let k = j; k < shifted.length; k++) {
      const at = shifted[k] ?? Number.POSITIVE_INFINITY;
      if (at > t + tolerance) {
        break;
      }
      const v = previousValues[k];
      const distance = Math.abs(at - t);
      if (v !== null && v !== undefined && Number.isFinite(v) && distance < bestDistance) {
        best = v;
        bestDistance = distance;
      }
    }
    out.push(best);
  }
  return out;
}

/** The sum of stacked series per bucket (null when every part is missing). */
export function totalOf(
  length: number,
  parts: readonly (readonly (number | null | undefined)[])[],
): (number | null)[] {
  const out: (number | null)[] = [];
  for (let i = 0; i < length; i++) {
    let sum: number | null = null;
    for (const part of parts) {
      const v = part[i];
      if (v !== null && v !== undefined && Number.isFinite(v)) {
        sum = (sum ?? 0) + v;
      }
    }
    out.push(sum);
  }
  return out;
}
