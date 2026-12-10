// SPDX-License-Identifier: Apache-2.0
//
// Database analysis API (docs/26 §2.1.4 to §2.1.6, §2.2 to §2.4, docs/14 §4.27, ADR-0011 C-326):
// the changes and events of every monitored database in scope, the stored recommendations, the
// day summary, the period comparison and the plan changes (`/databases/dbm/fleet/{events,
// recommendations,analysis/*}`), and the additions to one database (the most blocked snapshot of a
// range, the previous period of its queries, a query's blocking history, a session's neighbouring
// snapshots, the calling applications' JDBC pools) and to one active transaction (its database
// sessions). Date-times arrive as epoch ms. Every collected string (names, statements, users,
// applications, schema and index names) is Untrusted in the generated types: render it with
// SafeText or CodeBlock only (SEC-131). A database the caller may not see is in no row, count or
// total of these answers (SEC-134).
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf, type ResponseMeta } from './client';
import type { DbmRange, DbmSample } from './dbm';
import { scopeKey, scopeQuery, type DbmFleetScope } from './dbmFleet';
import { ApiError } from './errors';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

/** The contract's own forms (ISO date-times), for fixtures that answer as the server does. */
export type DbmAnalysisWire = Pick<
  Schemas,
  | 'DbmFleetEvents'
  | 'DbmFleetEvent'
  | 'DbmFleetRecommendations'
  | 'DbmFleetRecommendation'
  | 'DbmDaySummary'
  | 'DbmMostBlocked'
  | 'DbmPeriodCompare'
  | 'DbmFleetPlanChanges'
  | 'DbmPreviousPeriod'
  | 'DbmQueryBlocking'
  | 'DbmSessionAround'
  | 'DbmCallingJdbc'
  | 'DbmActiveDbSessions'
>;

export type DbmFleetEventType = Schemas['DbmFleetEvent']['type'];
export const DBM_FLEET_EVENT_TYPES: readonly DbmFleetEventType[] = [
  'role_change',
  'plan_cost_change',
  'aws_event',
  'setting_change',
  'deadlock',
  'collection_status',
  'deploy',
  'alert',
];
export type DbmSeverity = Schemas['DbmFleetEvent']['severity'];
export const DBM_SEVERITIES: readonly DbmSeverity[] = ['critical', 'warning', 'info'];

export type DbmFleetEvent = Omit<Schemas['DbmFleetEvent'], 'ts'> & { readonly ts: number };
export type DbmFleetEventBucket = Omit<Schemas['DbmFleetEventBucket'], 'ts'> & {
  readonly ts: number;
};
export type DbmFleetEvents = Omit<Schemas['DbmFleetEvents'], 'items' | 'density'> & {
  readonly items: DbmFleetEvent[];
  readonly density: DbmFleetEventBucket[];
};
export type DbmFleetRecommendation = Omit<
  Schemas['DbmFleetRecommendation'],
  'first_seen' | 'last_seen' | 'resolved_at'
> & {
  readonly first_seen: number;
  readonly last_seen: number;
  readonly resolved_at: number | null;
};
export type DbmFleetRecommendations = Omit<Schemas['DbmFleetRecommendations'], 'items'> & {
  readonly items: DbmFleetRecommendation[];
};
export type DbmDayDatabase = Schemas['DbmDayDatabase'];
export type DbmDaySummary = Omit<Schemas['DbmDaySummary'], 'hours' | 'peak'> & {
  readonly hours: number[];
  readonly peak:
    (Omit<NonNullable<Schemas['DbmDaySummary']['peak']>, 'ts'> & { ts: number }) | null;
};
export type DbmSnapshotAt = Omit<NonNullable<Schemas['DbmMostBlocked']['snapshot']>, 'ts'> & {
  readonly ts: number;
};
export type DbmMostBlocked = Omit<Schemas['DbmMostBlocked'], 'snapshot'> & {
  readonly snapshot: DbmSnapshotAt | null;
};
export type DbmQueryChange = Schemas['DbmQueryChange'];
export type DbmLoadChange = Schemas['DbmLoadChange'];
export type DbmAppChange = Schemas['DbmAppChange'];
export type DbmPeriodCompare = Omit<Schemas['DbmPeriodCompare'], 'base_from' | 'base_to'> & {
  readonly base_from: number;
  readonly base_to: number;
};
export type DbmFleetPlanSide = Schemas['DbmFleetPlanSide'];
export type DbmFleetPlanChange = Omit<Schemas['DbmFleetPlanChange'], 'changed_at'> & {
  readonly changed_at: number;
};
export type DbmFleetPlanChanges = Omit<Schemas['DbmFleetPlanChanges'], 'items'> & {
  readonly items: DbmFleetPlanChange[];
};
export type DbmPreviousQuery = Schemas['DbmPreviousQuery'];
export type DbmPreviousPeriod = Omit<Schemas['DbmPreviousPeriod'], 'from' | 'to'> & {
  readonly from: number;
  readonly to: number;
};
export type DbmBlockingSide = Omit<Schemas['DbmBlockingSide'], 'last_seen'> & {
  readonly last_seen: number | null;
};
export type DbmBlockingCounterpart = Omit<Schemas['DbmBlockingCounterpart'], 'last_seen'> & {
  readonly last_seen: number;
};
export type DbmBlockingEpisode = Omit<Schemas['DbmBlockingEpisode'], 'ts'> & {
  readonly ts: number;
};
export type DbmQueryBlocking = Omit<
  Schemas['DbmQueryBlocking'],
  'blocked' | 'blocking' | 'counterparts' | 'episodes'
> & {
  readonly blocked: DbmBlockingSide;
  readonly blocking: DbmBlockingSide;
  readonly counterparts: DbmBlockingCounterpart[];
  readonly episodes: DbmBlockingEpisode[];
};
export interface DbmBlockedSession {
  readonly depth: number;
  readonly session: DbmSample;
}
export type DbmSessionAround = Omit<
  Schemas['DbmSessionAround'],
  'at' | 'snapshot_ts' | 'samples' | 'blockers' | 'blocked'
> & {
  readonly at: number;
  readonly snapshot_ts: number | null;
  readonly samples: DbmSample[];
  readonly blockers: DbmSample[];
  readonly blocked: DbmBlockedSession[];
};
export type DbmJdbcPool = Schemas['DbmJdbcPool'];
export type DbmJdbcIssues = Omit<Schemas['DbmJdbcIssues'], 'from' | 'to'> & {
  readonly from: number;
  readonly to: number;
};
export type DbmCallingJdbc = Omit<Schemas['DbmCallingJdbc'], 'issues'> & {
  readonly issues: DbmJdbcIssues | null;
};
export type DbmActiveStatus = Schemas['DbmActiveDbSessions']['status'];
export interface DbmMatchedSession {
  readonly match: Schemas['DbmMatchedSession']['match'];
  readonly session: DbmSample;
}
export type DbmActiveDbSessions = Omit<
  Schemas['DbmActiveDbSessions'],
  'snapshot_ts' | 'sessions'
> & {
  readonly snapshot_ts: number | null;
  readonly sessions: DbmMatchedSession[];
};

/** The stored recommendation state filter (`state=`). */
export type DbmRecommendationState = 'open' | 'resolved' | 'all';

/** A checked answer with its meta. */
export interface DbmAnalysisAnswer<T> {
  readonly data: T;
  /** The server cut the list at its limit (meta.truncated). */
  readonly truncated: boolean;
  readonly meta: ResponseMeta | null;
}

// ---------------------------------------------------------------------------------------------
// Limits of the reads (DbmAnalysisController)
// ---------------------------------------------------------------------------------------------

const HOUR = 3_600_000;
const DAY = 24 * HOUR;

/** The longest range each read accepts; longer ranges read their newest part. */
export const DBM_ANALYSIS_RANGE_MAX = {
  events: 30 * DAY,
  day: DAY,
  compare: 7 * DAY,
  planChanges: 30 * DAY,
  mostBlocked: DAY,
  previous: 15 * DAY,
  blocking: 15 * DAY,
  jdbc: 90 * DAY,
} as const;

/** Rows of the events list asked for (the server's limit is 1,000). */
export const DBM_EVENTS_LIMIT = 1_000;

/** Databases of the day summary (the server reads at most 10). */
export const DBM_DAY_DATABASES_MAX = 10;

/** The newest part of `range` no longer than `max` (the same range when it fits). */
export function newestPart(range: DbmRange, max: number): DbmRange {
  return range.to - range.from > max ? { from: range.to - max, to: range.to } : range;
}

export const dbmAnalysisKeys = {
  all: () => ['dbm-analysis'] as const,
  read: (what: string, params: Readonly<Record<string, string>>) =>
    ['dbm-analysis', what, params] as const,
};

// ---------------------------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------------------------

const COMMA_LISTS = { array: { style: 'form', explode: false } } as const;

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

function iso(value: number): string {
  return new Date(value).toISOString();
}

function ms(value: string): number {
  return Date.parse(value);
}

function msOrNull(value: string | null | undefined): number | null {
  if (value === null || value === undefined) {
    return null;
  }
  const parsed = Date.parse(value);
  return Number.isFinite(parsed) ? parsed : null;
}

function invalid(): ApiError {
  return new ApiError({
    kind: 'invalid_response',
    status: 200,
    code: 'invalid_response',
    message: 'The response does not match the database analysis API',
  });
}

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

function listOf<T>(answer: Enveloped<T[]>): T[] {
  const data: unknown = answer.data;
  if (!Array.isArray(data)) {
    throw invalid();
  }
  return data as T[];
}

function answerOf<T>(meta: ResponseMeta | null | undefined, data: T): DbmAnalysisAnswer<T> {
  return { data, truncated: meta?.truncated === true, meta: meta ?? null };
}

function sampleOf(sample: Schemas['DbmSample']): DbmSample {
  return { ...sample, ts: ms(sample.ts) };
}

function rangeQuery(range: DbmRange): { from: string; to: string } {
  return { from: iso(range.from), to: iso(range.to) };
}

/** A stored recommendation with its times as epoch ms. */
export function recommendationOf(r: Schemas['DbmFleetRecommendation']): DbmFleetRecommendation {
  return {
    ...r,
    first_seen: ms(r.first_seen),
    last_seen: ms(r.last_seen),
    resolved_at: msOrNull(r.resolved_at),
  };
}

// ---------------------------------------------------------------------------------------------
// Fleet reads
// ---------------------------------------------------------------------------------------------

export interface DbmFleetEventParams {
  readonly type?: readonly string[];
  readonly severity?: readonly string[];
  readonly limit?: number;
}

/** `GET /databases/dbm/fleet/events`: changes and events of the scope, latest first. */
export async function getDbmFleetEvents(
  scope: DbmFleetScope,
  range: DbmRange,
  params: DbmFleetEventParams,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmFleetEvents>> {
  const read = newestPart(range, DBM_ANALYSIS_RANGE_MAX.events);
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/events', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/events', {
      params: {
        query: {
          ...rangeQuery(read),
          ...(params.type !== undefined && params.type.length > 0
            ? { type: params.type.join(',') }
            : {}),
          ...(params.severity !== undefined && params.severity.length > 0
            ? { severity: params.severity.join(',') }
            : {}),
          ...(params.limit === undefined ? {} : { limit: params.limit }),
          ...scopeQuery(scope),
        },
      },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['items', 'density']);
  return answerOf(answer.meta, {
    ...data,
    items: data.items.map((e) => ({ ...e, ts: ms(e.ts) })),
    density: data.density.map((b) => ({ ...b, ts: ms(b.ts) })),
  });
}

export interface DbmFleetRecommendationParams {
  readonly kind?: readonly string[];
  readonly severity?: readonly string[];
  readonly state?: DbmRecommendationState;
  readonly limit?: number;
}

/** `GET /databases/dbm/fleet/recommendations`: the stored recommendations of the scope. */
export async function getDbmFleetRecommendations(
  scope: DbmFleetScope,
  params: DbmFleetRecommendationParams,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmFleetRecommendations>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/recommendations', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/recommendations', {
      params: {
        query: {
          ...(params.kind !== undefined && params.kind.length > 0
            ? { kind: params.kind.join(',') }
            : {}),
          ...(params.severity !== undefined && params.severity.length > 0
            ? { severity: params.severity.join(',') }
            : {}),
          ...(params.state === undefined ? {} : { state: params.state }),
          ...(params.limit === undefined ? {} : { limit: params.limit }),
          ...scopeQuery(scope),
        },
      },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['items']);
  return answerOf(answer.meta, { ...data, items: data.items.map(recommendationOf) });
}

/** `GET /databases/dbm/fleet/analysis/day`: hourly load of up to 10 databases. */
export async function getDbmDaySummary(
  scope: DbmFleetScope,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmDaySummary>> {
  const read = newestPart(range, DBM_ANALYSIS_RANGE_MAX.day);
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/analysis/day', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/analysis/day', {
      params: { query: { ...rangeQuery(read), ...scopeQuery(scope) } },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['databases', 'hours', 'series']);
  return answerOf(answer.meta, {
    ...data,
    hours: data.hours.map(ms),
    peak: data.peak === null ? null : { ...data.peak, ts: ms(data.peak.ts) },
  });
}

/** `GET /databases/dbm/fleet/analysis/compare`: the current range against a base range. */
export async function getDbmPeriodCompare(
  scope: DbmFleetScope,
  range: DbmRange,
  base: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmPeriodCompare>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/analysis/compare', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/analysis/compare', {
      params: {
        query: {
          ...rangeQuery(range),
          base_from: iso(base.from),
          base_to: iso(base.to),
          ...scopeQuery(scope),
        },
      },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['databases', 'load', 'queries', 'apps']);
  return answerOf(answer.meta, {
    ...data,
    base_from: ms(data.base_from),
    base_to: ms(data.base_to),
  });
}

/** `GET /databases/dbm/fleet/analysis/plan-changes`: queries whose plan changed in the range. */
export async function getDbmFleetPlanChanges(
  scope: DbmFleetScope,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmFleetPlanChanges>> {
  const read = newestPart(range, DBM_ANALYSIS_RANGE_MAX.planChanges);
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/dbm/fleet/analysis/plan-changes', 'get'>
  >(
    api().client.GET('/api/v1/databases/dbm/fleet/analysis/plan-changes', {
      params: { query: { ...rangeQuery(read), ...scopeQuery(scope) } },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['items']);
  return answerOf(answer.meta, {
    ...data,
    items: data.items.map((c) => ({ ...c, changed_at: ms(c.changed_at) })),
  });
}

// ---------------------------------------------------------------------------------------------
// One database
// ---------------------------------------------------------------------------------------------

/** `GET /databases/{entityId}/dbm/recommendations`: live findings with their stored history. */
export async function getDbmStoredRecommendations(
  entityId: string,
  state: DbmRecommendationState,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmFleetRecommendationLike[]>> {
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/recommendations', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/recommendations', {
      params: { path: { entityId }, query: { state } },
      ...signalOf(signal),
    }),
  );
  return answerOf(
    answer.meta,
    listOf(answer).map((r) => ({
      ...r,
      first_seen: msOrNull(r.first_seen),
      last_seen: msOrNull(r.last_seen),
      resolved_at: msOrNull(r.resolved_at),
    })),
  );
}

/** A recommendation of one database with its stored first and last sighting (epoch ms). */
export type DbmFleetRecommendationLike = Omit<
  Schemas['DbmRecommendation'],
  'first_seen' | 'last_seen' | 'resolved_at'
> & {
  readonly first_seen: number | null;
  readonly last_seen: number | null;
  readonly resolved_at: number | null;
};

/** `GET /databases/{entityId}/dbm/activity/most-blocked`: the snapshot with most blocked. */
export async function getDbmMostBlocked(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmMostBlocked>> {
  const read = newestPart(range, DBM_ANALYSIS_RANGE_MAX.mostBlocked);
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/activity/most-blocked', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/activity/most-blocked', {
      params: { path: { entityId }, query: rangeQuery(read) },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, []);
  return answerOf(answer.meta, {
    ...data,
    snapshot: data.snapshot === null ? null : { ...data.snapshot, ts: ms(data.snapshot.ts) },
  });
}

/** `GET /databases/{entityId}/dbm/queries/previous`: the same queries in the period before. */
export async function getDbmQueriesPrevious(
  entityId: string,
  range: DbmRange,
  signatures: readonly string[],
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmPreviousPeriod>> {
  const read = newestPart(range, DBM_ANALYSIS_RANGE_MAX.previous);
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/queries/previous', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/queries/previous', {
      params: {
        path: { entityId },
        query: { ...rangeQuery(read), signature: [...signatures.slice(0, 200)] },
      },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['queries']);
  return answerOf(answer.meta, { ...data, from: ms(data.from), to: ms(data.to) });
}

/** `GET /databases/{entityId}/dbm/queries/{signature}/blocking`: who it blocked, who blocked it. */
export async function getDbmQueryBlocking(
  entityId: string,
  signature: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmQueryBlocking>> {
  const read = newestPart(range, DBM_ANALYSIS_RANGE_MAX.blocking);
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/queries/{signature}/blocking', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/queries/{signature}/blocking', {
      params: { path: { entityId, signature }, query: rangeQuery(read) },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['counterparts', 'episodes']);
  return answerOf(answer.meta, {
    ...data,
    blocked: { ...data.blocked, last_seen: msOrNull(data.blocked.last_seen) },
    blocking: { ...data.blocking, last_seen: msOrNull(data.blocking.last_seen) },
    counterparts: data.counterparts.map((c) => ({ ...c, last_seen: ms(c.last_seen) })),
    episodes: data.episodes.map((e) => ({ ...e, ts: ms(e.ts) })),
  });
}

/** `GET /databases/{entityId}/dbm/sessions/{sessionId}/around`: ±1 minute and the lock chain. */
export async function getDbmSessionAround(
  entityId: string,
  sessionId: string,
  at: number,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmSessionAround>> {
  const answer = await unwrap<
    EnvelopeOf<'/api/v1/databases/{entityId}/dbm/sessions/{sessionId}/around', 'get'>
  >(
    api().client.GET('/api/v1/databases/{entityId}/dbm/sessions/{sessionId}/around', {
      params: { path: { entityId, sessionId }, query: { at: iso(at) } },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['samples', 'blockers', 'blocked']);
  return answerOf(answer.meta, {
    ...data,
    at: ms(data.at),
    snapshot_ts: msOrNull(data.snapshot_ts),
    samples: data.samples.map(sampleOf),
    blockers: data.blockers.map(sampleOf),
    blocked: data.blocked.map((b) => ({ depth: b.depth, session: sampleOf(b.session) })),
  });
}

/** `GET /databases/{entityId}/dbm/services/jdbc`: the calling applications' JDBC pools. */
export async function getDbmCallingJdbc(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmCallingJdbc[]>> {
  const read = newestPart(range, DBM_ANALYSIS_RANGE_MAX.jdbc);
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/services/jdbc', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/services/jdbc', {
      params: { path: { entityId }, query: rangeQuery(read) },
      ...signalOf(signal),
    }),
  );
  return answerOf(
    answer.meta,
    listOf(answer).map((a) => ({
      ...a,
      issues:
        a.issues === null ? null : { ...a.issues, from: ms(a.issues.from), to: ms(a.issues.to) },
    })),
  );
}

/** `GET /apps/{appId}/active/{txId}/db-sessions`: the database sessions of an active SQL step. */
export async function getActiveDbSessions(
  appId: number,
  txId: string,
  instance: number,
  signal?: AbortSignal,
): Promise<DbmAnalysisAnswer<DbmActiveDbSessions>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/apps/{appId}/active/{txId}/db-sessions', 'get'>>(
    api().client.GET('/api/v1/apps/{appId}/active/{txId}/db-sessions', {
      params: { path: { appId, txId }, query: { instance } },
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['sessions']);
  return answerOf(answer.meta, {
    ...data,
    snapshot_ts: msOrNull(data.snapshot_ts),
    sessions: data.sessions.map((s) => ({ match: s.match, session: sampleOf(s.session) })),
  });
}

// ---------------------------------------------------------------------------------------------
// Hooks
// ---------------------------------------------------------------------------------------------

function rangeKey(range: DbmRange): Record<string, string> {
  return { from: String(range.from), to: String(range.to) };
}

export function useDbmFleetEvents(
  scope: DbmFleetScope,
  range: DbmRange,
  params: DbmFleetEventParams,
  enabled = true,
): UseQueryResult<DbmAnalysisAnswer<DbmFleetEvents>> {
  return useQuery({
    queryKey: dbmAnalysisKeys.read('events', {
      ...scopeKey(scope),
      ...rangeKey(range),
      type: (params.type ?? []).join(','),
      severity: (params.severity ?? []).join(','),
      limit: String(params.limit ?? ''),
    }),
    queryFn: ({ signal }) => getDbmFleetEvents(scope, range, params, signal),
    enabled,
    staleTime: 30_000,
    placeholderData: keepPreviousData,
  });
}

export function useDbmFleetRecommendations(
  scope: DbmFleetScope,
  params: DbmFleetRecommendationParams,
  enabled = true,
): UseQueryResult<DbmAnalysisAnswer<DbmFleetRecommendations>> {
  return useQuery({
    queryKey: dbmAnalysisKeys.read('recommendations', {
      ...scopeKey(scope),
      kind: (params.kind ?? []).join(','),
      severity: (params.severity ?? []).join(','),
      state: params.state ?? '',
      limit: String(params.limit ?? ''),
    }),
    queryFn: ({ signal }) => getDbmFleetRecommendations(scope, params, signal),
    enabled,
    staleTime: 60_000,
    refetchInterval: 300_000,
    placeholderData: keepPreviousData,
  });
}

export function useDbmDaySummary(
  scope: DbmFleetScope,
  range: DbmRange,
  enabled = true,
): UseQueryResult<DbmAnalysisAnswer<DbmDaySummary>> {
  return useQuery({
    queryKey: dbmAnalysisKeys.read('day', { ...scopeKey(scope), ...rangeKey(range) }),
    queryFn: ({ signal }) => getDbmDaySummary(scope, range, signal),
    enabled,
    staleTime: 60_000,
    placeholderData: keepPreviousData,
  });
}

export function useDbmPeriodCompare(
  scope: DbmFleetScope,
  range: DbmRange,
  base: DbmRange,
  enabled = true,
): UseQueryResult<DbmAnalysisAnswer<DbmPeriodCompare>> {
  return useQuery({
    queryKey: dbmAnalysisKeys.read('compare', {
      ...scopeKey(scope),
      ...rangeKey(range),
      base_from: String(base.from),
      base_to: String(base.to),
    }),
    queryFn: ({ signal }) => getDbmPeriodCompare(scope, range, base, signal),
    enabled,
    staleTime: 60_000,
    placeholderData: keepPreviousData,
  });
}

export function useDbmFleetPlanChanges(
  scope: DbmFleetScope,
  range: DbmRange,
  enabled = true,
): UseQueryResult<DbmAnalysisAnswer<DbmFleetPlanChanges>> {
  return useQuery({
    queryKey: dbmAnalysisKeys.read('plan-changes', { ...scopeKey(scope), ...rangeKey(range) }),
    queryFn: ({ signal }) => getDbmFleetPlanChanges(scope, range, signal),
    enabled,
    staleTime: 60_000,
    placeholderData: keepPreviousData,
  });
}

/** A read of one database (null id or `enabled` false: nothing to read). */
export function useDbmAnalysisRead<T>(
  entityId: string | null,
  what: string,
  params: Readonly<Record<string, string>>,
  read: (entityId: string, signal: AbortSignal) => Promise<DbmAnalysisAnswer<T>>,
  enabled = true,
): UseQueryResult<DbmAnalysisAnswer<T>> {
  return useQuery({
    queryKey: dbmAnalysisKeys.read(what, { entity: entityId ?? '', ...params }),
    queryFn: ({ signal }) => {
      if (entityId === null) {
        throw new Error('no database');
      }
      return read(entityId, signal);
    },
    enabled: enabled && entityId !== null,
    retry: false,
    staleTime: 30_000,
    placeholderData: keepPreviousData,
  });
}

/** The database sessions of an active SQL step (read once a row asks for it). */
export function useActiveDbSessions(
  appId: number,
  txId: string | null,
  instance: number | null,
): UseQueryResult<DbmAnalysisAnswer<DbmActiveDbSessions>> {
  return useQuery({
    queryKey: dbmAnalysisKeys.read('active-db', {
      app: String(appId),
      tx: txId ?? '',
      instance: String(instance ?? ''),
    }),
    queryFn: ({ signal }) => {
      if (txId === null || instance === null) {
        throw new Error('no transaction');
      }
      return getActiveDbSessions(appId, txId, instance, signal);
    },
    enabled: txId !== null && instance !== null,
    retry: false,
    staleTime: 5_000,
  });
}
