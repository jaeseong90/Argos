// SPDX-License-Identifier: Apache-2.0
//
// Clusters in the database list and on a database page (docs/21 §8 (1) "클러스터는 묶어서 펼친다",
// (2) "클러스터 소속과 역할", ADR-0011 C-301, C-323). An Aurora or RDS cluster is an entity of its
// own with member instances (`member_of`); the list shows each cluster once with a toggle, its
// loaded members right under it when open (in the same order as the list), and every member's
// replication role (writer, reader, primary, replica) from the list summary. A member whose
// cluster is not among the loaded rows (filtered out, not visible to the user) stays a row of its
// own: nothing is hidden behind a row the user cannot open.
import type { DbmClusterMember, DbmEvent, DbmReplicationRole } from '../../../api/dbm';

/** The fields of a list row the nesting reads (DatabaseEntity has them). */
export interface ClusterAware {
  readonly id: string;
  readonly memberOf: readonly { readonly id: string }[];
  readonly memberCount: number;
}

/** A list row with its place in the cluster nesting. */
export type NestedRow<R extends ClusterAware> = R & {
  /** 0: a top-level row (cluster or instance), 1: a member under its cluster. */
  readonly listDepth: 0 | 1;
  /** The cluster row a member sits under, or null. */
  readonly listParent: string | null;
  /** The loaded members of a cluster row, in list order (empty for any other row). */
  readonly listMembers: readonly string[];
};

/**
 * The rows in list order: top-level rows by `compare` (stable), each cluster followed by its loaded
 * members (also by `compare`) when it is in `expanded`. `compare` null keeps the given order.
 */
export function nestClusters<R extends ClusterAware>(
  rows: readonly R[],
  expanded: ReadonlySet<string>,
  compare: ((a: R, b: R) => number) | null = null,
): NestedRow<R>[] {
  const clusters = new Set(rows.filter((r) => r.memberCount > 0).map((r) => r.id));
  const membersOf = new Map<string, R[]>();
  const top: R[] = [];
  for (const row of rows) {
    const parent = clusters.has(row.id)
      ? undefined
      : row.memberOf.find((c) => clusters.has(c.id) && c.id !== row.id)?.id;
    if (parent === undefined) {
      top.push(row);
    } else {
      const list = membersOf.get(parent) ?? [];
      list.push(row);
      membersOf.set(parent, list);
    }
  }
  const order = (list: R[]): R[] =>
    compare === null
      ? list
      : list
          .map((row, i) => ({ row, i }))
          .sort((a, b) => compare(a.row, b.row) || a.i - b.i)
          .map(({ row }) => row);
  const out: NestedRow<R>[] = [];
  for (const row of order(top)) {
    const members = order(membersOf.get(row.id) ?? []);
    out.push({ ...row, listDepth: 0, listParent: null, listMembers: members.map((m) => m.id) });
    if (expanded.has(row.id)) {
      for (const member of members) {
        out.push({ ...member, listDepth: 1, listParent: row.id, listMembers: [] });
      }
    }
  }
  return out;
}

/**
 * A comparator of list rows by a column value (DataTable compareCellValues order: numbers by
 * value, the rest as text), missing values last whatever the direction.
 */
export function valueComparator<R>(
  value: (row: R) => unknown,
  desc: boolean,
  compareValues: (a: unknown, b: unknown) => number,
): (a: R, b: R) => number {
  return (a, b) => {
    const va = value(a);
    const vb = value(b);
    const missingA = va === null || va === undefined;
    const missingB = vb === null || vb === undefined;
    if (missingA || missingB) {
      return missingA === missingB ? 0 : missingA ? 1 : -1;
    }
    const c = compareValues(va, vb);
    return desc ? -c : c;
  };
}

/** The roles of a writer side first (the order of a role summary). */
const ROLE_ORDER: readonly DbmReplicationRole[] = [
  'writer',
  'primary',
  'reader',
  'replica',
  'mixed',
];

/** The role counts of a cluster's members: `[role, count]` in ROLE_ORDER, known roles only. */
export function roleCounts(
  roles: readonly (DbmReplicationRole | null | undefined)[],
): [DbmReplicationRole, number][] {
  const counts = new Map<DbmReplicationRole, number>();
  for (const role of roles) {
    if (role !== null && role !== undefined) {
      counts.set(role, (counts.get(role) ?? 0) + 1);
    }
  }
  return ROLE_ORDER.filter((r) => counts.has(r)).map((r) => [r, counts.get(r) ?? 0]);
}

/** Whether a role takes writes (writer, primary): shown with the strong pill. */
export function isWriterRole(role: string | null | undefined): boolean {
  return role === 'writer' || role === 'primary';
}

/** The members of a cluster, writers first, then by name. */
export function sortMembers(members: readonly DbmClusterMember[]): DbmClusterMember[] {
  const rank = (role: string | null): number => {
    const i = ROLE_ORDER.indexOf(role as DbmReplicationRole);
    return i < 0 ? ROLE_ORDER.length : i;
  };
  return [...members].sort(
    (a, b) =>
      rank(a.replication_role) - rank(b.replication_role) ||
      String(a.name).localeCompare(String(b.name)),
  );
}

/** How recent a role change must be for the page header to call it out (24 hours). */
export const RECENT_ROLE_CHANGE_MS = 24 * 3_600_000;

/**
 * The newest role change of the instance (or of its cluster when `clusterWide`) within
 * RECENT_ROLE_CHANGE_MS of `now`, or null.
 */
export function recentRoleChange(
  changes: readonly DbmEvent[],
  entityId: string,
  now: number,
  clusterWide: boolean,
): DbmEvent | null {
  let newest: DbmEvent | null = null;
  for (const change of changes) {
    if (change.type !== 'role_change' || !Number.isFinite(change.ts)) continue;
    if (!clusterWide && change.entity_id !== entityId) continue;
    if (now - change.ts > RECENT_ROLE_CHANGE_MS) continue;
    if (newest === null || change.ts > newest.ts) newest = change;
  }
  return newest;
}
