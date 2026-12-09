// SPDX-License-Identifier: Apache-2.0
//
// Pure parts of the instance health table (docs/15 §3.1, ADR-0010 C-271): the instances of the
// list joined with the figures of the comparison answer by instance id (an instance without figures
// keeps its row with missing figures, never zeros), and the state counts of the page header (the
// states with at least one instance, worst first).
import type { InstanceComparison } from '../../api/dashboard';
import type { Instance } from '../../api/instances';
import type { InstanceStatus } from '../../components/StatusBadge';

/**
 * Width of an instance table's state column: the widest badge ("Suspected down" with its dot at the
 * 12px semibold badge size of ADR-0010 C-283) uncut; COLUMN_WIDTH.status (132) cuts it.
 */
export const STATE_COLUMN_WIDTH = 144;

/** One row: the instance and its figures of the range (null when the comparison has none). */
export interface HealthRow {
  readonly instance: Instance;
  readonly figures: InstanceComparison | null;
}

/** The server's outlier flags (ADR-0010 C-177, never recomputed here). */
export type OutlierFlag = 'p95' | 'error_rate' | 'cpu';

/** The list rows in the list's order, each with its figures. */
export function healthRows(
  instances: readonly Instance[],
  figures: readonly InstanceComparison[] | null,
): HealthRow[] {
  const byId = new Map<number, InstanceComparison>();
  for (const row of figures ?? []) {
    byId.set(row.instance_id, row);
  }
  return instances.map((instance) => ({
    instance,
    figures: byId.get(instance.instance_id) ?? null,
  }));
}

/** States in the order of the header counts: problems first (C-321: DOWN > STALE > BUSY > WARN > UP). */
const ORDER: readonly InstanceStatus[] = ['DOWN', 'STALE', 'BUSY', 'WARN', 'UP'];

/** How many instances are in each state (states without instances left out), worst first. */
export function stateCounts(
  instances: readonly Pick<Instance, 'state'>[],
): { readonly state: InstanceStatus; readonly count: number }[] {
  const counts = new Map<InstanceStatus, number>();
  for (const instance of instances) {
    const state = instance.state.toUpperCase();
    const known = ORDER.find((s) => s === state);
    if (known !== undefined) {
      counts.set(known, (counts.get(known) ?? 0) + 1);
    }
  }
  return ORDER.filter((state) => (counts.get(state) ?? 0) > 0).map((state) => ({
    state,
    count: counts.get(state) ?? 0,
  }));
}
