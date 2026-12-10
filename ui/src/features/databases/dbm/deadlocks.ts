// SPDX-License-Identifier: Apache-2.0
//
// The deadlock counter of a database (docs/21 §3.4, docs/26 §2.2, ADR-0011 C-326): the metric
// every engine reports and its buckets with at least one deadlock, shared by the sessions tab's
// history and the events tab without their charts.

/** The engine counter of deadlocks (docs/21 §3.4, every engine). */
export const DEADLOCK_METRIC = 'db_deadlocks';

/** One bucket of the deadlock counter with at least one deadlock. */
export interface DeadlockBucket {
  readonly ts: number;
  readonly count: number;
}

/** The buckets of a counter series that counted deadlocks, newest first. */
export function deadlockBuckets(
  ts: readonly number[],
  values: readonly (number | null)[],
): DeadlockBucket[] {
  const out: DeadlockBucket[] = [];
  ts.forEach((t, i) => {
    const v = values[i];
    if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
      out.push({ ts: t, count: Math.round(v) });
    }
  });
  return out.sort((a, b) => b.ts - a.ts);
}
