// SPDX-License-Identifier: Apache-2.0
//
// Data of the dashboard widgets: the existing API wrappers (dashboard series and tiles, instance
// metrics, statistics lists) under cache keys of this feature, one query per application. Every
// key holds the absolute query range (relative ranges move with the 10-second query clock of
// state/timeRange.ts, so a live dashboard refreshes on its own) and the previous answer stays shown
// while a new range loads.
import { keepPreviousData, useQueries, useQuery, type UseQueryResult } from '@tanstack/react-query';

import type { App } from '../../../api/apps';
import type { Enveloped } from '../../../api/client';
import { getDashboard, type Dashboard } from '../../../api/dashboard';
import { getMetricSeries, type InstanceMetrics } from '../../../api/instances';
import {
  listErrorGroups,
  listExternalStats,
  listServiceStats,
  listSqlStats,
  type ErrorGroup,
  type ExternalStats,
  type ServiceStats,
  type SqlStats,
} from '../../../api/stats';
import type { Untrusted } from '../../../api/untrusted';
import type { Kind } from '../../../state/urlState';
import type { StatsList, Variables } from '../definition';

/** What every widget reads besides its own options. */
export interface WidgetEnv {
  /** The query range (epoch ms, [from, to)). */
  readonly range: { readonly from: number; readonly to: number };
  readonly kind: Kind;
  readonly variables: Variables;
  readonly appsById: ReadonlyMap<number, App>;
  readonly live: boolean;
  /** Query string carried by links to other screens (time range, live, kind). */
  readonly carried: string;
}

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

/** `GET /apps/{appId}/dashboard` of each application (same range, kind and instance filter). */
export function useAppDashboards(
  appIds: readonly number[],
  env: WidgetEnv,
  instance: number | null,
): UseQueryResult<Enveloped<Dashboard>>[] {
  return useQueries({
    queries: appIds.map((appId) => ({
      queryKey: [
        'custom-dashboards',
        'data',
        'dashboard',
        appId,
        iso(env.range.from),
        iso(env.range.to),
        env.kind,
        instance,
      ] as const,
      queryFn: ({ signal }: { signal: AbortSignal }) =>
        getDashboard(
          {
            appId,
            from: env.range.from,
            to: env.range.to,
            kind: env.kind,
            instances: instance === null ? [] : [instance],
            excluded: [],
            baseline: null,
          },
          signal,
        ),
      placeholderData: keepPreviousData,
    })),
  });
}

/** `GET /instances/{id}/metrics` for the named series. */
export function useInstanceMetrics(
  instanceId: number | null,
  names: readonly string[],
  env: WidgetEnv,
): UseQueryResult<Enveloped<InstanceMetrics> | null> {
  return useQuery({
    queryKey: [
      'custom-dashboards',
      'data',
      'metrics',
      instanceId,
      iso(env.range.from),
      iso(env.range.to),
      [...names],
    ],
    queryFn: ({ signal }) => getMetricSeries(instanceId ?? 0, names, env.range, signal),
    enabled: instanceId !== null && names.length > 0,
    placeholderData: keepPreviousData,
  });
}

/** One row of a statistics widget, whatever its list. */
export interface StatsRow {
  readonly key: string;
  readonly appId: number;
  /** Service, normalised SQL, host or error class (collected). */
  readonly name: Untrusted | null;
  /** Error message pattern (errors only). */
  readonly detail: Untrusted | null;
  readonly values: Readonly<Record<string, number | null>>;
  /** Link to the row's detail screen (path without query). */
  readonly path: string;
}

function serviceRow(appId: number, row: ServiceStats): StatsRow {
  return {
    key: `${String(appId)}:s:${row.service_id}`,
    appId,
    name: row.service,
    detail: null,
    values: {
      count: row.count,
      errors: row.errors,
      error_rate: row.error_rate,
      avg_ms: row.avg_ms,
      p95_ms: row.p95_ms,
      p99_ms: row.p99_ms,
      max_ms: row.max_ms,
      apdex: row.apdex,
      sum_ms: row.sum_ms,
    },
    path: `/apps/${String(appId)}/stats/services/${encodeURIComponent(row.service_id)}`,
  };
}

function sqlRow(appId: number, row: SqlStats): StatsRow {
  return {
    key: `${String(appId)}:q:${row.sql_id}`,
    appId,
    name: row.sql_normalized,
    detail: null,
    values: {
      count: row.count,
      errors: row.errors,
      avg_ms: row.avg_ms,
      p95_ms: row.p95_ms,
      max_ms: row.max_ms,
      sum_ms: row.sum_ms,
    },
    path: `/apps/${String(appId)}/stats/sql/${encodeURIComponent(row.sql_id)}`,
  };
}

function externalRow(appId: number, row: ExternalStats): StatsRow {
  return {
    key: `${String(appId)}:e:${row.host_id}`,
    appId,
    name: row.host,
    detail: null,
    values: {
      count: row.count,
      errors: row.errors,
      timeouts: row.timeouts,
      avg_ms: row.avg_ms,
      p95_ms: row.p95_ms,
      max_ms: row.max_ms,
      sum_ms: row.sum_ms,
    },
    path: `/apps/${String(appId)}/stats/external/${encodeURIComponent(row.host_id)}`,
  };
}

function errorRow(appId: number, row: ErrorGroup): StatsRow {
  return {
    key: `${String(appId)}:g:${row.group_id}`,
    appId,
    name: row.error_class,
    detail: row.message_pattern,
    values: {
      count: row.count,
      first_seen: Date.parse(row.first_seen),
      last_seen: Date.parse(row.last_seen),
    },
    path: `/apps/${String(appId)}/stats/errors/${encodeURIComponent(row.group_id)}`,
  };
}

async function statsRows(
  stats: StatsList,
  appId: number,
  env: WidgetEnv,
  sort: string,
  limit: number,
  signal: AbortSignal,
): Promise<StatsRow[]> {
  const request = {
    appId,
    range: env.range,
    kind: env.kind,
    sort: `${sort}:desc`,
    limit,
  };
  switch (stats) {
    case 'services':
      return (await listServiceStats({ ...request, splitVersion: false }, signal)).data.map((row) =>
        serviceRow(appId, row),
      );
    case 'sql':
      return (await listSqlStats({ ...request, dbId: null }, signal)).data.map((row) =>
        sqlRow(appId, row),
      );
    case 'external':
      return (await listExternalStats(request, signal)).data.map((row) => externalRow(appId, row));
    case 'errors':
      return (await listErrorGroups({ ...request, newOnly: false }, signal)).data.map((row) =>
        errorRow(appId, row),
      );
  }
}

/** The top `limit` rows of a statistics list of each application, by `sort` descending. */
export function useStatsRows(
  stats: StatsList,
  appIds: readonly number[],
  env: WidgetEnv,
  sort: string,
  limit: number,
): UseQueryResult<StatsRow[]>[] {
  return useQueries({
    queries: appIds.map((appId) => ({
      queryKey: [
        'custom-dashboards',
        'data',
        'stats',
        stats,
        appId,
        iso(env.range.from),
        iso(env.range.to),
        env.kind,
        sort,
        limit,
      ] as const,
      queryFn: ({ signal }: { signal: AbortSignal }) =>
        statsRows(stats, appId, env, sort, limit, signal),
      placeholderData: keepPreviousData,
    })),
  });
}

/**
 * Rows of several applications merged: by `sort` descending (missing values last), at most
 * `limit`.
 */
export function mergeStatsRows(
  answers: readonly (readonly StatsRow[] | undefined)[],
  sort: string,
  limit: number,
): StatsRow[] {
  const all = answers.flatMap((rows) => rows ?? []);
  all.sort((a, b) => (b.values[sort] ?? -Infinity) - (a.values[sort] ?? -Infinity));
  return all.slice(0, limit);
}

/** Combined state of several queries: loading until each has data or failed. */
export type CombinedState = 'loading' | 'error' | 'ready';

export function combinedState(queries: readonly UseQueryResult[]): CombinedState {
  if (queries.some((query) => query.data === undefined && query.isPending)) {
    return 'loading';
  }
  if (queries.length > 0 && queries.every((query) => query.data === undefined)) {
    return 'error';
  }
  return 'ready';
}
