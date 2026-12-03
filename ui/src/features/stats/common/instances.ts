// SPDX-License-Identifier: Apache-2.0
//
// Instance names for the statistics screens. The per-instance breakdowns of the detail APIs carry the
// instance id only (`by_instance[].id`, name and share null, docs/14 §4.8), and related transactions
// carry `instance_id`; the screens name them from the application's instance list (GET
// /apps/{appId}/instances), as the service hub does. A breakdown's share is its count over the
// listed rows (the rows are complete for the raw window).
import { useMemo } from 'react';

import { useInstances } from '../../../api/instances';
import type { StatsBreakdown } from '../../../api/stats';
import type { Untrusted } from '../../../api/untrusted';

/** Instance names of the application by id (empty while loading or on failure). */
export function useInstanceNames(appId: number | null): ReadonlyMap<number, Untrusted> {
  const instances = useInstances(appId);
  const list = instances.data?.data;
  return useMemo(() => {
    const names = new Map<number, Untrusted>();
    for (const instance of list ?? []) {
      names.set(instance.instance_id, instance.name);
    }
    return names;
  }, [list]);
}

/**
 * The per-instance rows with their names (from `names` when the server sent none) and their share
 * of the listed rows (when the server sent none). The order and the other values stay unchanged.
 */
export function namedInstanceRows(
  rows: readonly StatsBreakdown[],
  names: ReadonlyMap<number, Untrusted>,
): StatsBreakdown[] {
  const total = rows.reduce((sum, row) => sum + row.count, 0);
  return rows.map((row) => {
    const name = row.name ?? names.get(Number(row.id)) ?? null;
    const share = row.share ?? (total > 0 ? row.count / total : null);
    return name === row.name && share === row.share ? row : { ...row, name, share };
  });
}

/** The hook form of namedInstanceRows for a detail page. */
export function useNamedInstanceRows(
  appId: number | null,
  rows: readonly StatsBreakdown[] | undefined,
): { readonly rows: StatsBreakdown[]; readonly names: ReadonlyMap<number, Untrusted> } {
  const names = useInstanceNames(appId);
  return useMemo(() => ({ rows: namedInstanceRows(rows ?? [], names), names }), [rows, names]);
}
