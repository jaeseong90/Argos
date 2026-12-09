// SPDX-License-Identifier: Apache-2.0
//
// The wall display (TV) mode of user-defined dashboards (docs/25 §4.2, ADR-0011 C-322), pure parts
// tested without a DOM: the `?tv=1` switch of one dashboard, the rotation `/dashboards/tv?ids=
// <id>,<id>…&interval=<s>` (30 to 600 seconds, default 60), which dashboard shows at a time, the
// disconnection band (two refreshes in a row failed) and the idle cursor (hidden after 3 seconds
// without a move). The session rules are not changed: a wall display that is signed out goes to the
// sign-in page and comes back to the same TV address (routes/AuthGate.tsx `?next=`).

/** The rotation's path. */
export const TV_PATH = '/dashboards/tv';
export const TV_INTERVAL_MIN_S = 30;
export const TV_INTERVAL_MAX_S = 600;
export const TV_INTERVAL_DEFAULT_S = 60;
/** Dashboards of one rotation. */
export const TV_MAX_DASHBOARDS = 20;
/** Failed refreshes in a row before the disconnection band shows. */
export const TV_FAILURES_FOR_BAND = 2;
/** Milliseconds without a pointer move before the cursor hides. */
export const TV_IDLE_CURSOR_MS = 3_000;

const DASHBOARD_ID = /^[0-9A-Za-z_-]{1,64}$/;

/** The dashboard ids of `ids=` (valid ones, no duplicates, at most TV_MAX_DASHBOARDS). */
export function parseTvIds(raw: string | null | undefined): string[] {
  if (raw === null || raw === undefined) return [];
  const out: string[] = [];
  for (const part of raw.split(',')) {
    const id = part.trim();
    if (DASHBOARD_ID.test(id) && !out.includes(id)) {
      out.push(id);
      if (out.length >= TV_MAX_DASHBOARDS) break;
    }
  }
  return out;
}

/** The interval of `interval=` in seconds (default when absent or not a whole number). */
export function parseTvInterval(raw: string | null | undefined): number {
  if (raw === null || raw === undefined || !/^\d{1,4}$/.test(raw)) {
    return TV_INTERVAL_DEFAULT_S;
  }
  const n = Number(raw);
  return Math.min(TV_INTERVAL_MAX_S, Math.max(TV_INTERVAL_MIN_S, n));
}

/** The index of the dashboard shown `elapsedMs` after the rotation started. */
export function rotationIndex(elapsedMs: number, intervalS: number, count: number): number {
  if (count <= 0) return 0;
  const step = Math.max(1, intervalS) * 1000;
  const n = Math.floor(Math.max(0, elapsedMs) / step);
  return n % count;
}

/** Milliseconds until the next dashboard. */
export function untilNext(elapsedMs: number, intervalS: number): number {
  const step = Math.max(1, intervalS) * 1000;
  return step - (Math.max(0, elapsedMs) % step);
}

/** The rotation URL of dashboards (the TV mode's own address). */
export function tvHref(ids: readonly string[], intervalS = TV_INTERVAL_DEFAULT_S): string {
  const params = new URLSearchParams();
  params.set('ids', ids.join(','));
  if (intervalS !== TV_INTERVAL_DEFAULT_S) {
    params.set('interval', String(intervalS));
  }
  return `${TV_PATH}?${params.toString().replace(/%2C/g, ',')}`;
}

/** One dashboard on the wall (`/dashboards/:id?tv=1`). */
export function tvDashboardHref(id: string): string {
  return `/dashboards/${encodeURIComponent(id)}?tv=1`;
}

/** Whether the URL asks for TV mode (`tv=1`). */
export function isTvSearch(search: string): boolean {
  return new URLSearchParams(search).get('tv') === '1';
}

/**
 * Tracks refresh outcomes: the count of failures in a row (a success resets it) and whether the
 * disconnection band shows.
 */
export function nextFailures(previous: number, ok: boolean): number {
  return ok ? 0 : previous + 1;
}

export function showDisconnected(failuresInARow: number): boolean {
  return failuresInARow >= TV_FAILURES_FOR_BAND;
}

/** Whether the cursor is hidden at `now` after the last pointer move at `lastMove`. */
export function cursorHidden(now: number, lastMove: number, idleMs = TV_IDLE_CURSOR_MS): boolean {
  return now - lastMove >= idleMs;
}
