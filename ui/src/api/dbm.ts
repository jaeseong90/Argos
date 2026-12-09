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
  | 'DbmQueryGroup'
  | 'DbmSampleExplorer'
  | 'DbmCluster'
  | 'DbmClusterMember'
  | 'DbmEvent'
  | 'DbmDeadlockGraph'
  | 'DbmCallingService'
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
export type DbmCallingService = Omit<Schemas['DbmCallingService'], 'last_deploy'> & {
  readonly last_deploy: DbmCallingServiceDeploy | null;
};
export type DbmProcedure = Schemas['DbmProcedure'];
export type DbmInstallSql = Schemas['DbmInstallSql'];
export type DbmInstallStep = Schemas['DbmInstallStep'];
export type DbmLinkRow = Schemas['DbmSqlLink'];
export type DbmQueryGroup = Schemas['DbmQueryGroup'];
export type DbmDeadlockGraph = Schemas['DbmDeadlockGraph'];
export type DbmDeadlockGraphProcess = Schemas['DbmDeadlockGraphProcess'];
export type DbmDeadlockGraphResource = Schemas['DbmDeadlockGraphResource'];
export type DbmCallingServiceDeploy = Omit<Schemas['DbmCallingServiceDeploy'], 'ts'> & {
  readonly ts: number;
};
/** A role a database instance plays in its cluster or replication (ADR-0011 C-323). */
export type DbmReplicationRole = NonNullable<Schemas['DbmSummary']['replication_role']>;
/** One event of a database: a role change (failover), a plan cost change, a cloud event. */
/**
 * A database event (role change, plan cost change, cloud event; ADR-0011 C-323). `type` is kept
 * open: a kind the screen does not know yet is listed by its name, never dropped. `category` and
 * `message` come with cloud events (RDS events of the AWS integration).
 */
export type DbmEvent = Omit<Schemas['DbmEvent'], 'ts' | 'type'> & {
  readonly ts: number;
  readonly type: DbmEventType | (string & {});
};
export type DbmEventType = Schemas['DbmEvent']['type'];
export type DbmClusterMember = Omit<
  Schemas['DbmClusterMember'],
  'role_changed_at' | 'role_seen_at'
> & {
  readonly role_changed_at: number | null;
  readonly role_seen_at: number | null;
};
export type DbmCluster = Omit<Schemas['DbmCluster'], 'members' | 'role_changes'> & {
  readonly members: DbmClusterMember[];
  readonly role_changes: DbmEvent[];
};
export type DbmSampleFacetValue = Schemas['DbmSampleFacetValue'];
export type DbmSampleFacets = Schemas['DbmSampleFacets'];
export type DbmSampleTop = Schemas['DbmSampleTop'];
export type DbmSampleTopValue = Schemas['DbmSampleTopValue'];
export type DbmSampleElapsed = Schemas['DbmSampleElapsed'];
export type DbmSampleSeries = Omit<Schemas['DbmSampleSeries'], 'buckets'> & {
  readonly buckets: number[];
};
export type DbmSampleExplorer = Omit<Schemas['DbmSampleExplorer'], 'samples' | 'series'> & {
  readonly samples: DbmSample[];
  readonly series: DbmSampleSeries;
};

/** The recommendation kinds of the server (DbmRecommendation.kind), in the tab's order. */
export const DBM_RECOMMENDATION_KINDS = [
  'high_impact_blocker',
  'long_running',
  // RDS and Aurora with CloudWatch collection (docs/21 §5.4): a disk running full or saturated.
  'low_storage',
  'disk_queue_depth',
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
  events: 90 * DAY,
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
  /**
   * The grouping keys (`database`, `user`; at most 3 distinct, in order): one row per query and
   * group, the grouping fields set. Empty or absent: no grouping.
   */
  readonly groupBy?: readonly string[];
}

/** The grouping keys of the statistics (`DbmQueryRow.database`, `.user`; docs/21 §1: up to 3). */
export const DBM_QUERY_GROUP_KEYS = ['database', 'user'] as const;
export type DbmQueryGroupKey = (typeof DBM_QUERY_GROUP_KEYS)[number];
/** Most grouping keys the API takes (docs/21 §1 "태그 3개까지 그룹"). */
export const DBM_GROUP_BY_MAX = 3;

/** The `group_by` value of keys (distinct, at most 3), or null for no grouping. */
export function groupByParam(keys: readonly string[] | undefined): string | null {
  const distinct = [...new Set(keys ?? [])].slice(0, DBM_GROUP_BY_MAX);
  return distinct.length === 0 ? null : distinct.join(',');
}

function filterQuery(params: DbmQueryParams): {
  database?: string;
  user?: string;
  search?: string;
} {
  const out: { database?: string; user?: string; search?: string } = {};
  if (params.database !== undefined && params.database !== null && params.database !== '') {
    out.database = params.database;
  }
  if (params.user !== undefined && params.user !== null && params.user !== '') {
    out.user = params.user;
  }
  if (params.search !== undefined && params.search !== null && params.search !== '') {
    out.search = params.search;
  }
  return out;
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
    group_by?: string;
  } = { ...rangeQuery(range), limit: 200, ...filterQuery(params) };
  if (params.sort !== undefined && params.sort !== '') {
    query.sort = params.sort;
  }
  const groupBy = groupByParam(params.groupBy);
  if (groupBy !== null) {
    query.group_by = groupBy;
  }
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/queries', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/queries', {
      params: { path: { entityId }, query },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer));
}

/**
 * `GET /databases/{entityId}/dbm/query-groups`: the queries grouped by up to three keys, each group
 * with its sums, its share of the database time and its top queries (`per_group`), the
 * other-queries group last.
 */
export async function getDbmQueryGroups(
  entityId: string,
  range: DbmRange,
  groupBy: readonly string[],
  params: Omit<DbmQueryParams, 'groupBy'> & { readonly perGroup?: number; readonly limit?: number },
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmQueryGroup[]>> {
  const groups = groupByParam(groupBy);
  if (groups === null) {
    throw new Error('no grouping key');
  }
  const query: {
    from: string;
    to: string;
    group_by: string;
    limit: number;
    per_group: number;
    sort?: string;
    database?: string;
    user?: string;
    search?: string;
  } = {
    ...rangeQuery(range),
    group_by: groups,
    limit: params.limit ?? 20,
    per_group: params.perGroup ?? 5,
    ...filterQuery(params),
  };
  if (params.sort !== undefined && params.sort !== '') {
    query.sort = params.sort;
  }
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/query-groups', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/query-groups', {
      params: { path: { entityId }, query },
      ...signalOf(signal),
    }),
  );
  const rows = listOf(answer);
  for (const group of rows) {
    if (!Array.isArray((group as { top?: unknown }).top)) {
      throw invalid();
    }
  }
  return answerOf(answer.meta, rows);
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
  return answerOf(
    answer.meta,
    listOf(answer).map((s) => ({
      ...s,
      last_deploy: s.last_deploy === null ? null : { ...s.last_deploy, ts: ms(s.last_deploy.ts) },
    })),
  );
}

/** The filters of the sample explorer (docs/21 §1 "샘플 탐색"; null or absent: any value). */
export interface DbmSampleFilters {
  readonly wait_group?: string | null;
  readonly state?: string | null;
  readonly user?: string | null;
  readonly database?: string | null;
  readonly application?: string | null;
  readonly client?: string | null;
  readonly signature?: string | null;
}

/** The facet dimensions of the sample explorer, in the screen's order. */
export const DBM_SAMPLE_DIMENSIONS = [
  'wait_group',
  'state',
  'user',
  'database',
  'application',
  'client',
  'signature',
] as const;
export type DbmSampleDimension = (typeof DBM_SAMPLE_DIMENSIONS)[number];

export interface DbmSampleExplorerParams extends DbmSampleFilters {
  /** The top list's dimension (none: no top list). */
  readonly top?: DbmSampleDimension | null;
  readonly topBy?: 'count' | 'avg_elapsed' | 'max_elapsed';
  readonly sort?: 'ts' | 'elapsed';
  readonly limit?: number;
}

/**
 * `GET /databases/{entityId}/dbm/samples`: the sampled sessions of the range (at most 24 h, the
 * newest part of a longer range) with their facets, the elapsed percentiles, the count series by
 * wait group and an optional top list.
 */
export async function getDbmSampleExplorer(
  entityId: string,
  range: DbmRange,
  params: DbmSampleExplorerParams,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmSampleExplorer>> {
  const read = clampRange(range, DBM_RANGE_MAX.samples);
  const query: Record<string, string | number> = {
    ...rangeQuery(read),
    limit: params.limit ?? 100,
    sort: params.sort ?? 'ts',
  };
  for (const key of DBM_SAMPLE_DIMENSIONS) {
    const value = params[key];
    if (value !== undefined && value !== null && value !== '') {
      query[key] = value;
    }
  }
  if (params.top !== undefined && params.top !== null) {
    query.top = params.top;
    query.top_by = params.topBy ?? 'count';
    query.top_limit = 10;
  }
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/samples', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/samples', {
      params: { path: { entityId }, query },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['samples']);
  const facets: unknown = data.facets;
  const series: unknown = data.series;
  const elapsed: unknown = data.elapsed;
  if (
    typeof facets !== 'object' ||
    facets === null ||
    typeof series !== 'object' ||
    series === null ||
    !Array.isArray((series as { buckets?: unknown }).buckets) ||
    !Array.isArray((series as { counts?: unknown }).counts) ||
    typeof elapsed !== 'object' ||
    elapsed === null
  ) {
    throw invalid();
  }
  for (const key of DBM_SAMPLE_DIMENSIONS) {
    if (!Array.isArray((facets as Record<string, unknown>)[key])) {
      throw invalid();
    }
  }
  if (data.top !== null && !Array.isArray(data.top.values)) {
    throw invalid();
  }
  return answerOf(
    answer.meta,
    {
      ...data,
      samples: data.samples.map(sampleOf),
      series: { ...data.series, buckets: times(data.series.buckets) },
    },
    clampedOf(range, read),
  );
}

function eventOf(event: Schemas['DbmEvent']): DbmEvent {
  return { ...event, ts: ms(event.ts) };
}

/** `GET /databases/{entityId}/dbm/cluster`: the cluster, its members' roles, recent role changes. */
export async function getDbmCluster(
  entityId: string,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmCluster>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/cluster', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/cluster', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['members', 'role_changes']);
  return answerOf(answer.meta, {
    ...data,
    members: data.members.map((m) => ({
      ...m,
      role_changed_at: msOrNull(m.role_changed_at),
      role_seen_at: msOrNull(m.role_seen_at),
    })),
    role_changes: data.role_changes.map(eventOf),
  });
}

/**
 * `GET /databases/{entityId}/dbm/events`: role changes (failovers), plan cost changes and cloud
 * events of the database and its cluster's members, newest first (range at most 90 days).
 */
export async function getDbmEvents(
  entityId: string,
  range: DbmRange,
  type: string | null,
  signal?: AbortSignal,
): Promise<DbmAnswer<DbmEvent[]>> {
  const read = clampRange(range, DBM_RANGE_MAX.events);
  const query: { from: string; to: string; limit: number; type?: string } = {
    ...rangeQuery(read),
    limit: 200,
  };
  if (type !== null && type !== '') {
    query.type = type;
  }
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/events', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/events', {
      params: { path: { entityId }, query },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer).map(eventOf), clampedOf(range, read));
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
