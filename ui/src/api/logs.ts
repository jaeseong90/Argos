// SPDX-License-Identifier: Apache-2.0
//
// Collected application log lines (docs/14 §4.20, ADR-0010 C-280 (7)): the search with keyset
// paging, the level histogram, the loggers of a range, the lines of a trace and the server CSV
// export. Every text of a row is collected data (Untrusted): render it with SafeText or as a text
// node, never as markup (SEC-60).
import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import { exportCsv, type SaveFileEnvironment } from './exportCsv';
import type { components } from './generated/schema';

export type LogRow = components['schemas']['LogRow'];
export type LogSearchRequest = components['schemas']['LogSearchRequest'];
export type LogSearchFilters = components['schemas']['LogSearchFilters'];
export type LogHistogram = components['schemas']['LogHistogram'];
export type LogHistogramBucket = components['schemas']['LogHistogramBucket'];
export type LogLogger = components['schemas']['LogLogger'];

/** The levels the agent collects, most severe first (DEBUG and TRACE are never collected). */
export const LOG_LEVELS = ['ERROR', 'WARN', 'INFO'] as const;
export type LogLevelName = (typeof LOG_LEVELS)[number];

/** Rows of one page (the server allows 500). */
export const LOG_PAGE_LIMIT = 200;

/** The text search modes of the API: whole words (indexed) or anywhere (bounded). */
export type LogMatch = 'token' | 'substring';

/** The screen's conditions, as the request body carries them. */
export interface LogQuery {
  readonly appId: number;
  readonly from: number;
  readonly to: number;
  readonly env?: string | undefined;
  readonly instanceIds?: readonly number[] | undefined;
  readonly levels?: readonly LogLevelName[] | undefined;
  readonly logger?: string | undefined;
  readonly q?: string | undefined;
  readonly match?: LogMatch | undefined;
  readonly txId?: string | undefined;
  readonly traceId?: string | undefined;
}

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

function nonBlank(value: string | undefined): string | undefined {
  if (value === undefined) {
    return undefined;
  }
  const trimmed = value.trim();
  return trimmed === '' ? undefined : trimmed;
}

/** The request body of a query (cursor and limit for a page). */
export function logRequest(query: LogQuery, cursor?: string, limit?: number): LogSearchRequest {
  const filters: LogSearchFilters = {};
  const env = nonBlank(query.env);
  if (env !== undefined) {
    filters.env = env;
  }
  if (query.instanceIds !== undefined && query.instanceIds.length > 0) {
    filters.instance_id = [...query.instanceIds];
  }
  if (query.levels !== undefined && query.levels.length > 0 && query.levels.length < 3) {
    filters.level = [...query.levels];
  }
  const logger = nonBlank(query.logger);
  if (logger !== undefined) {
    filters.logger = logger;
  }
  const q = nonBlank(query.q);
  if (q !== undefined) {
    filters.q = q;
    filters.match = query.match ?? 'token';
  }
  if (query.txId !== undefined) {
    filters.tx_id = query.txId;
  }
  if (query.traceId !== undefined) {
    filters.trace_id = query.traceId;
  }
  const body: LogSearchRequest = { from: iso(query.from), to: iso(query.to), filters };
  if (cursor !== undefined) {
    body.cursor = cursor;
  }
  if (limit !== undefined) {
    body.limit = limit;
  }
  return body;
}

/** One page of the search, newest first. */
export async function searchLogs(
  query: LogQuery,
  cursor?: string,
  signal?: AbortSignal,
): Promise<Enveloped<LogRow[]>> {
  return unwrap<EnvelopeOf<'/api/v1/apps/{appId}/logs/search', 'post'>>(
    api().client.POST('/api/v1/apps/{appId}/logs/search', {
      params: { path: { appId: query.appId } },
      body: logRequest(query, cursor, LOG_PAGE_LIMIT),
      ...(signal === undefined ? {} : { signal }),
    }),
  );
}

/** Lines per level over time for the same conditions. */
export async function logHistogram(
  query: LogQuery,
  signal?: AbortSignal,
): Promise<Enveloped<LogHistogram>> {
  return unwrap<EnvelopeOf<'/api/v1/apps/{appId}/logs/histogram', 'post'>>(
    api().client.POST('/api/v1/apps/{appId}/logs/histogram', {
      params: { path: { appId: query.appId } },
      body: logRequest(query),
      ...(signal === undefined ? {} : { signal }),
    }),
  );
}

/** The loggers of the range, most lines first (the logger filter's suggestions). */
export async function listLoggers(
  appId: number,
  from: number,
  to: number,
  signal?: AbortSignal,
): Promise<Enveloped<LogLogger[]>> {
  return unwrap<EnvelopeOf<'/api/v1/apps/{appId}/logs/loggers', 'get'>>(
    api().client.GET('/api/v1/apps/{appId}/logs/loggers', {
      params: { path: { appId }, query: { from: iso(from), to: iso(to) } },
      ...(signal === undefined ? {} : { signal }),
    }),
  );
}

/** The lines of a trace in every application the user may see, oldest first. */
export async function traceLogs(
  traceId: string,
  from: number,
  to: number,
  signal?: AbortSignal,
): Promise<Enveloped<LogRow[]>> {
  return unwrap<EnvelopeOf<'/api/v1/traces/{traceId}/logs', 'get'>>(
    api().client.GET('/api/v1/traces/{traceId}/logs', {
      params: { path: { traceId }, query: { from: iso(from), to: iso(to) } },
      ...(signal === undefined ? {} : { signal }),
    }),
  );
}

/** The server CSV of the conditions (audited by the server, at most 10,000 lines). */
export async function exportLogsCsv(query: LogQuery, env?: SaveFileEnvironment): Promise<string> {
  return exportCsv(
    'post',
    '/api/v1/apps/{appId}/logs/export',
    { path: { appId: query.appId }, body: logRequest(query) },
    env,
  );
}
