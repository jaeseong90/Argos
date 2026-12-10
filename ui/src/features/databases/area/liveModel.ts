// SPDX-License-Identifier: Apache-2.0
//
// Pure parts of the live sessions screen (docs/26 §0.5, §2.1.2, ADR-0011 C-326): the elapsed
// buckets follow the APM active screen's thresholds (the viewer's stored choice first, else the
// operator default the server sends, else 1/3/8 s), a statement running 30 s or more is
// highlighted, a database whose newest snapshot is more than 60 s before the time asked for has
// no snapshot, and the gap of an older snapshot is shown per database.
import type { DbmLiveDatabase } from '../../../api/dbmFleet';
import { readStoredThresholds } from '../../active/thresholdPreference';

/** How old a snapshot may be before the database shows "no snapshot" (docs/26 §0.5). */
export const LIVE_SNAPSHOT_MAX_GAP_S = 60;

/** A gap the screen names next to the database (one snapshot interval and a half). */
export const LIVE_SNAPSHOT_STALE_S = 15;

/** Statements running this long are highlighted (docs/26 §0.5). */
export const LONG_RUNNING_S = 30;

/** The refresh of the live read. */
export const LIVE_REFRESH_MS = 10_000;

/** The viewer's stored thresholds in milliseconds for the API, or null (the server default). */
export function viewerThresholdsMs(): number[] | null {
  const stored = readStoredThresholds();
  return stored === null ? null : stored.map((s) => Math.round(s * 1000));
}

/** The four bucket bounds in seconds of the answer's thresholds (ms). */
export function bucketBounds(thresholdsMs: readonly number[]): readonly [number, number, number] {
  const [a = 1000, b = 3000, c = 8000] = thresholdsMs;
  return [a / 1000, b / 1000, c / 1000];
}

/** The state of a database's snapshot: none, current or late (with the gap). */
export function snapshotState(db: DbmLiveDatabase): 'none' | 'current' | 'late' {
  if (db.snapshot_at === null || db.gap_seconds === null) {
    return 'none';
  }
  if (db.gap_seconds > LIVE_SNAPSHOT_MAX_GAP_S) {
    return 'none';
  }
  return db.gap_seconds > LIVE_SNAPSHOT_STALE_S ? 'late' : 'current';
}

/** Totals over the databases with a snapshot (the screen's header). */
export function liveTotals(databases: readonly DbmLiveDatabase[]): {
  readonly withSnapshot: number;
  readonly active: number;
  readonly lockWaits: number;
  readonly slowest: number;
} {
  let withSnapshot = 0;
  let active = 0;
  let lockWaits = 0;
  let slowest = 0;
  for (const d of databases) {
    if (snapshotState(d) === 'none') {
      continue;
    }
    withSnapshot += 1;
    active += d.active;
    lockWaits += d.lock_waits;
    slowest += d.buckets[3] ?? 0;
  }
  return { withSnapshot, active, lockWaits, slowest };
}

/** The widths (percent of the widest database's active sessions) of a database's four buckets. */
export function bucketWidths(buckets: readonly number[], widest: number): number[] {
  if (widest <= 0) {
    return [0, 0, 0, 0];
  }
  return [0, 1, 2, 3].map((i) => ((buckets[i] ?? 0) / widest) * 100);
}
