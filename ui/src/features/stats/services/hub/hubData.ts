// SPDX-License-Identifier: Apache-2.0
//
// Side requests of the service hub (docs/15 §9.13, ADR-0010 C-265 (1)), each through an existing
// wrapper of the generated client and each failing on its own (the hub shows '—' or a compact
// notice in that card, never an error page):
//
// - the service's row of `GET /services/stats` (the list's request with Top 500, shared with the
//   services list cache): Apdex, error rate, p50/p95/p99, the SQL and external time ratios and the
//   changes against the previous range;
// - `GET /sql/stats` of the raw window: the JDBC targets and app-wide figures of the service's
//   statements (`top_sql` has keys and names only);
// - `GET /xlog` of the service in the raw window (at most 24 h): the latency histogram, computed
//   in the query function so that only the bins stay in the cache, never 100,000 points;
// - `POST /transactions/search` (three small searches, only while the tab is open): the slowest,
//   the latest failed and a typical request near p50;
// - the instances of the application, for the names of the instance distribution.
import { useMemo } from 'react';

import {
  listServiceStats,
  listSqlStats,
  type RawWindow,
  type ServiceStats,
  type SqlStats,
  type StatsKind,
  type StatsRange,
} from '../../../../api/stats';
import {
  searchTransactions,
  type TransactionSearchRequest,
  type TransactionSearchRow,
} from '../../../../api/transactionSearch';
import { formatInstant } from '../../../../state/urlState';
import { fetchXLogPoints } from '../../../xlog/data/xlogApi';
import { statsKey, useStatsQuery, type StatsQueryResult } from '../../common/data';

import {
  latencyHistogram,
  nearP50,
  serviceRowOf,
  type LatencyHistogram,
  type RepresentativeKind,
} from './hubModel';

/** Top N of the services list request (the API maximum, so that the service is in it). */
export const SERVICE_ROW_LIMIT = 500;
/** Top N of the SQL list request that names the service's statements' targets. */
export const SQL_ROW_LIMIT = 500;
/** Points of the histogram request (the XLog maximum; more are sampled by the server, A-5). */
export const HISTOGRAM_POINT_LIMIT = 100_000;
/** Rows of each representative search. */
export const REPRESENTATIVE_LIMIT = 3;

/** The absolute range of a raw window, or null. */
export function rawRange(window: RawWindow | null | undefined): StatsRange | null {
  if (window === null || window === undefined) {
    return null;
  }
  const from = Date.parse(window.from);
  const to = Date.parse(window.to);
  return Number.isFinite(from) && Number.isFinite(to) && from < to ? { from, to } : null;
}

const DISABLED_RANGE: StatsRange = { from: 0, to: 1 };

/** The service's row of the services list (null while loading, on failure, or when absent). */
export function useServiceRow(
  appId: number | null,
  range: StatsRange,
  kind: StatsKind,
  serviceId: string | null,
): { readonly row: ServiceStats | null; readonly query: StatsQueryResult<ServiceStats[]> } {
  const query = useStatsQuery<ServiceStats[]>(
    // The services list's own key (sort default, Top 500, no split): one cache entry for both.
    statsKey('services', {
      appId,
      range,
      kind,
      extra: { sort: null, limit: SERVICE_ROW_LIMIT, split: false },
    }),
    (signal) =>
      listServiceStats(
        { appId: appId ?? 0, range, kind, limit: SERVICE_ROW_LIMIT, splitVersion: false },
        signal,
      ),
    appId !== null && serviceId !== null,
  );
  const rows = query.data;
  const row = useMemo(() => serviceRowOf(rows, serviceId), [rows, serviceId]);
  return { row, query };
}

/** The SQL list of the raw window (null range: nothing to ask). */
export function useWindowSqlRows(
  appId: number | null,
  window: StatsRange | null,
  kind: StatsKind,
  enabled: boolean,
): StatsQueryResult<SqlStats[]> {
  const range = window ?? DISABLED_RANGE;
  return useStatsQuery<SqlStats[]>(
    statsKey('sql', {
      appId,
      range,
      kind,
      extra: { sort: null, limit: SQL_ROW_LIMIT, db: null },
    }),
    (signal) =>
      listSqlStats({ appId: appId ?? 0, range, kind, limit: SQL_ROW_LIMIT, dbId: null }, signal),
    enabled && appId !== null && window !== null,
  );
}

/** The latency histogram of the service's XLog points in the raw window. */
export function useLatencyHistogram(
  appId: number | null,
  serviceId: string | null,
  window: StatsRange | null,
  kind: StatsKind,
): StatsQueryResult<LatencyHistogram> {
  const range = window ?? DISABLED_RANGE;
  return useStatsQuery<LatencyHistogram>(
    statsKey('service-latency', { appId, range, kind, extra: { serviceId } }),
    async (signal) => {
      const points = await fetchXLogPoints(
        appId ?? 0,
        {
          from: formatInstant(range.from),
          to: formatInstant(range.to),
          ...(kind === 'HTTP' ? {} : { kind }),
          service: [serviceId ?? ''],
          limit: HISTOGRAM_POINT_LIMIT,
        },
        signal,
      );
      return {
        data: latencyHistogram(points.data, points.meta, HISTOGRAM_POINT_LIMIT),
        meta: points.meta,
      };
    },
    appId !== null && serviceId !== null && window !== null,
  );
}

export type RepresentativeRows = Readonly<Record<RepresentativeKind, TransactionSearchRow[]>>;

/** The search bodies of the representative transactions (the typical one needs a p50). */
export function representativeRequests(
  serviceId: string,
  window: StatsRange,
  kind: StatsKind,
  p50: number | null,
): Partial<Record<RepresentativeKind, TransactionSearchRequest>> {
  const base = {
    from: formatInstant(window.from),
    to: formatInstant(window.to),
    kind,
    limit: REPRESENTATIVE_LIMIT,
  };
  const out: Partial<Record<RepresentativeKind, TransactionSearchRequest>> = {
    slowest: { ...base, filters: { service_id: [serviceId] }, sort: 'elapsed_ms:desc' },
    error: { ...base, filters: { service_id: [serviceId], error: true }, sort: 'ts:desc' },
  };
  const near = nearP50(p50);
  if (near !== null) {
    out.typical = {
      ...base,
      filters: { service_id: [serviceId], error: false, min_ms: near.minMs, max_ms: near.maxMs },
      sort: 'ts:desc',
    };
  }
  return out;
}

/** The representative transactions (asked only while `enabled`: the tab is open). */
export function useRepresentativeTx(
  appId: number | null,
  serviceId: string | null,
  window: StatsRange | null,
  kind: StatsKind,
  p50: number | null,
  enabled: boolean,
): StatsQueryResult<RepresentativeRows> {
  const range = window ?? DISABLED_RANGE;
  const roundedP50 = p50 === null ? null : Math.round(p50);
  return useStatsQuery<RepresentativeRows>(
    statsKey('service-representative', {
      appId,
      range,
      kind,
      extra: { serviceId, p50: roundedP50 },
    }),
    async (signal) => {
      const requests = representativeRequests(serviceId ?? '', range, kind, roundedP50);
      const kinds: RepresentativeKind[] = ['slowest', 'error', 'typical'];
      const answers = await Promise.all(
        kinds.map((which) => {
          const body = requests[which];
          return body === undefined
            ? Promise.resolve(null)
            : searchTransactions({ appId: appId ?? 0, body }, signal);
        }),
      );
      const rows = (index: number): TransactionSearchRow[] => answers[index]?.data ?? [];
      return {
        data: { slowest: rows(0), error: rows(1), typical: rows(2) },
        meta: answers[0]?.meta ?? { request_id: '', generated_at: formatInstant(Date.now()) },
      };
    },
    enabled && appId !== null && serviceId !== null && window !== null,
  );
}
