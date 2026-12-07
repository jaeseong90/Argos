// SPDX-License-Identifier: Apache-2.0
//
// The metrics API of the generic metric store (docs/14 §4.24, ADR-0011 C-290, C-295 (2)): 1 to 10
// metric queries over one range (`POST /metrics/query`) and the picker lists (`GET /metrics/names`,
// `/tag-keys`, `/tag-values`). Every call goes through the generated client; the cache keys of
// these queries live in this file only. Names, label keys, tag and label values and group values
// are collected strings (Untrusted): render them with SafeText only.
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

export type MetricQueryRequest = components['schemas']['MetricQueryRequest'];
export type MetricQueryItem = components['schemas']['MetricQueryItem'];
export type MetricQueryResponse = components['schemas']['MetricQueryResponse'];
export type MetricQueryResult = components['schemas']['MetricQueryResult'];
export type MetricQuerySeries = components['schemas']['MetricQuerySeries'];
export type MetricQueryWarning = components['schemas']['MetricQueryWarning'];
export type MetricQueryError = components['schemas']['MetricQueryError'];
export type MetricCatalogName = components['schemas']['MetricCatalogName'];
export type MetricTagKey = components['schemas']['MetricTagKey'];

/** Queries of one request (docs/14 §4.24). */
export const MAX_QUERIES_PER_REQUEST = 10;
/** Filter keys of one query. */
export const MAX_FILTER_KEYS = 20;
/** Values of one filter key. */
export const MAX_FILTER_VALUES = 32;
/** Group-by keys of one query. */
export const MAX_GROUP_BY = 4;
/** Result series of one query (fewer for steps with more than 380 buckets). */
export const MAX_RESULT_SERIES = 500;
/** Names the picker asks for. */
export const CATALOG_NAME_LIMIT = 200;
/** Values the picker asks for. */
export const CATALOG_VALUE_LIMIT = 200;

/** The reserved entity tag keys (MetricTags.RESERVED): filters and groups on entity tags. */
export const RESERVED_TAG_KEYS = [
  'env',
  'team',
  'service',
  'instance',
  'host',
  'db_instance',
  'db_vendor',
  'version',
] as const;

/** Time aggregations (per series within a step). */
export const TIME_AGGREGATIONS = ['avg', 'sum', 'min', 'max', 'last'] as const;
export type TimeAggregation = (typeof TIME_AGGREGATIONS)[number];
/** Space aggregations (across the series of a group). */
export const SPACE_AGGREGATIONS = ['avg', 'sum', 'min', 'max', 'count'] as const;
export type SpaceAggregation = (typeof SPACE_AGGREGATIONS)[number];
/** Time aggregations a counter takes (it carries increases). */
export const COUNTER_TIME_AGGREGATIONS: readonly TimeAggregation[] = ['sum', 'avg'];

/** Steps the API takes (absent: automatic, at most 300 steps). */
export const METRIC_STEPS = [
  '10s',
  '30s',
  '1m',
  '5m',
  '15m',
  '30m',
  '1h',
  '3h',
  '6h',
  '12h',
  '1d',
] as const;
export type MetricStep = (typeof METRIC_STEPS)[number];

/** An absolute query range (epoch ms, [from, to)). */
export interface MetricRange {
  readonly from: number;
  readonly to: number;
}

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

function withSignal(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

// ---------------------------------------------------------------------------------------------
// Cache keys
// ---------------------------------------------------------------------------------------------

/** Cache keys of the metrics queries (all start with 'metrics'). */
export const metricKeys = {
  all: () => ['metrics'] as const,
  query: (body: MetricQueryRequest) => ['metrics', 'query', JSON.stringify(body)] as const,
  names: (prefix: string) => ['metrics', 'names', prefix] as const,
  tagKeys: (name: string) => ['metrics', 'tag-keys', name] as const,
  tagValues: (name: string, key: string, prefix: string) =>
    ['metrics', 'tag-values', name, key, prefix] as const,
};

// ---------------------------------------------------------------------------------------------
// Calls
// ---------------------------------------------------------------------------------------------

/** The request body of queries over a range (an absent step is automatic). */
export function metricRequest(
  range: MetricRange,
  queries: readonly MetricQueryItem[],
  step?: MetricStep,
): MetricQueryRequest {
  const body: MetricQueryRequest = {
    from: iso(range.from),
    to: iso(range.to),
    queries: [...queries],
  };
  if (step !== undefined) {
    body.step = step;
  }
  return body;
}

/** `POST /metrics/query`: one result per query, in request order. */
export async function queryMetrics(
  body: MetricQueryRequest,
  signal?: AbortSignal,
): Promise<Enveloped<MetricQueryResponse>> {
  return unwrap<EnvelopeOf<'/api/v1/metrics/query', 'post'>>(
    api().client.POST('/api/v1/metrics/query', { body, ...withSignal(signal) }),
  );
}

/** `GET /metrics/names`: names starting with `prefix` the caller may see. */
export async function listCatalogNames(
  prefix: string,
  signal?: AbortSignal,
): Promise<Enveloped<MetricCatalogName[]>> {
  return unwrap<EnvelopeOf<'/api/v1/metrics/names', 'get'>>(
    api().client.GET('/api/v1/metrics/names', {
      params: { query: { prefix, limit: CATALOG_NAME_LIMIT } },
      ...withSignal(signal),
    }),
  );
}

/** `GET /metrics/tag-keys`: the reserved tag keys, then the label keys of a metric. */
export async function listTagKeys(
  name: string,
  signal?: AbortSignal,
): Promise<Enveloped<MetricTagKey[]>> {
  return unwrap<EnvelopeOf<'/api/v1/metrics/tag-keys', 'get'>>(
    api().client.GET('/api/v1/metrics/tag-keys', {
      params: { query: { name } },
      ...withSignal(signal),
    }),
  );
}

/** `GET /metrics/tag-values`: the values of a key starting with `prefix`. */
export async function listTagValues(
  name: string,
  key: string,
  prefix: string,
  signal?: AbortSignal,
): Promise<Enveloped<string[]>> {
  return unwrap<EnvelopeOf<'/api/v1/metrics/tag-values', 'get'>>(
    api().client.GET('/api/v1/metrics/tag-values', {
      params: { query: { name, key, prefix, limit: CATALOG_VALUE_LIMIT } },
      ...withSignal(signal),
    }),
  );
}

// ---------------------------------------------------------------------------------------------
// Hooks
// ---------------------------------------------------------------------------------------------

/** The results of a request (null: nothing to run); the previous answer stays while loading. */
export function useMetricQuery(
  body: MetricQueryRequest | null,
  refetchIntervalMs?: number,
): UseQueryResult<Enveloped<MetricQueryResponse>> {
  return useQuery({
    queryKey: body === null ? ['metrics', 'query', null] : metricKeys.query(body),
    queryFn: ({ signal }) => {
      if (body === null) {
        throw new Error('no metric query');
      }
      return queryMetrics(body, signal);
    },
    enabled: body !== null,
    placeholderData: keepPreviousData,
    ...(refetchIntervalMs === undefined ? {} : { refetchInterval: refetchIntervalMs }),
  });
}

/** The metric names starting with `prefix` (the picker). */
export function useCatalogNames(prefix: string): UseQueryResult<Enveloped<MetricCatalogName[]>> {
  return useQuery({
    queryKey: metricKeys.names(prefix),
    queryFn: ({ signal }) => listCatalogNames(prefix, signal),
    placeholderData: keepPreviousData,
    staleTime: 60_000,
  });
}

/** The tag and label keys of a metric (null: none chosen). */
export function useTagKeys(name: string | null): UseQueryResult<Enveloped<MetricTagKey[]>> {
  return useQuery({
    queryKey: metricKeys.tagKeys(name ?? ''),
    queryFn: ({ signal }) => listTagKeys(name ?? '', signal),
    enabled: name !== null && name !== '',
    staleTime: 60_000,
  });
}

/** The values of a key of a metric (null: none chosen). */
export function useTagValues(
  name: string | null,
  key: string | null,
  prefix: string,
): UseQueryResult<Enveloped<string[]>> {
  return useQuery({
    queryKey: metricKeys.tagValues(name ?? '', key ?? '', prefix),
    queryFn: ({ signal }) => listTagValues(name ?? '', key ?? '', prefix, signal),
    enabled: name !== null && name !== '' && key !== null && key !== '',
    placeholderData: keepPreviousData,
    staleTime: 60_000,
  });
}
