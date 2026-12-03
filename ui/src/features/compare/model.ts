// SPDX-License-Identifier: Apache-2.0
//
// The period comparison's model (docs/15 §9.16, F-U12, ADR-0010 C-266), pure and without React:
// the comparison range of a preset, the merge of the same statistics list asked for two periods,
// the changes, and the comparison series laid over the base period's time axis.
//
// Base period = the global range. Comparison period = the same time yesterday, the same time last
// week, the hour before the last deploy, or a custom range. The two periods may differ in length
// (the deploy hour, a custom range): counts and time sums of the comparison period are then scaled
// to the base period's length before they are compared (a rate per unit of time, `scale`), rates
// and percentiles compare as they are. The screen says when it scales.
//
// Every name here (services, SQL, hosts, error classes) is collected data (Untrusted): the page
// renders it through SafeText and SafeLink only.
import type { ErrorGroup, ExternalStats, ServiceStats, SqlStats } from '../../api/stats';

export const MINUTE_MS = 60_000;
export const HOUR_MS = 60 * MINUTE_MS;
export const DAY_MS = 24 * HOUR_MS;

/** How far back the last deploy is looked for (events of the 30 days before the base end). */
export const DEPLOY_LOOKBACK_MS = 30 * DAY_MS;

/** Rows of the SQL and external host change lists. */
export const TOP_CHANGES = 10;

/** Groups listed as new or gone. */
export const ERROR_GROUPS_SHOWN = 20;

export type ComparePeriod = '1d' | '7d' | 'deploy' | 'custom';

/** An absolute range [from, to) in epoch ms. */
export interface Period {
  readonly from: number;
  readonly to: number;
}

/**
 * The comparison range of a preset, or null when it cannot be formed (no deploy found, an
 * incomplete or reversed custom range).
 */
export function comparisonRange(
  base: Period,
  period: ComparePeriod,
  options: {
    readonly deployTs: number | null;
    readonly customFrom: number | undefined;
    readonly customTo: number | undefined;
  },
): Period | null {
  switch (period) {
    case '1d':
      return { from: base.from - DAY_MS, to: base.to - DAY_MS };
    case '7d':
      return { from: base.from - 7 * DAY_MS, to: base.to - 7 * DAY_MS };
    case 'deploy':
      return options.deployTs === null
        ? null
        : { from: options.deployTs - HOUR_MS, to: options.deployTs };
    case 'custom':
      return options.customFrom !== undefined &&
        options.customTo !== undefined &&
        options.customFrom < options.customTo
        ? { from: options.customFrom, to: options.customTo }
        : null;
  }
}

/**
 * The factor that brings a count or a time sum of the comparison period to the base period's
 * length (1 for periods of the same length).
 */
export function scaleFactor(base: Period, comparison: Period): number {
  const a = base.to - base.from;
  const b = comparison.to - comparison.from;
  return a > 0 && b > 0 ? a / b : 1;
}

/** Whether the two periods differ in length (more than a second). */
export function differentLengths(base: Period, comparison: Period): boolean {
  return Math.abs(base.to - base.from - (comparison.to - comparison.from)) > 1000;
}

/** The newest deploy at or before `at` among events (any order), or null. */
export function lastDeploy(
  events: readonly { readonly type: string; readonly ts: string }[],
  at: number,
): number | null {
  let best: number | null = null;
  for (const event of events) {
    if (event.type !== 'deploy') {
      continue;
    }
    const ms = Date.parse(event.ts);
    if (Number.isFinite(ms) && ms <= at && (best === null || ms > best)) {
      best = ms;
    }
  }
  return best;
}

/** Relative change (a − b) / b; null when either is missing or b is 0. */
export function relativeChange(a: number | null | undefined, b: number | null | undefined) {
  if (a === null || a === undefined || b === null || b === undefined || b === 0) {
    return null;
  }
  return (a - b) / b;
}

/** Absolute change a − b; null when either is missing. */
export function absoluteChange(a: number | null | undefined, b: number | null | undefined) {
  if (a === null || a === undefined || b === null || b === undefined) {
    return null;
  }
  return a - b;
}

/** One key of a list asked for both periods (null on the side where it did not occur). */
export interface Paired<Row> {
  readonly key: string;
  readonly base: Row | null;
  readonly comparison: Row | null;
}

/** Pairs two lists by key, base order first, then keys only in the comparison period. */
export function pairRows<Row>(
  base: readonly Row[],
  comparison: readonly Row[],
  key: (row: Row) => string,
): Paired<Row>[] {
  const other = new Map<string, Row>();
  for (const row of comparison) {
    if (!other.has(key(row))) {
      other.set(key(row), row);
    }
  }
  const out: Paired<Row>[] = [];
  const seen = new Set<string>();
  for (const row of base) {
    const k = key(row);
    if (seen.has(k)) {
      continue;
    }
    seen.add(k);
    out.push({ key: k, base: row, comparison: other.get(k) ?? null });
  }
  for (const [k, row] of other) {
    if (!seen.has(k)) {
      out.push({ key: k, base: null, comparison: row });
    }
  }
  return out;
}

/** A service in both periods with its changes. */
export interface ServiceChange extends Paired<ServiceStats> {
  /** Relative change of the count, the comparison scaled to the base length. */
  readonly countChange: number | null;
  /** p95 base − p95 comparison (ms). */
  readonly p95Change: number | null;
  /** Error rate base − comparison (ratio points). */
  readonly errorRateChange: number | null;
}

/**
 * The services of both periods, largest p95 change first (absolute); services found in one
 * period only come after, by count.
 */
export function serviceChanges(
  base: readonly ServiceStats[],
  comparison: readonly ServiceStats[],
  scale: number,
): ServiceChange[] {
  const rows = pairRows(base, comparison, (row) => row.service_id).map((pair) => ({
    ...pair,
    countChange: relativeChange(
      pair.base?.count ?? (pair.comparison === null ? null : 0),
      pair.comparison === null ? null : pair.comparison.count * scale,
    ),
    p95Change: absoluteChange(pair.base?.p95_ms, pair.comparison?.p95_ms),
    errorRateChange: absoluteChange(pair.base?.error_rate, pair.comparison?.error_rate),
  }));
  return rows.sort(
    (a, b) =>
      Number(b.p95Change !== null) - Number(a.p95Change !== null) ||
      Math.abs(b.p95Change ?? 0) - Math.abs(a.p95Change ?? 0) ||
      (b.base?.count ?? b.comparison?.count ?? 0) - (a.base?.count ?? a.comparison?.count ?? 0) ||
      a.key.localeCompare(b.key),
  );
}

/** A SQL statement or an external host in both periods with its time change. */
export interface TimeChange<Row> extends Paired<Row> {
  /** Time spent base − comparison scaled to the base length (ms). */
  readonly timeChange: number;
  /** p95 base − comparison (ms). */
  readonly p95Change: number | null;
}

/**
 * The top changes of time spent (sum_ms, the comparison scaled to the base length): the largest
 * absolute change first, at most `limit`. Rows without any change are left out.
 */
export function topTimeChanges<Row extends SqlStats | ExternalStats>(
  base: readonly Row[],
  comparison: readonly Row[],
  key: (row: Row) => string,
  scale: number,
  limit: number = TOP_CHANGES,
): TimeChange<Row>[] {
  return pairRows(base, comparison, key)
    .map((pair) => ({
      ...pair,
      timeChange: (pair.base?.sum_ms ?? 0) - (pair.comparison?.sum_ms ?? 0) * scale,
      p95Change: absoluteChange(pair.base?.p95_ms, pair.comparison?.p95_ms),
    }))
    .filter((row) => row.timeChange !== 0)
    .sort((a, b) => Math.abs(b.timeChange) - Math.abs(a.timeChange) || a.key.localeCompare(b.key))
    .slice(0, limit);
}

/** Error groups that occur in one period only. */
export interface ErrorGroupChanges {
  /** In the base period, not in the comparison period (count order). */
  readonly appeared: readonly ErrorGroup[];
  /** In the comparison period, not in the base period (count order). */
  readonly disappeared: readonly ErrorGroup[];
}

export function errorGroupChanges(
  base: readonly ErrorGroup[],
  comparison: readonly ErrorGroup[],
): ErrorGroupChanges {
  const inBase = new Set(base.map((row) => row.group_id));
  const inComparison = new Set(comparison.map((row) => row.group_id));
  const byCount = (a: ErrorGroup, b: ErrorGroup) =>
    b.count - a.count || a.group_id.localeCompare(b.group_id);
  return {
    appeared: base.filter((row) => !inComparison.has(row.group_id)).sort(byCount),
    disappeared: comparison.filter((row) => !inBase.has(row.group_id)).sort(byCount),
  };
}

/**
 * The comparison series on the base period's time axis: each base bucket takes the comparison
 * value at the same offset from its period's start (the nearest comparison bucket within half a
 * bucket, else null, so the line breaks instead of inventing a value).
 */
export function alignByOffset(
  baseTs: readonly number[],
  baseFrom: number,
  comparisonTs: readonly number[],
  comparisonValues: readonly (number | null)[],
  comparisonFrom: number,
): (number | null)[] {
  const step =
    comparisonTs.length > 1
      ? Math.max(1, (comparisonTs[comparisonTs.length - 1] ?? 0) - (comparisonTs[0] ?? 0)) /
        (comparisonTs.length - 1)
      : MINUTE_MS;
  const out: (number | null)[] = [];
  let j = 0;
  for (const ts of baseTs) {
    const target = comparisonFrom + (ts - baseFrom);
    while (
      j + 1 < comparisonTs.length &&
      Math.abs((comparisonTs[j + 1] ?? 0) - target) <= Math.abs((comparisonTs[j] ?? 0) - target)
    ) {
      j += 1;
    }
    const at = comparisonTs[j];
    out.push(
      at !== undefined && Math.abs(at - target) <= step / 2 ? (comparisonValues[j] ?? null) : null,
    );
  }
  return out;
}

/** The epoch ms of ISO timestamps (invalid ones become NaN and are dropped by the chart). */
export function toEpoch(ts: readonly string[]): number[] {
  return ts.map((value) => Date.parse(value));
}
