// SPDX-License-Identifier: Apache-2.0
//
// The figures of the one-line headline above a statistics list (ADR-0010 C-271, review P3 #1),
// computed only from the rows the screen received (the server's Top N with compare_prev): the
// total count and its change against the previous range of the same length, the overall error
// rate and its change in ratio points, the row that took most of the time and its share, and the
// largest p95 rise among the rows that matter (at least MIN_RISE_SHARE of the time).
//
// The previous range is recovered row by row from the server's changes: previous count =
// count / (1 + delta.count); a row without a count change but with comparison data elsewhere is
// new (previous count 0). Previous errors = (error rate − delta.error_rate) × previous count. When
// no row carries a change, there is no comparison (the changes are null).

export interface HeadlineDelta {
  readonly count?: number | null;
  readonly error_rate?: number | null;
  readonly p95_ms?: number | null;
}

export interface HeadlineRow {
  readonly count: number;
  readonly errors: number;
  readonly sum_ms: number;
  readonly p95_ms?: number | null;
  readonly delta?: HeadlineDelta | null;
}

export interface ListSummary {
  readonly count: number;
  readonly errors: number;
  /** errors / count; null without requests. */
  readonly errorRate: number | null;
  readonly sumMs: number;
  /** Relative change of the total count; null without comparison data. */
  readonly countChange: number | null;
  /** The total count of the previous range (recovered from the rows); null without comparison. */
  readonly previousCount: number | null;
  /** Change of the overall error rate in ratio points; null without comparison data. */
  readonly errorRateChange: number | null;
  /** The row with the largest total time and its share of the listed total. */
  readonly top: { readonly index: number; readonly share: number } | null;
  /** The largest p95 rise (≥ MIN_RISE) among rows with ≥ MIN_RISE_SHARE of the time. */
  readonly rise: { readonly index: number; readonly change: number } | null;
}

/** A p95 rise worth a headline: +10 % or more. */
export const MIN_RISE = 0.1;
/** Rows that matter for the p95 rise: at least 5 % of the listed time. */
export const MIN_RISE_SHARE = 0.05;
/** An error rate change below 0.1 percentage points reads as stable. */
export const STABLE_POINTS = 0.001;
/** A count change below 5 % reads as stable. */
export const STABLE_RELATIVE = 0.05;

/**
 * Whether an error rate change (ratio points) is a rise that shows: at least STABLE_POINTS after
 * rounding to the shown precision (two decimals of a percentage point). A key figure is coloured
 * only then; "+0.08pp" next to a red figure read as an alarm on an invisible change.
 */
export function errorRateRose(change: number | null | undefined): boolean {
  if (typeof change !== 'number' || !Number.isFinite(change)) {
    return false;
  }
  return Math.round(change * 10_000) >= Math.round(STABLE_POINTS * 10_000);
}

function finite(value: number | null | undefined): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

/** The headline figures of `rows` (see the file comment). */
export function summarizeList(rows: readonly HeadlineRow[]): ListSummary {
  let count = 0;
  let errors = 0;
  let sumMs = 0;
  let compared = false;
  for (const row of rows) {
    count += row.count;
    errors += row.errors;
    sumMs += row.sum_ms;
    if (finite(row.delta?.count) !== null) {
      compared = true;
    }
  }
  let countChange: number | null = null;
  let errorRateChange: number | null = null;
  let previousTotal: number | null = null;
  if (compared) {
    let previousCount = 0;
    let previousErrors = 0;
    let errorsKnown = true;
    for (const row of rows) {
      const change = finite(row.delta?.count);
      const previous = change === null || change <= -1 ? 0 : row.count / (1 + change);
      previousCount += previous;
      if (previous > 0) {
        const rateChange = finite(row.delta?.error_rate);
        if (rateChange === null) {
          errorsKnown = false;
        } else {
          const rate = row.count > 0 ? row.errors / row.count : 0;
          previousErrors += Math.max(0, rate - rateChange) * previous;
        }
      }
    }
    if (previousCount > 0) {
      previousTotal = previousCount;
      countChange = count / previousCount - 1;
      if (errorsKnown && count > 0) {
        errorRateChange = errors / count - previousErrors / previousCount;
      }
    }
  }
  let top: ListSummary['top'] = null;
  if (sumMs > 0) {
    rows.forEach((row, index) => {
      if (top === null || row.sum_ms > (rows[top.index]?.sum_ms ?? 0)) {
        top = { index, share: row.sum_ms / sumMs };
      }
    });
  }
  let rise: ListSummary['rise'] = null;
  if (sumMs > 0) {
    rows.forEach((row, index) => {
      const change = finite(row.delta?.p95_ms);
      if (change === null || change < MIN_RISE || row.sum_ms / sumMs < MIN_RISE_SHARE) {
        return;
      }
      if (rise === null || change > rise.change) {
        rise = { index, change };
      }
    });
  }
  return {
    count,
    errors,
    errorRate: count > 0 ? errors / count : null,
    sumMs,
    countChange,
    previousCount: previousTotal === null ? null : Math.round(previousTotal),
    errorRateChange,
    top,
    rise,
  };
}

/** The headline unit of a range length: whole minutes, hours or days. */
export function rangeSpan(ms: number): {
  readonly unit: 'minutes' | 'hours' | 'days';
  readonly count: number;
} {
  const minutes = Math.max(1, Math.round(ms / 60_000));
  if (minutes % 1440 === 0) {
    return { unit: 'days', count: minutes / 1440 };
  }
  if (minutes % 60 === 0) {
    return { unit: 'hours', count: minutes / 60 };
  }
  return { unit: 'minutes', count: minutes };
}
