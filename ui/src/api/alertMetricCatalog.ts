// SPDX-License-Identifier: Apache-2.0
//
// The generic metric catalog as the alert rule editor's metric query picker needs it (docs/14
// §4.13, ADR-0011 C-295 (3)): metric names (`GET /api/v1/metrics/names`), the tag and label keys
// of one metric (`/tag-keys`) and the values of one key (`/tag-values`). Only series of entities
// the caller may see count (the server's MetricCatalog).
//
// Until these operations are in the generated contract (docs/api/openapi.yaml → generated/
// schema.ts, regenerated at integration) the calls go through the shared transport (CSRF, 401
// refresh) and every answer is checked with zod: an answer of another form is an
// `invalid_response` ApiError shown as an error state.
//
// Names, keys and values are collected text (series labels, entity tags): Untrusted, rendered as
// text only (SEC-60).
import { z } from '../app/zod';

import { api } from './client';
import { ApiError, networkError, toApiError } from './errors';
import { untrusted, type Untrusted } from './untrusted';

/** Names, keys or values one suggestion request asks for (the editor shows at most this many). */
export const CATALOG_SUGGESTIONS = 50;

const Text = z.string().max(512);

const NameDto = z.object({
  name: Text,
  kind: z.string().max(16),
  unit: z.string().max(64).nullable().optional(),
  entity_kind: z.string().max(16),
  series_count: z.number().nonnegative(),
});

const TagKeyDto = z.object({ key: z.string().max(64), reserved: z.boolean() });

const Envelope = z.object({ data: z.unknown() });

/** A metric name of the catalog. */
export interface CatalogMetric {
  readonly name: Untrusted;
  readonly kind: string;
  readonly unit: string | null;
  readonly entityKind: string;
  readonly seriesCount: number;
}

/** A tag or label key of a metric (reserved: an entity tag such as env or db_instance). */
export interface CatalogTagKey {
  readonly key: Untrusted;
  readonly reserved: boolean;
}

export const alertMetricCatalogKeys = {
  all: () => ['alert-metric-catalog'] as const,
  names: (prefix: string) => ['alert-metric-catalog', 'names', prefix] as const,
  tagKeys: (name: string) => ['alert-metric-catalog', 'tag-keys', name] as const,
  tagValues: (name: string, key: string, prefix: string) =>
    ['alert-metric-catalog', 'tag-values', name, key, prefix] as const,
} as const;

function invalid(status: number): ApiError {
  return new ApiError({
    kind: 'invalid_response',
    status,
    code: 'invalid_response',
    message: 'The response does not have the documented form',
  });
}

async function get<T extends z.ZodType>(
  path: string,
  query: URLSearchParams,
  schema: T,
  signal?: AbortSignal,
): Promise<z.infer<T>> {
  const runtime = api();
  const request = new Request(runtime.transport.url(`${path}?${query.toString()}`), {
    method: 'GET',
    credentials: 'include',
    headers: { Accept: 'application/json' },
    ...(signal === undefined ? {} : { signal }),
  });
  let response: Response;
  try {
    response = await runtime.transport.fetch(request);
  } catch (error) {
    if (error instanceof DOMException && error.name === 'AbortError') {
      throw error;
    }
    throw networkError();
  }
  let body: unknown;
  try {
    body = await response.json();
  } catch {
    body = null;
  }
  if (!response.ok) {
    throw toApiError(response, body);
  }
  const envelope = Envelope.safeParse(body);
  if (!envelope.success) {
    throw invalid(response.status);
  }
  const data = schema.safeParse(envelope.data.data);
  if (!data.success) {
    throw invalid(response.status);
  }
  return data.data;
}

/** `GET /metrics/names`: names starting with `prefix` (empty: all), at most 50. */
export async function listCatalogMetrics(
  prefix: string,
  signal?: AbortSignal,
): Promise<readonly CatalogMetric[]> {
  const query = new URLSearchParams({ limit: String(CATALOG_SUGGESTIONS) });
  if (prefix !== '') {
    query.set('prefix', prefix);
  }
  const rows = await get('/api/v1/metrics/names', query, z.array(NameDto).max(1_000), signal);
  return rows.map((row) => ({
    name: untrusted(row.name),
    kind: row.kind,
    unit: row.unit ?? null,
    entityKind: row.entity_kind,
    seriesCount: row.series_count,
  }));
}

/** `GET /metrics/tag-keys`: the label and reserved tag keys seen on the series of `name`. */
export async function listCatalogTagKeys(
  name: string,
  signal?: AbortSignal,
): Promise<readonly CatalogTagKey[]> {
  const rows = await get(
    '/api/v1/metrics/tag-keys',
    new URLSearchParams({ name }),
    z.array(TagKeyDto).max(1_000),
    signal,
  );
  return rows.map((row) => ({ key: untrusted(row.key), reserved: row.reserved }));
}

/** `GET /metrics/tag-values`: values of `key` among the series of `name`, at most 50. */
export async function listCatalogTagValues(
  name: string,
  key: string,
  prefix: string,
  signal?: AbortSignal,
): Promise<readonly Untrusted[]> {
  const query = new URLSearchParams({ name, key, limit: String(CATALOG_SUGGESTIONS) });
  if (prefix !== '') {
    query.set('prefix', prefix);
  }
  const rows = await get('/api/v1/metrics/tag-values', query, z.array(Text).max(1_000), signal);
  return rows.map((value) => untrusted(value));
}
