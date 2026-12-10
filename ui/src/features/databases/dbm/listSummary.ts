// SPDX-License-Identifier: Apache-2.0
//
// Database list columns of database monitoring (docs/21 §8 (1), ADR-0011 C-306): the summary row
// of one monitored database read as the list shows it (load split by wait group, connection usage),
// and the tag and calling-application filters of the list.
import type { DatabaseEntity, EntityRef } from '../../../api/databases';
import type { DbmSummaryRow } from '../../../api/dbm';

import { parseWaitGroup, WAIT_GROUPS, type WaitGroupKey } from './waitGroups';

/**
 * The window the list columns summarized before the area overview (ADR-0011 C-306); since docs/26
 * §2.1.1 (C-326) the list follows the global time range. Kept for the stage-1 callers.
 */
export const LIST_SUMMARY_WINDOW_MS = 15 * 60_000;

/** At most this many databases are summarized in one request (the server's cap). */
export const LIST_SUMMARY_MAX = 200;

/** Average active sessions per wait group of a summary row, or null when none was reported. */
export function loadByGroup(
  row: DbmSummaryRow | undefined,
): Partial<Record<WaitGroupKey, number>> | null {
  if (row === undefined) {
    return null;
  }
  const out: Partial<Record<WaitGroupKey, number>> = {};
  let any = false;
  for (const [raw, value] of Object.entries(row.load_by_wait_group)) {
    if (!Number.isFinite(value)) {
      continue;
    }
    const group = parseWaitGroup(raw);
    out[group] = (out[group] ?? 0) + value;
    any = true;
  }
  if (!any && row.load !== null) {
    // Only the total was reported: shown as one "other" part.
    return { other: row.load };
  }
  return any ? out : null;
}

/** The total of a group split (the bar's number). */
export function loadTotal(groups: Partial<Record<WaitGroupKey, number>> | null): number | null {
  return groups === null ? null : WAIT_GROUPS.reduce((sum, g) => sum + (groups[g] ?? 0), 0);
}

/** The used share of the connection limit (0..1), from the ratio or the two counts. */
export function connectionUsage(row: DbmSummaryRow | undefined): number | null {
  if (row === undefined) {
    return null;
  }
  if (row.connection_usage !== null) {
    return row.connection_usage;
  }
  if (row.connections_used !== null && row.connections_max !== null && row.connections_max > 0) {
    return row.connections_used / row.connections_max;
  }
  return null;
}

/** `key=value` of a tag. */
export function tagText(tag: readonly [string, string]): string {
  return `${tag[0]}=${tag[1]}`;
}

/** Distinct tags of the rows, sorted, capped (the filter's options). */
export function tagOptions(rows: readonly DatabaseEntity[], max = 200): string[] {
  const seen = new Set<string>();
  for (const row of rows) {
    for (const tag of row.tags) {
      seen.add(tagText([String(tag[0]), String(tag[1])]));
    }
  }
  return [...seen].sort((a, b) => a.localeCompare(b)).slice(0, max);
}

/** The row carries the tag `key=value` (no tag filter keeps every row). */
export function hasTag(row: DatabaseEntity, tag: string | null): boolean {
  if (tag === null || tag === '') {
    return true;
  }
  return row.tags.some((t) => tagText([String(t[0]), String(t[1])]) === tag);
}

/** The application ids among a row's calling services. */
export function callerApps(services: readonly EntityRef[]): number[] {
  const ids = new Set<number>();
  for (const service of services) {
    if (service.appId !== null) {
      ids.add(service.appId);
    }
  }
  return [...ids].sort((a, b) => a - b);
}

/** The default order rank of a list row's status (docs/26 §2.1.1, ADR-0011 C-326). */
const STATUS_RANK: Readonly<Record<string, number>> = {
  critical: 0,
  warning: 1,
  collection_failed: 2,
  ok: 3,
};

/** A row as the default order reads it. */
export interface OrderedRow {
  readonly monitoring: string;
  readonly summary: DbmSummaryRow | undefined;
  readonly name: string;
}

/**
 * The list's default order (docs/26 §2.1.1): alert severity first (critical, warning; a stopped
 * collection after them), then load, highest first, then the name; monitored rows without a
 * summary yet after those, and the unmonitored databases at the bottom.
 */
export function listDefaultOrder(a: OrderedRow, b: OrderedRow): number {
  const rank = (r: OrderedRow): number => {
    if (r.monitoring !== 'monitored') {
      return 6;
    }
    const status = r.summary?.status ?? null;
    return status === null ? 5 : (STATUS_RANK[status] ?? 4);
  };
  const byRank = rank(a) - rank(b);
  if (byRank !== 0) {
    return byRank;
  }
  const la = loadTotal(loadByGroup(a.summary)) ?? -1;
  const lb = loadTotal(loadByGroup(b.summary)) ?? -1;
  if (la !== lb) {
    return lb - la;
  }
  return a.name.localeCompare(b.name);
}
