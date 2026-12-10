// SPDX-License-Identifier: Apache-2.0
//
// The arithmetic of the analysis screen (docs/26 §2.1.5, ADR-0011 C-326): the base period of a
// comparison (the same time last week by default, yesterday, or from a chosen start with the same
// length), the range read (at most 7 days for a comparison, 1 day for the day summary), the hourly
// stack of one database's load, a change in words and the direction a ratio moved.
import type { DbmRange } from '../../../api/dbm';
import type { DbmDayDatabase } from '../../../api/dbmAnalysis';
import { WAIT_GROUPS, type WaitGroupKey } from '../dbm/waitGroups';

const HOUR = 3_600_000;
const DAY = 24 * HOUR;

/** The longest comparison period (docs/26 §2.1.5). */
export const COMPARE_MAX = 7 * DAY;

export type BaseChoice = 'week' | 'day' | 'custom';

/** The base range of a comparison of `range` (null: a custom start that is not set). */
export function baseRangeOf(
  range: DbmRange,
  base: BaseChoice,
  at: number | undefined,
): DbmRange | null {
  const length = range.to - range.from;
  switch (base) {
    case 'week':
      return { from: range.from - 7 * DAY, to: range.to - 7 * DAY };
    case 'day':
      return { from: range.from - DAY, to: range.to - DAY };
    case 'custom':
      return at === undefined ? null : { from: at, to: at + length };
  }
}

/** The newest part of a range no longer than `max`. */
export function newestOf(range: DbmRange, max: number): DbmRange {
  return range.to - range.from > max ? { from: range.to - max, to: range.to } : range;
}

/** One hour of one database: the wait groups' average active sessions (null: no snapshot). */
export interface HourStack {
  readonly hour: number;
  readonly total: number | null;
  readonly parts: readonly { readonly group: WaitGroupKey; readonly value: number }[];
  readonly blocked: number | null;
}

/** The hourly stacks of one database's day (wait groups in the screen's order, zeros dropped). */
export function hourStacks(series: DbmDayDatabase, hours: readonly number[]): HourStack[] {
  return hours.map((hour, i) => {
    let any = false;
    let total = 0;
    const parts: { group: WaitGroupKey; value: number }[] = [];
    for (const group of WAIT_GROUPS) {
      const value = series.load[group]?.[i] ?? null;
      if (value !== null) {
        any = true;
        total += value;
        if (value > 0) {
          parts.push({ group, value });
        }
      }
    }
    const blocked = series.blocked[i] ?? null;
    return { hour, total: any ? total : null, parts, blocked };
  });
}

/** The highest hourly total of the series (0 when none). */
export function maxHourTotal(stacks: readonly (readonly HourStack[])[]): number {
  let max = 0;
  for (const s of stacks) {
    for (const h of s) {
      if (h.total !== null && h.total > max) {
        max = h.total;
      }
    }
  }
  return max;
}

/** Whether a ratio (current / base) is a slowdown or growth worth marking (≥ 1.2 or ≤ 1/1.2). */
export function direction(ratio: number | null | undefined): 'up' | 'down' | 'flat' | null {
  if (ratio === null || ratio === undefined || !Number.isFinite(ratio)) {
    return null;
  }
  if (ratio >= 1.2) {
    return 'up';
  }
  if (ratio <= 1 / 1.2) {
    return 'down';
  }
  return 'flat';
}

/** A ratio as a signed percent change (`+35%`, `-20%`), or null. */
export function percentChange(ratio: number | null | undefined): number | null {
  if (ratio === null || ratio === undefined || !Number.isFinite(ratio)) {
    return null;
  }
  return (ratio - 1) * 100;
}

/** The sum of a wait group map (null when there is no map). */
export function loadTotal(
  load: Readonly<Record<string, number>> | null | undefined,
): number | null {
  if (load === null || load === undefined) {
    return null;
  }
  return Object.values(load).reduce((sum, v) => sum + v, 0);
}
