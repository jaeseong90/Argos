// SPDX-License-Identifier: Apache-2.0
//
// The overview's metrics (docs/21 §3.4, §8 (2), ADR-0011 C-306): the derived database metrics the
// server writes from every activity snapshot (`db_*`, fixed names) and, per engine, the
// connection and throughput metrics of the engine collectors, all read through the metrics API
// (`POST /metrics/query`) filtered by the database's `db_instance` (its address). Engine metric
// names are resolved against the catalog (the first candidate that exists), so a renamed or not
// yet collected metric leaves its chart empty rather than failing the screen.
import type { DatabaseVendor } from '../../../api/databases';
import type {
  MetricQueryItem,
  MetricQueryRequest,
  MetricQueryResult,
  MetricRange,
} from '../../../api/metrics';
import { metricRequest } from '../../../api/metrics';

import { waitLoadOf, type WaitLoad } from './waitGroups';

/** Derived metrics (docs/21 §3.4). */
export const LOAD_METRIC = 'db_active_sessions';
export const BLOCKED_METRIC = 'db_blocked_sessions';
export const BLOCKING_MAX_METRIC = 'db_blocking_duration_max_seconds';
export const LONGEST_QUERY_METRIC = 'db_longest_query_seconds';
export const IDLE_IN_TX_METRIC = 'db_idle_in_transaction_max_seconds';

/** The tag a database's series carry (its address). */
export const DB_INSTANCE_KEY = 'db_instance';

/** Query ids of the overview request. */
export const OVERVIEW_IDS = {
  load: 'load',
  blocked: 'blocked',
  blockingMax: 'blocking_max',
  longest: 'longest',
  idleInTx: 'idle_in_tx',
} as const;

function filtered(address: string, item: Omit<MetricQueryItem, 'filters'>): MetricQueryItem {
  return { ...item, filters: { [DB_INSTANCE_KEY]: [address] } };
}

/**
 * The overview request: load by wait group (average active sessions, summed over the groups'
 * series), blocked sessions, the longest blocking, the longest running query and the longest
 * idle-in-transaction time of one database.
 */
export function overviewRequest(address: string, range: MetricRange): MetricQueryRequest {
  return metricRequest(range, [
    filtered(address, {
      id: OVERVIEW_IDS.load,
      name: LOAD_METRIC,
      group_by: ['wait_group'],
      time_aggregation: 'avg',
      space_aggregation: 'sum',
    }),
    filtered(address, {
      id: OVERVIEW_IDS.blocked,
      name: BLOCKED_METRIC,
      time_aggregation: 'max',
      space_aggregation: 'sum',
    }),
    filtered(address, {
      id: OVERVIEW_IDS.blockingMax,
      name: BLOCKING_MAX_METRIC,
      time_aggregation: 'max',
      space_aggregation: 'max',
    }),
    filtered(address, {
      id: OVERVIEW_IDS.longest,
      name: LONGEST_QUERY_METRIC,
      time_aggregation: 'max',
      space_aggregation: 'max',
    }),
    filtered(address, {
      id: OVERVIEW_IDS.idleInTx,
      name: IDLE_IN_TX_METRIC,
      time_aggregation: 'max',
      space_aggregation: 'max',
    }),
  ]);
}

/** The result of a query id, or null (absent, or failed). */
export function resultOf(
  results: readonly MetricQueryResult[] | undefined,
  id: string,
): MetricQueryResult | null {
  const result = results?.find((r) => r.id === id);
  return result === undefined || result.error !== null ? null : result;
}

/** The wait load of the overview answer (empty when the load query failed or is absent). */
export function loadOf(results: readonly MetricQueryResult[] | undefined): WaitLoad {
  const result = resultOf(results, OVERVIEW_IDS.load);
  if (result === null) {
    return waitLoadOf([], []);
  }
  return waitLoadOf(result.timestamps, result.series);
}

/** One series summed over its groups (null steps stay null when every group is null). */
export function summedValues(result: MetricQueryResult | null): {
  readonly ts: number[];
  readonly values: (number | null)[];
} {
  if (result === null) {
    return { ts: [], values: [] };
  }
  const ts = result.timestamps.map((t) => Date.parse(t));
  const values = ts.map((_, i) => {
    let sum: number | null = null;
    for (const s of result.series) {
      const v = s.values[i];
      if (typeof v === 'number' && Number.isFinite(v)) {
        sum = (sum ?? 0) + v;
      }
    }
    return sum;
  });
  return { ts, values };
}

/** The last non-null value of a summed series, with its time. */
export function lastPoint(
  result: MetricQueryResult | null,
): { readonly ts: number; readonly value: number } | null {
  const { ts, values } = summedValues(result);
  for (let i = values.length - 1; i >= 0; i -= 1) {
    const v = values[i];
    const t = ts[i];
    if (v !== null && v !== undefined && t !== undefined) {
      return { ts: t, value: v };
    }
  }
  return null;
}

/** The largest value of a summed series in the range. */
export function maxValue(result: MetricQueryResult | null): number | null {
  const { values } = summedValues(result);
  let max: number | null = null;
  for (const v of values) {
    if (v !== null && (max === null || v > max)) {
      max = v;
    }
  }
  return max;
}

/** What one engine chart shows, by role. */
export type EngineRole = 'connections' | 'connectionsMax' | 'throughput' | 'cpu';

/**
 * Engine metric candidates per role, first match wins (assumption, ADR-0011 C-306 (5): the names
 * follow the Datadog integration names under the C-290 naming rule; the engine lanes own them).
 */
export const ENGINE_CANDIDATES: Readonly<
  Record<Exclude<DatabaseVendor, 'other'>, Readonly<Record<EngineRole, readonly string[]>>>
> = {
  postgresql: {
    connections: ['postgresql_connections', 'postgresql_backends'],
    connectionsMax: ['postgresql_max_connections'],
    throughput: ['postgresql_commits', 'postgresql_xact_commit', 'postgresql_transactions'],
    cpu: ['aws_rds_cpuutilization', 'aws_rds_cpu_utilization'],
  },
  mysql: {
    connections: ['mysql_threads_connected', 'mysql_net_connections', 'mysql_connections'],
    connectionsMax: ['mysql_max_connections', 'mysql_net_max_connections'],
    throughput: ['mysql_questions', 'mysql_queries', 'mysql_performance_queries'],
    cpu: ['aws_rds_cpuutilization', 'aws_rds_cpu_utilization'],
  },
  sqlserver: {
    connections: [
      'sqlserver_user_connections',
      'sqlserver_stats_connections',
      'sqlserver_connections',
    ],
    connectionsMax: ['sqlserver_max_connections'],
    throughput: ['sqlserver_batch_requests', 'sqlserver_stats_batch_requests'],
    cpu: ['aws_rds_cpuutilization', 'aws_rds_cpu_utilization'],
  },
  oracle: {
    connections: ['oracle_sessions', 'oracle_session_count'],
    connectionsMax: ['oracle_sessions_limit', 'oracle_session_limit'],
    throughput: ['oracle_user_commits', 'oracle_executions', 'oracle_user_calls'],
    cpu: ['aws_rds_cpuutilization', 'aws_rds_cpu_utilization'],
  },
};

/** The first candidate of a role the catalog has (null: none collected). */
export function resolveEngineMetric(
  vendor: DatabaseVendor,
  role: EngineRole,
  catalog: ReadonlySet<string>,
): string | null {
  if (vendor === 'other') {
    return null;
  }
  return ENGINE_CANDIDATES[vendor][role].find((name) => catalog.has(name)) ?? null;
}

/** The engine metric prefix of a vendor (the metrics tab's catalog read). */
export function enginePrefix(vendor: DatabaseVendor): string | null {
  return vendor === 'other' ? null : `${vendor}_`;
}

/** Groups engine metric names by their second word (`postgresql_locks_*` → locks), sorted. */
export function groupEngineMetrics(names: readonly string[], prefix: string): [string, string[]][] {
  const groups = new Map<string, string[]>();
  for (const name of names) {
    if (!name.startsWith(prefix)) {
      continue;
    }
    const rest = name.slice(prefix.length);
    const group = rest.split('_')[0] ?? rest;
    const list = groups.get(group) ?? [];
    list.push(name);
    groups.set(group, list);
  }
  return [...groups.entries()]
    .map(([group, list]): [string, string[]] => [group, list.sort((a, b) => a.localeCompare(b))])
    .sort((a, b) => a[0].localeCompare(b[0]));
}
