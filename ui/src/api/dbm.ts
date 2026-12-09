// SPDX-License-Identifier: Apache-2.0
//
// Database monitoring API (docs/14 §4.26, docs/21 §8, ADR-0011 C-306): the collection state of a
// database (`GET /databases/{entityId}/monitoring`) and the stage-2 reads under
// `/databases/{entityId}/dbm/...` (overview, top queries, query detail, samples, plans, activity
// snapshots, blocking, waits, settings, deadlocks, recommendations, calling services, stored
// procedures), the list summary, the setup SQL and the APM links, all through the generated client
// and the generated `Dbm*` types (docs/api/openapi.yaml → generated/schema.ts). A field the server
// renames or drops fails the type check, not the screen.
//
// What this module adds to the generated types:
//   - date-time fields arrive as epoch ms (charts and durations work in ms; a past snapshot reads
//     the same at any time);
//   - an answer whose top level is not the documented list or object (or misses a list the screen
//     draws) is an `invalid_response` ApiError, shown as an error state, never a half-drawn panel;
//   - reads with a shorter range limit than the global time range (samples and snapshots 24 h,
//     blocking, waits and procedures 15 days, deadlocks 30 days, setting history 400 days) read the
//     newest part of the range that fits and say so (`clamped`), instead of a 400.
// Every collected string (SQL text, user, application, client address, wait event, plan document,
// names, session ids) is Untrusted in the generated types: render it with SafeText or CodeBlock
// only. The cache keys of these reads live in this file only.
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf, type ResponseMeta } from './client';
import { ApiError } from './errors';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

/**
 * The contract's own forms (date-times as ISO strings), for test fixtures that answer as the
 * server does; the screens use the read models below.
 */
export type DbmWire = Pick<
  Schemas,
  | 'MonitoringView'
  | 'InstanceView'
  | 'ItemView'
  | 'DbmOverview'
  | 'DbmQueryRow'
  | 'DbmQueryDetail'
  | 'DbmPlanSummary'
  | 'DbmPlan'
  | 'DbmSample'
  | 'DbmActivity'
  | 'DbmSnapshot'
  | 'DbmBlocking'
  | 'DbmWaits'
  | 'DbmDeadlock'
  | 'DbmRecommendation'
  | 'DbmProcedure'
  | 'DbmInstallSql'
  | 'DbmSummary'
  | 'DbmSqlLink'
>;

export type MonitoringView = Schemas['MonitoringView'];
export type MonitoringInstanceView = Schemas['InstanceView'];
export type MonitoringItemView = Schemas['ItemView'];

/** A time range (epoch ms). */
export interface DbmRange {
  readonly from: number;
  readonly to: number;
}

export const dbmKeys = {
  all: () => ['dbm'] as const,
  monitoring: (entityId: string) => ['dbm', 'monitoring', entityId] as const,
  read: (entityId: string, what: string, params: Readonly<Record<string, string>>) =>
    ['dbm', entityId, what, params] as const,
  summary: (ids: readonly string[], range: DbmRange) =>
    ['dbm', 'summary', ids.join(','), range.from, range.to] as const,
  installSql: (params: Readonly<Record<string, string>>) => ['dbm', 'install-sql', params] as const,
  links: (appId: number, sqlIds: readonly string[]) =>
    ['dbm', 'links', appId, sqlIds.join(',')] as const,
};

// ---------------------------------------------------------------------------------------------
// Collection state
// ---------------------------------------------------------------------------------------------

/** `GET /databases/{entityId}/monitoring`: the collection state of a database's instances. */
export async function getDatabaseMonitoring(
  entityId: string,
  signal?: AbortSignal,
): Promise<Enveloped<MonitoringView>> {
  return unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/monitoring', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/monitoring', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
}

/** The collection state of one database (null id: nothing to read); refreshed every minute. */
export function useDatabaseMonitoring(
  entityId: string | null,
  enabled = true,
): UseQueryResult<Enveloped<MonitoringView>> {
  return useQuery({
    queryKey: dbmKeys.monitoring(entityId ?? ''),
    queryFn: ({ signal }) => {
      if (entityId === null) {
        throw new Error('no database');
      }
      return getDatabaseMonitoring(entityId, signal);
    },
    enabled: enabled && entityId !== null,
    staleTime: 30_000,
    refetchInterval: 60_000,
  });
}

// ---------------------------------------------------------------------------------------------
// The answers as the screens read them: the generated types with date-times as epoch ms
// ---------------------------------------------------------------------------------------------

export type DbmSummaryRow = Schemas['DbmSummary'];
export type DbmTotals = Schemas['DbmTotals'];
export type DbmOverview = Omit<Schemas['DbmOverview'], 'buckets'> & { readonly buckets: number[] };
export type DbmQueryRow = Schemas['DbmQueryRow'];
export type DbmQuerySeries = Schemas['DbmQuerySeries'];
export type DbmBreakdown = Schemas['DbmBreakdown'];
export type DbmQueryService = Schemas['DbmServiceLink'];
export type DbmPlanRef = Omit<Schemas['DbmPlanSummary'], 'first_seen' | 'last_seen'> & {
  readonly first_seen: number;
  readonly last_seen: number;
};
export type DbmQueryDetail = Omit<
  Schemas['DbmQueryDetail'],
  'buckets' | 'first_seen' | 'last_seen' | 'plans'
> & {
  readonly buckets: number[];
  readonly first_seen: number | null;
  readonly last_seen: number | null;
  readonly plans: DbmPlanRef[];
};
/** One sampled session (a query's samples, a snapshot's sessions). */
export type DbmSample = Omit<Schemas['DbmSample'], 'ts'> & { readonly ts: number };
export type DbmSessionService = Schemas['DbmSessionService'];
export type DbmSnapshotRef = Omit<Schemas['DbmSnapshot'], 'ts'> & { readonly ts: number };
export type DbmTreeNode = Schemas['DbmTreeNode'];
export type DbmActivity = Omit<Schemas['DbmActivity'], 'snapshot' | 'sessions'> & {
  readonly snapshot: DbmSnapshotRef | null;
  readonly sessions: DbmSample[];
};
export type DbmPlanNode = Schemas['DbmNode'];
export type DbmPlan = Omit<Schemas['DbmPlan'], 'last_seen'> & { readonly last_seen: number };
export type DbmRootBlocker = Omit<Schemas['DbmRootBlocker'], 'first_seen' | 'last_seen'> & {
  readonly first_seen: number;
  readonly last_seen: number;
};
export type DbmBlocking = Omit<Schemas['DbmBlocking'], 'buckets' | 'root_blockers'> & {
  readonly buckets: number[];
  readonly root_blockers: DbmRootBlocker[];
};
export type DbmWaits = Omit<Schemas['DbmWaits'], 'buckets'> & { readonly buckets: number[] };
export type DbmSetting = Omit<Schemas['DbmSetting'], 'value_changed_at'> & {
  readonly value_changed_at: number | null;
};
export type DbmSettingChange = Omit<Schemas['DbmSettingChange'], 'changed_at'> & {
  readonly changed_at: number;
};
export type DbmDeadlockProcess = Schemas['DbmDeadlockProcess'];
export type DbmDeadlock = Omit<Schemas['DbmDeadlock'], 'ts'> & { readonly ts: number };
export type DbmRecommendation = Schemas['DbmRecommendation'];
export type DbmRecommendationKind = DbmRecommendation['kind'];
export type DbmCallingService = Schemas['DbmCallingService'];
export type DbmProcedure = Schemas['DbmProcedure'];
export type DbmInstallSql = Schemas['DbmInstallSql'];
export type DbmInstallStep = Schemas['DbmInstallStep'];
export type DbmLinkRow = Schemas['DbmSqlLink'];

/** The recommendation kinds of the server (DbmRecommendation.kind), in the tab's order. */
export const DBM_RECOMMENDATION_KINDS = [
  'high_impact_blocker',
  'long_running',
  'query_regression',
  'missing_index',
  'many_rows',
  'temp_spill',
  'unused_index',
  'duplicate_index',
] as const satisfies readonly DbmRecommendationKind[];

/** A checked answer with its meta. */
export interface DbmAnswer<T> {
  readonly data: T;
  /** The server cut the list at its limit (meta.truncated). */
  readonly truncated: boolean;
  /**
   * The range the read covered, when shorter than the one asked for: the newest part of the range
   * that fits the read's limit (null when the whole range was read or the read has no range).
   */
  readonly clamped: DbmRange | null;
  readonly meta: ResponseMeta | null;
}

// ---------------------------------------------------------------------------------------------
// Range limits of the reads (DbmController: @ArgosLimits rangeMax)
// ---------------------------------------------------------------------------------------------

const HOUR = 3_600_000;
const DAY = 24 * HOUR;

/** The longest range each read accepts; longer ranges read their newest part. */
export const DBM_RANGE_MAX = {
  samples: DAY,
  snapshots: DAY,
  blocking: 15 * DAY,
  waits: 15 * DAY,
  procedures: 15 * DAY,
  deadlocks: 30 * DAY,
  settingsHistory: 400 * DAY,
} as const;

/** The newest part of `range` no longer than `max` (the same range when it fits). */
export function clampRange(range: DbmRange, max: number): DbmRange {
  return range.to - range.from > max ? { from: range.to - max, to: range.to } : range;
}

// ---------------------------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------------------------

/** Lists in the query string as one comma-separated value (`entity_ids=a,b`, the short form). */
const COMMA_LISTS = { array: { style: 'form', explode: false } } as const;

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

function rangeQuery(range: DbmRange): { from: string; to: string } {
  return { from: iso(range.from), to: iso(range.to) };
}

/** A date-time of the contract as epoch ms. */
function ms(value: string): number {
  return Date.parse(value);
}

/** A nullable date-time as epoch ms (null when absent or unreadable). */
function msOrNull(value: string | null | undefined): number | null {
  if (value === null || value === undefined) {
    return null;
  }
  const parsed = Date.parse(value);
  return Number.isFinite(parsed) ? parsed : null;
}

function times(values: readonly string[]): number[] {
  return values.map(ms);
}

function invalid(): ApiError {
  return new ApiError({
    kind: 'invalid_response',
    status: 200,
    code: 'invalid_response',
    message: 'The response does not match the database monitoring API',
  });
}

/** The list of an answer (an answer that is not a list is invalid). */
function listOf<T>(answer: Enveloped<T[]>): T[] {
  const data: unknown = answer.data;
  if (!Array.isArray(data)) {
    throw invalid();
  }
  return data as T[];
}

/** The object of an answer; the named fields must be lists (what the screen iterates). */
function objectOf<T extends object>(answer: Enveloped<T>, lists: readonly (keyof T)[]): T {
  const data: unknown = answer.data;
  if (typeof data !== 'object' || data === null || Array.isArray(data)) {
    throw invalid();
  }
  const record = data as Record<PropertyKey, unknown>;
  for (const key of lists) {
    if (!Array.isArray(record[key])) {
      throw invalid();
    }
  }
  return data as T;
}

function answerOf<T>(
  meta: ResponseMeta | null | undefined,
  data: T,
  clamped: DbmRange | null = null,
): DbmAnswer<T> {
  return { data, truncated: meta?.truncated === true, clamped, meta: meta ?? null };
}

/** The range a clamped read covered, or null when it is the asked range. */
function clampedOf(asked: DbmRange, read: DbmRange): DbmRange | null {
  return read.from === asked.from && read.to === asked.to ? null : read;
}

function sampleOf(sample: Schemas['DbmSample']): DbmSample {
  return { ...sample, ts: ms(sample.ts) };
}

function planRefOf(plan: Schemas['DbmPlanSummary']): DbmPlanRef {
  return { ...plan, first_seen: ms(plan.first_seen), last_seen: ms(plan.last_seen) };
}

// ---------------------------------------------------------------------------------------------
// Reads
// ---------------------------------------------------------------------------------------------

/** `GET /databases/dbm/summary`: the list columns of up to 200 databases. */
export async function getDbmSummary(
  ids: readonly string[],
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmSummaryRow[]>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/summary', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/summary', {
      params: { query: { entity_ids: ids.slice(0, 200), ...rangeQuery(range) } },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer));
}

export async function getDbmOverview(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmOverview>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/overview', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/overview', {
      params: { path: { entityId }, query: rangeQuery(range) },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, [
    'buckets',
    'blocked_sessions',
    'calls_per_second',
    'avg_latency_ms',
    'rows_per_second',
    'errors_per_second',
    'connections_used',
    'connections_max',
  ]);
  return answerOf(answer.meta, { ...data, buckets: times(data.buckets) });
}

export interface DbmQueryParams {
  /** `field:asc|desc` of total_time_ms, calls, avg_ms, rows, errors. */
  readonly sort?: string;
  readonly database?: string | null;
  readonly user?: string | null;
  readonly search?: string | null;
}

export async function getDbmQueries(
  entityId: string,
  range: DbmRange,
  params: DbmQueryParams,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmQueryRow[]>> {
  const query: {
    from: string;
    to: string;
    limit: number;
    sort?: string;
    database?: string;
    user?: string;
    search?: string;
  } = { ...rangeQuery(range), limit: 200 };
  if (params.sort !== undefined && params.sort !== '') {
    query.sort = params.sort;
  }
  if (params.database !== undefined && params.database !== null && params.database !== '') {
    query.database = params.database;
  }
  if (params.user !== undefined && params.user !== null && params.user !== '') {
    query.user = params.user;
  }
  if (params.search !== undefined && params.search !== null && params.search !== '') {
    query.search = params.search;
  }
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/queries', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/queries', {
      params: { path: { entityId }, query },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer));
}

export async function getDbmQuery(
  entityId: string,
  signature: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmQueryDetail>> {
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/queries/{signature}', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/queries/{signature}', {
      params: { path: { entityId, signature }, query: rangeQuery(range) },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['buckets', 'breakdown', 'plans', 'services']);
  return answerOf(answer.meta, {
    ...data,
    buckets: times(data.buckets),
    first_seen: msOrNull(data.first_seen),
    last_seen: msOrNull(data.last_seen),
    plans: data.plans.map(planRefOf),
  });
}

export async function getDbmQuerySamples(
  entityId: string,
  signature: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmSample[]>> {
  const read = clampRange(range, DBM_RANGE_MAX.samples);
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/queries/{signature}/samples', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/queries/{signature}/samples', {
      params: { path: { entityId, signature }, query: { ...rangeQuery(read), limit: 200 } },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer).map(sampleOf), clampedOf(range, read));
}

export async function getDbmPlan(
  entityId: string,
  planSignature: string,
  signature: string,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmPlan>> {
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/plans/{planSignature}', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/plans/{planSignature}', {
      params: { path: { entityId, planSignature }, query: { signature } },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['nodes']);
  return answerOf(answer.meta, { ...data, last_seen: ms(data.last_seen) });
}

/** The snapshot at `at` (epoch ms), or the newest one (null). */
export async function getDbmActivity(
  entityId: string,
  at: number | null,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmActivity>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/activity', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/activity', {
      params: { path: { entityId }, query: at === null ? {} : { at: iso(at) } },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['sessions', 'blocking_tree']);
  return answerOf(answer.meta, {
    ...data,
    snapshot: data.snapshot === null ? null : { ...data.snapshot, ts: ms(data.snapshot.ts) },
    sessions: data.sessions.map(sampleOf),
  });
}

export async function getDbmSnapshots(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmSnapshotRef[]>> {
  const read = clampRange(range, DBM_RANGE_MAX.snapshots);
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/activity/snapshots', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/activity/snapshots', {
      params: { path: { entityId }, query: { ...rangeQuery(read), limit: 1000 } },
      ...signalOf(signal),
    }),
  );
  return answerOf(
    answer.meta,
    listOf(answer).map((s) => ({ ...s, ts: ms(s.ts) })),
    clampedOf(range, read),
  );
}

export async function getDbmBlocking(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmBlocking>> {
  const read = clampRange(range, DBM_RANGE_MAX.blocking);
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/blocking', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/blocking', {
      params: { path: { entityId }, query: rangeQuery(read) },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, [
    'buckets',
    'blocked_sessions',
    'blocking_duration_max_seconds',
    'root_blockers',
    'waiting_queries',
  ]);
  return answerOf(
    answer.meta,
    {
      ...data,
      buckets: times(data.buckets),
      root_blockers: data.root_blockers.map((b) => ({
        ...b,
        first_seen: ms(b.first_seen),
        last_seen: ms(b.last_seen),
      })),
    },
    clampedOf(range, read),
  );
}

export async function getDbmWaits(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmWaits>> {
  const read = clampRange(range, DBM_RANGE_MAX.waits);
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/waits', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/waits', {
      params: { path: { entityId }, query: rangeQuery(read) },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['buckets', 'groups', 'events', 'queries']);
  return answerOf(answer.meta, { ...data, buckets: times(data.buckets) }, clampedOf(range, read));
}

/** Every setting (the screen tells changed from default itself, docs/21 §1). */
export async function getDbmSettings(
  entityId: string,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmSetting[]>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/settings', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/settings', {
      params: { path: { entityId }, query: { changed: false } },
      ...signalOf(signal),
    }),
  );
  return answerOf(
    answer.meta,
    listOf(answer).map((s) => ({ ...s, value_changed_at: msOrNull(s.value_changed_at) })),
  );
}

export async function getDbmSettingsHistory(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmSettingChange[]>> {
  const read = clampRange(range, DBM_RANGE_MAX.settingsHistory);
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/settings/history', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/settings/history', {
      params: { path: { entityId }, query: rangeQuery(read) },
      ...signalOf(signal),
    }),
  );
  return answerOf(
    answer.meta,
    listOf(answer).map((c) => ({ ...c, changed_at: ms(c.changed_at) })),
    clampedOf(range, read),
  );
}

export async function getDbmDeadlocks(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmDeadlock[]>> {
  const read = clampRange(range, DBM_RANGE_MAX.deadlocks);
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/deadlocks', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/deadlocks', {
      params: { path: { entityId }, query: { ...rangeQuery(read), limit: 200 } },
      ...signalOf(signal),
    }),
  );
  return answerOf(
    answer.meta,
    listOf(answer).map((d) => ({ ...d, ts: ms(d.ts) })),
    clampedOf(range, read),
  );
}

/** One deadlock with its masked report. */
export async function getDbmDeadlock(
  entityId: string,
  deadlockId: string,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmDeadlock>> {
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/deadlocks/{deadlockId}', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/deadlocks/{deadlockId}', {
      params: { path: { entityId, deadlockId } },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['processes']);
  return answerOf(answer.meta, { ...data, ts: ms(data.ts) });
}

export async function getDbmRecommendations(
  entityId: string,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmRecommendation[]>> {
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/recommendations', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/recommendations', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer));
}

export async function getDbmServices(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmCallingService[]>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/services', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/services', {
      params: { path: { entityId }, query: rangeQuery(range) },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer));
}

/** SQL Server stored procedures, functions and triggers as whole modules (docs/21 §1). */
export async function getDbmProcedures(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmProcedure[]>> {
  const read = clampRange(range, DBM_RANGE_MAX.procedures);
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/procedures', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/procedures', {
      params: {
        path: { entityId },
        query: { ...rangeQuery(read), sort: 'total_time_ms:desc', limit: 200 },
      },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer), clampedOf(range, read));
}

export interface InstallSqlParams {
  readonly vendor: string;
  readonly variant?: string | null;
  /** major[.minor] (the server's form: 16, 9.6, 8.0, 16 for SQL Server 2022, 19 for 19c). */
  readonly version?: string | null;
}

export async function getInstallSql(
  params: InstallSqlParams,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmInstallSql>> {
  const query: { vendor: string; variant?: string; version?: string } = {
    vendor: params.vendor,
  };
  if (params.variant !== undefined && params.variant !== null && params.variant !== '') {
    query.variant = params.variant;
  }
  if (params.version !== undefined && params.version !== null && params.version !== '') {
    query.version = params.version;
  }
  const answer = await unwrap<EnvelopeOf<'/api/v1/admin/integrations/install-sql', 'get'>>(
    api().client.GET('/api/v1/admin/integrations/install-sql', {
      params: { query },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, objectOf(answer, ['steps', 'notes']));
}

export async function getDbmLinks(
  appId: number,
  sqlIds: readonly string[],
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmLinkRow[]>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/apps/{appId}/sql/dbm-links', 'get'>>(
    api().client.GET('/api/v1/apps/{appId}/sql/dbm-links', {
      params: { path: { appId }, query: { sql_ids: sqlIds.slice(0, 200) } },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer));
}

// ---------------------------------------------------------------------------------------------
// Hooks
// ---------------------------------------------------------------------------------------------

/** One stage-2 read of a database; refetches every `refetchMs` when given ("now" mode). */
export function useDbmRead<T>(
  entityId: string | null,
  what: string,
  params: Readonly<Record<string, string>>,
  read: (entityId: string, signal: AbortSignal) => Promise<DbmAnswer<T>>,
  options: { readonly enabled?: boolean; readonly refetchMs?: number | false } = {},
): UseQueryResult<DbmAnswer<T>> {
  return useQuery({
    queryKey: dbmKeys.read(entityId ?? '', what, params),
    queryFn: ({ signal }) => {
      if (entityId === null) {
        throw new Error('no database');
      }
      return read(entityId, signal);
    },
    enabled: (options.enabled ?? true) && entityId !== null,
    placeholderData: keepPreviousData,
    retry: false,
    staleTime: 5_000,
    ...(options.refetchMs === undefined || options.refetchMs === false
      ? {}
      : { refetchInterval: options.refetchMs, refetchIntervalInBackground: false }),
  });
}

/** The list summary of up to 200 databases (empty ids: nothing to read). */
export function useDbmSummary(
  ids: readonly string[],
  range: DbmRange,
  enabled = true,
): UseQueryResult<DbmAnswer<DbmSummaryRow[]>> {
  return useQuery({
    queryKey: dbmKeys.summary(ids, range),
    queryFn: ({ signal }) => getDbmSummary(ids, range, signal),
    enabled: enabled && ids.length > 0,
    placeholderData: keepPreviousData,
    retry: false,
    staleTime: 30_000,
  });
}

/** The setup SQL of an engine (administrators). */
export function useInstallSql(
  params: InstallSqlParams | null,
): UseQueryResult<DbmAnswer<DbmInstallSql>> {
  const key: Record<string, string> = {};
  if (params !== null) {
    key.vendor = params.vendor;
    key.variant = params.variant ?? '';
    key.version = params.version ?? '';
  }
  return useQuery({
    queryKey: dbmKeys.installSql(key),
    queryFn: ({ signal }) => {
      if (params === null) {
        throw new Error('no vendor');
      }
      return getInstallSql(params, signal);
    },
    enabled: params !== null,
    retry: false,
    staleTime: 300_000,
  });
}

/** The DB query pages of an application's SQL ids (APM links; empty ids: nothing to read). */
export function useDbmLinks(
  appId: number | null,
  sqlIds: readonly string[],
): UseQueryResult<DbmAnswer<DbmLinkRow[]>> {
  const ids = [...new Set(sqlIds)].sort().slice(0, 200);
  return useQuery({
    queryKey: dbmKeys.links(appId ?? 0, ids),
    queryFn: ({ signal }) => {
      if (appId === null) {
        throw new Error('no app');
      }
      return getDbmLinks(appId, ids, signal);
    },
    enabled: appId !== null && ids.length > 0,
    retry: false,
    staleTime: 300_000,
  });
}
