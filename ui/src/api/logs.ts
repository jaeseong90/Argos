// SPDX-License-Identifier: Apache-2.0
//
// Collected log lines (docs/14 §4.20, ADR-0010 C-280 (7), ADR-0011 C-340): the search with keyset
// paging, the level histogram, the loggers of a range, the lines of a trace and the server CSV
// export, of one application (`/apps/{appId}/logs/*`) or of every application and host the caller
// may see (`/logs/*`, with the source, host and file filters and the facets of a range). Every
// text of a row is collected data (Untrusted): render it with SafeText or as a text node, never as
// markup (SEC-60).
import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import { exportCsv, type SaveFileEnvironment } from './exportCsv';
import type { components } from './generated/schema';

export type LogRow = components['schemas']['LogRow'];
export type LogSearchRequest = components['schemas']['LogSearchRequest'];
export type LogSearchFilters = components['schemas']['LogSearchFilters'];
export type LogHistogram = components['schemas']['LogHistogram'];
export type LogHistogramBucket = components['schemas']['LogHistogramBucket'];
export type LogLogger = components['schemas']['LogLogger'];
export type LogFacets = components['schemas']['LogFacets'];
export type LogFacetHost = components['schemas']['LogFacetHost'];
export type LogFacetValue = components['schemas']['LogFacetValue'];

/**
 * The sources the screen names (docs/27 §3.3.10): the Java agent, files of a `--log` without a
 * name, nginx access and error logs and the system journal. A `--log <glob>=<name>` source is
 * shown by its name.
 */
export const KNOWN_LOG_SOURCES = ['java', 'file', 'nginx', 'nginx_error', 'journald'] as const;
export type KnownLogSource = (typeof KNOWN_LOG_SOURCES)[number];

/** Whether `source` is one of the sources the screen has a name for. */
export function isKnownLogSource(source: string): source is KnownLogSource {
  return (KNOWN_LOG_SOURCES as readonly string[]).includes(source);
}

/** A source name the server accepts (HostAgentConfigRenderer.LOG_SOURCE, plus the reserved ones). */
export const LOG_SOURCE_PATTERN = /^[a-z][a-z0-9_.-]{0,31}$/;

/** Longest file path prefix of the filter (the server keeps 255 characters of a path). */
export const LOG_FILE_PREFIX_MAX = 255;

/** The levels the agent collects, most severe first (DEBUG and TRACE are never collected). */
export const LOG_LEVELS = ['ERROR', 'WARN', 'INFO'] as const;
export type LogLevelName = (typeof LOG_LEVELS)[number];

/** Rows of one page (the server allows 500). */
export const LOG_PAGE_LIMIT = 200;

/** The text search modes of the API: whole words (indexed) or anywhere (bounded). */
export type LogMatch = 'token' | 'substring';

/** The screen's conditions, as the request body carries them. */
export interface LogQuery {
  /**
   * The application of an application's screen (`/apps/{appId}/logs/*`), or null for the lines of
   * every application and host the caller may see (`/logs/*`).
   */
  readonly appId: number | null;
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
  /** Sources (`java`, `nginx`, a `--log` name, ...); none: every source. */
  readonly sources?: readonly string[] | undefined;
  /** Host entities (unsigned decimals); only with `appId` null (the application path refuses it). */
  readonly hostEntityIds?: readonly string[] | undefined;
  /** File path prefix (lines of the host agent). */
  readonly file?: string | undefined;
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
  if (query.sources !== undefined && query.sources.length > 0) {
    filters.source = [...query.sources];
  }
  if (query.appId === null && query.hostEntityIds !== undefined && query.hostEntityIds.length > 0) {
    filters.host_entity_id = [...query.hostEntityIds];
  }
  const file = nonBlank(query.file);
  if (file !== undefined) {
    filters.file = file;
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

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** One page of the search, newest first. */
export async function searchLogs(
  query: LogQuery,
  cursor?: string,
  signal?: AbortSignal,
): Promise<Enveloped<LogRow[]>> {
  const body = logRequest(query, cursor, LOG_PAGE_LIMIT);
  if (query.appId === null) {
    return unwrap<EnvelopeOf<'/api/v1/logs/search', 'post'>>(
      api().client.POST('/api/v1/logs/search', { body, ...signalOf(signal) }),
    );
  }
  return unwrap<EnvelopeOf<'/api/v1/apps/{appId}/logs/search', 'post'>>(
    api().client.POST('/api/v1/apps/{appId}/logs/search', {
      params: { path: { appId: query.appId } },
      body,
      ...signalOf(signal),
    }),
  );
}

/** Lines per level over time for the same conditions. */
export async function logHistogram(
  query: LogQuery,
  signal?: AbortSignal,
): Promise<Enveloped<LogHistogram>> {
  const body = logRequest(query);
  if (query.appId === null) {
    return unwrap<EnvelopeOf<'/api/v1/logs/histogram', 'post'>>(
      api().client.POST('/api/v1/logs/histogram', { body, ...signalOf(signal) }),
    );
  }
  return unwrap<EnvelopeOf<'/api/v1/apps/{appId}/logs/histogram', 'post'>>(
    api().client.POST('/api/v1/apps/{appId}/logs/histogram', {
      params: { path: { appId: query.appId } },
      body,
      ...signalOf(signal),
    }),
  );
}

/**
 * The sources, hosts and files of a range over every application and host the caller may see,
 * most lines first (at most 200 each; `truncated` when the server read only the largest).
 */
export async function logFacets(
  from: number,
  to: number,
  signal?: AbortSignal,
): Promise<Enveloped<LogFacets>> {
  return unwrap<EnvelopeOf<'/api/v1/logs/facets', 'get'>>(
    api().client.GET('/api/v1/logs/facets', {
      params: { query: { from: iso(from), to: iso(to) } },
      ...signalOf(signal),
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
  if (query.appId === null) {
    // The operation has no path parameters; CsvRequest still names a `path` member (typed never
    // for a path-less operation), so none is given.
    return exportCsv(
      'post',
      '/api/v1/logs/export',
      { path: undefined as never, body: logRequest(query) },
      env,
    );
  }
  return exportCsv(
    'post',
    '/api/v1/apps/{appId}/logs/export',
    { path: { appId: query.appId }, body: logRequest(query) },
    env,
  );
}
