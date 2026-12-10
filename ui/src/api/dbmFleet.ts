// SPDX-License-Identifier: Apache-2.0
//
// Database Monitoring area API (docs/26 §2.1 and §2.5, docs/14 §4.27, ADR-0011 C-326): the reads
// that span every monitored database the caller may see (`/databases/dbm/fleet/{status,load,live,
// queries}`) and the plan changes of one database (`/databases/{entityId}/dbm/plan-changes`),
// through the generated client and the generated types. Date-times arrive as epoch ms. Every
// collected string (names, statements, users, applications, clients, session ids) is Untrusted in
// the generated types: render it with SafeText or CodeBlock only (SEC-131). A database the caller
// may not see is in no row, count or total of these answers (SEC-134); the screens only draw them.
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf, type ResponseMeta } from './client';
import type { DbmRange, DbmSample } from './dbm';
import { ApiError } from './errors';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

/** The contract's own forms (ISO date-times), for fixtures that answer as the server does. */
export type DbmFleetWire = Pick<
  Schemas,
  | 'DbmFleetStatus'
  | 'DbmFleetChanges'
  | 'DbmFleetLoad'
  | 'DbmFleetLoadSeries'
  | 'DbmAlertBand'
  | 'DbmFleetLive'
  | 'DbmLiveDatabase'
  | 'DbmLiveSession'
  | 'DbmFleetQueries'
  | 'DbmFleetQuery'
  | 'DbmFleetQueryGroup'
  | 'DbmPlanChange'
  | 'DbmPlanChangePlan'
  | 'DbmFleetSamples'
  | 'DbmFleetSample'
>;

export type DbmFleetStatusKey = 'critical' | 'warning' | 'ok' | 'collection_failed';
export const DBM_FLEET_STATUSES: readonly DbmFleetStatusKey[] = [
  'critical',
  'warning',
  'ok',
  'collection_failed',
];

export type DbmFleetChanges = Omit<Schemas['DbmFleetChanges'], 'from' | 'to'> & {
  readonly from: number;
  readonly to: number;
};
export type DbmFleetStatus = Omit<Schemas['DbmFleetStatus'], 'changes'> & {
  readonly changes: DbmFleetChanges;
};
export type DbmAlertBand = Omit<Schemas['DbmAlertBand'], 'from' | 'to'> & {
  readonly from: number;
  readonly to: number | null;
};
export type DbmFleetLoadSeries = Omit<Schemas['DbmFleetLoadSeries'], 'alert_bands'> & {
  readonly alert_bands: DbmAlertBand[];
};
export type DbmFleetLoad = Omit<Schemas['DbmFleetLoad'], 'buckets' | 'databases'> & {
  readonly buckets: number[];
  readonly databases: DbmFleetLoadSeries[];
};
export type DbmLiveDatabase = Omit<Schemas['DbmLiveDatabase'], 'snapshot_at'> & {
  readonly snapshot_at: number | null;
};
export type DbmLiveSession = Omit<Schemas['DbmLiveSession'], 'snapshot_at'> & {
  readonly snapshot_at: number;
};
export type DbmFleetLive = Omit<
  Schemas['DbmFleetLive'],
  'at' | 'databases' | 'root_blockers' | 'long_running' | 'idle_in_transaction'
> & {
  readonly at: number;
  readonly databases: DbmLiveDatabase[];
  readonly root_blockers: DbmLiveSession[];
  readonly long_running: DbmLiveSession[];
  readonly idle_in_transaction: DbmLiveSession[];
};
export type DbmFleetQueryRow = Schemas['DbmFleetQuery'];
export type DbmFleetQueryGroup = Schemas['DbmFleetQueryGroup'];
export type DbmFleetQueries = Schemas['DbmFleetQueries'];
export type DbmPlanChangePlan = Omit<Schemas['DbmPlanChangePlan'], 'first_seen' | 'last_seen'> & {
  readonly first_seen: number;
  readonly last_seen: number;
};
export type DbmPlanChange = Omit<
  Schemas['DbmPlanChange'],
  'changed_at' | 'before_plan' | 'after_plan' | 'plans'
> & {
  readonly changed_at: number;
  readonly before_plan: DbmPlanChangePlan;
  readonly after_plan: DbmPlanChangePlan;
  readonly plans: DbmPlanChangePlan[];
};

/** One sample of the samples view: its database and the sample (ts in epoch ms). */
export type DbmFleetSample = Omit<Schemas['DbmFleetSample'], 'sample'> & {
  readonly sample: DbmSample;
};
export type DbmFleetSamples = Omit<Schemas['DbmFleetSamples'], 'samples'> & {
  readonly samples: DbmFleetSample[];
};
export type DbmFleetFacetValue = Schemas['DbmFleetFacetValue'];

/** The longest range of the samples view (the samples are read 24 h at most). */
export const FLEET_SAMPLES_RANGE_MAX = 24 * 3_600_000;

/** The scope filter of every fleet read (docs/26 §2.1, DbmFleetScope). */
export interface DbmFleetScope {
  readonly engine?: readonly string[];
  readonly tag?: readonly string[];
  readonly team?: string;
  readonly caller?: number;
  readonly cluster?: string;
  readonly db?: readonly string[];
}

/** A checked answer with its meta. */
export interface DbmFleetAnswer<T> {
  readonly data: T;
  /** More than 500 monitored databases matched the scope (meta.truncated). */
  readonly truncated: boolean;
  readonly meta: ResponseMeta | null;
}

export const dbmFleetKeys = {
  all: () => ['dbm-fleet'] as const,
  read: (what: string, params: Readonly<Record<string, string>>) =>
    ['dbm-fleet', what, params] as const,
  planChanges: (entityId: string, range: DbmRange) =>
    ['dbm-fleet', 'plan-changes', entityId, range.from, range.to] as const,
  alertBands: (entityId: string, range: DbmRange) =>
    ['dbm-fleet', 'alert-bands', entityId, range.from, range.to] as const,
};

/** The longest range of the plan change read (the plan samples are kept 30 days). */
export const PLAN_CHANGES_RANGE_MAX = 30 * 24 * 3_600_000;

/** How far back the live screen's past point may go (the snapshots are kept 15 days). */
export const LIVE_PAST_MAX = 15 * 24 * 3_600_000;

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
    message: 'The response does not match the database monitoring API',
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

function answerOf<T>(meta: ResponseMeta | null | undefined, data: T): DbmFleetAnswer<T> {
  return { data, truncated: meta?.truncated === true, meta: meta ?? null };
}

/** The scope as query parameters (absent keys stay absent). */
export function scopeQuery(scope: DbmFleetScope): {
  engine?: string;
  tag?: string[];
  team?: string;
  caller?: number;
  cluster?: string;
  db?: string[];
} {
  return {
    ...(scope.engine !== undefined && scope.engine.length > 0
      ? { engine: scope.engine.join(',') }
      : {}),
    ...(scope.tag !== undefined && scope.tag.length > 0 ? { tag: [...scope.tag] } : {}),
    ...(scope.team !== undefined ? { team: scope.team } : {}),
    ...(scope.caller !== undefined ? { caller: scope.caller } : {}),
    ...(scope.cluster !== undefined ? { cluster: scope.cluster } : {}),
    ...(scope.db !== undefined && scope.db.length > 0 ? { db: [...scope.db] } : {}),
  };
}

/** A stable cache key part of a scope. */
export function scopeKey(scope: DbmFleetScope): Record<string, string> {
  const q = scopeQuery(scope);
  const out: Record<string, string> = {};
  for (const [k, v] of Object.entries(q)) {
    out[k] = Array.isArray(v) ? v.join('|') : String(v);
  }
  return out;
}

function bandOf(band: Schemas['DbmAlertBand']): DbmAlertBand {
  return { ...band, from: ms(band.from), to: msOrNull(band.to) };
}

function planOf(plan: Schemas['DbmPlanChangePlan']): DbmPlanChangePlan {
  return { ...plan, first_seen: ms(plan.first_seen), last_seen: ms(plan.last_seen) };
}

function sessionOf(session: Schemas['DbmLiveSession']): DbmLiveSession {
  return { ...session, snapshot_at: ms(session.snapshot_at) };
}

// ---------------------------------------------------------------------------------------------
// Reads
// ---------------------------------------------------------------------------------------------

/** `GET /databases/dbm/fleet/status`. */
export async function getDbmFleetStatus(
  scope: DbmFleetScope,
  signal?: AbortSignal,
): Promise<DbmFleetAnswer<DbmFleetStatus>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/status', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/status', {
      params: { query: scopeQuery(scope) },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, []);
  // The wire is checked at run time (the generated type is only a promise).
  const changes: unknown = data.changes;
  if (typeof changes !== 'object' || changes === null) {
    throw invalid();
  }
  return answerOf(answer.meta, {
    ...data,
    changes: { ...data.changes, from: ms(data.changes.from), to: ms(data.changes.to) },
  });
}

/** `GET /databases/dbm/fleet/load`. */
export async function getDbmFleetLoad(
  scope: DbmFleetScope,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmFleetAnswer<DbmFleetLoad>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/load', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/load', {
      params: { query: { from: iso(range.from), to: iso(range.to), ...scopeQuery(scope) } },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['buckets', 'databases']);
  return answerOf(answer.meta, {
    ...data,
    buckets: data.buckets.map(ms),
    databases: data.databases.map((d) => ({ ...d, alert_bands: d.alert_bands.map(bandOf) })),
  });
}

/** `GET /databases/dbm/fleet/live`: `at` null reads now. */
export async function getDbmFleetLive(
  scope: DbmFleetScope,
  at: number | null,
  thresholds: readonly number[] | null,
  signal?: AbortSignal,
): Promise<DbmFleetAnswer<DbmFleetLive>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/live', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/live', {
      params: {
        query: {
          ...(at === null ? {} : { at: iso(at) }),
          ...(thresholds === null ? {} : { thresholds: thresholds.join(',') }),
          ...scopeQuery(scope),
        },
      },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, [
    'databases',
    'root_blockers',
    'long_running',
    'idle_in_transaction',
  ]);
  return answerOf(answer.meta, {
    ...data,
    at: ms(data.at),
    databases: data.databases.map((d) => ({ ...d, snapshot_at: msOrNull(d.snapshot_at) })),
    root_blockers: data.root_blockers.map(sessionOf),
    long_running: data.long_running.map(sessionOf),
    idle_in_transaction: data.idle_in_transaction.map(sessionOf),
  });
}

/** The filter of the queries screen. */
export interface DbmFleetQueryParams {
  readonly sort?: string;
  readonly limit?: number;
  readonly database?: string;
  readonly user?: string;
  readonly sig?: string;
  readonly q?: string;
  readonly split?: boolean;
  readonly group?: readonly string[];
}

/** `GET /databases/dbm/fleet/queries`. */
export async function getDbmFleetQueries(
  scope: DbmFleetScope,
  range: DbmRange,
  params: DbmFleetQueryParams,
  signal?: AbortSignal,
): Promise<DbmFleetAnswer<DbmFleetQueries>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/queries', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/queries', {
      params: {
        query: {
          from: iso(range.from),
          to: iso(range.to),
          ...(params.sort === undefined ? {} : { sort: params.sort }),
          ...(params.limit === undefined ? {} : { limit: params.limit }),
          ...(params.database === undefined ? {} : { database: params.database }),
          ...(params.user === undefined ? {} : { user: params.user }),
          ...(params.sig === undefined ? {} : { sig: params.sig }),
          ...(params.q === undefined ? {} : { q: params.q }),
          ...(params.split === true ? { split: 'db' } : {}),
          ...(params.group !== undefined && params.group.length > 0
            ? { group: params.group.join(',') }
            : {}),
          ...scopeQuery(scope),
        },
      },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, objectOf(answer, ['rows', 'groups']));
}

/** `GET /databases/{entityId}/dbm/plan-changes`. */
export async function getDbmPlanChanges(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmFleetAnswer<DbmPlanChange[]>> {
  const read =
    range.to - range.from > PLAN_CHANGES_RANGE_MAX
      ? { from: range.to - PLAN_CHANGES_RANGE_MAX, to: range.to }
      : range;
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/plan-changes', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/plan-changes', {
      params: { path: { entityId }, query: { from: iso(read.from), to: iso(read.to) } },
      ...signalOf(signal),
    }),
  );
  return answerOf(
    answer.meta,
    listOf(answer).map((c) => ({
      ...c,
      changed_at: ms(c.changed_at),
      before_plan: planOf(c.before_plan),
      after_plan: planOf(c.after_plan),
      plans: c.plans.map(planOf),
    })),
  );
}

/** The filters of the samples view (absent: any). */
export interface DbmFleetSampleFilter {
  readonly wait_group?: string;
  readonly state?: string;
  readonly user?: string;
  readonly database?: string;
  readonly application?: string;
  readonly client?: string;
  readonly signature?: string;
  readonly sort?: 'ts' | 'elapsed';
  readonly limit?: number;
}

/** The part of a range the samples view reads: its last 24 hours at most. */
export function samplesRange(range: DbmRange): DbmRange {
  return range.to - range.from > FLEET_SAMPLES_RANGE_MAX
    ? { from: range.to - FLEET_SAMPLES_RANGE_MAX, to: range.to }
    : range;
}

/** `GET /databases/dbm/fleet/samples`. */
export async function getDbmFleetSamples(
  scope: DbmFleetScope,
  range: DbmRange,
  filter: DbmFleetSampleFilter,
  signal?: AbortSignal,
): Promise<DbmFleetAnswer<DbmFleetSamples>> {
  const read = samplesRange(range);
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/dbm/fleet/samples', 'get'>>(
    api().client.GET('/api/v1/databases/dbm/fleet/samples', {
      params: {
        query: { from: iso(read.from), to: iso(read.to), ...filter, ...scopeQuery(scope) },
      },
      querySerializer: COMMA_LISTS,
      ...signalOf(signal),
    }),
  );
  const data = objectOf(answer, ['samples']);
  const facets: unknown = data.facets;
  if (typeof facets !== 'object' || facets === null) {
    throw invalid();
  }
  return answerOf(answer.meta, {
    ...data,
    samples: data.samples.map((s) => ({ ...s, sample: { ...s.sample, ts: ms(s.sample.ts) } })),
  });
}

/** `GET /databases/{entityId}/dbm/alert-bands`: the alert intervals of one database. */
export async function getDbmAlertBands(
  entityId: string,
  range: DbmRange,
  signal?: AbortSignal,
): Promise<DbmFleetAnswer<DbmAlertBand[]>> {
  const answer = await unwrap<EnvelopeOf<'/api/v1/databases/{entityId}/dbm/alert-bands', 'get'>>(
    api().client.GET('/api/v1/databases/{entityId}/dbm/alert-bands', {
      params: { path: { entityId }, query: { from: iso(range.from), to: iso(range.to) } },
      ...signalOf(signal),
    }),
  );
  return answerOf(answer.meta, listOf(answer).map(bandOf));
}

// ---------------------------------------------------------------------------------------------
// Hooks
// ---------------------------------------------------------------------------------------------

export function useDbmFleetStatus(
  scope: DbmFleetScope,
  enabled = true,
): UseQueryResult<DbmFleetAnswer<DbmFleetStatus>> {
  return useQuery({
    queryKey: dbmFleetKeys.read('status', scopeKey(scope)),
    queryFn: ({ signal }) => getDbmFleetStatus(scope, signal),
    enabled,
    staleTime: 15_000,
    refetchInterval: 30_000,
    placeholderData: keepPreviousData,
  });
}

export function useDbmFleetLoad(
  scope: DbmFleetScope,
  range: DbmRange,
  enabled = true,
): UseQueryResult<DbmFleetAnswer<DbmFleetLoad>> {
  return useQuery({
    queryKey: dbmFleetKeys.read('load', {
      ...scopeKey(scope),
      from: String(range.from),
      to: String(range.to),
    }),
    queryFn: ({ signal }) => getDbmFleetLoad(scope, range, signal),
    enabled,
    staleTime: 30_000,
    placeholderData: keepPreviousData,
  });
}

/** The live read: every 10 s while `refetch` (not paused, no past point). */
export function useDbmFleetLive(
  scope: DbmFleetScope,
  at: number | null,
  thresholds: readonly number[] | null,
  refetch: boolean,
): UseQueryResult<DbmFleetAnswer<DbmFleetLive>> {
  return useQuery({
    queryKey: dbmFleetKeys.read('live', {
      ...scopeKey(scope),
      at: at === null ? 'now' : String(at),
      thresholds: thresholds === null ? '' : thresholds.join(','),
    }),
    queryFn: ({ signal }) => getDbmFleetLive(scope, at, thresholds, signal),
    staleTime: at === null ? 5_000 : Infinity,
    refetchInterval: refetch && at === null ? 10_000 : false,
    placeholderData: keepPreviousData,
  });
}

export function useDbmFleetQueries(
  scope: DbmFleetScope,
  range: DbmRange,
  params: DbmFleetQueryParams,
  enabled = true,
): UseQueryResult<DbmFleetAnswer<DbmFleetQueries>> {
  return useQuery({
    queryKey: dbmFleetKeys.read('queries', {
      ...scopeKey(scope),
      from: String(range.from),
      to: String(range.to),
      sort: params.sort ?? '',
      limit: String(params.limit ?? ''),
      database: params.database ?? '',
      user: params.user ?? '',
      sig: params.sig ?? '',
      q: params.q ?? '',
      split: params.split === true ? 'db' : '',
      group: (params.group ?? []).join(','),
    }),
    queryFn: ({ signal }) => getDbmFleetQueries(scope, range, params, signal),
    enabled,
    staleTime: 30_000,
    placeholderData: keepPreviousData,
  });
}

export function useDbmPlanChanges(
  entityId: string,
  range: DbmRange,
): UseQueryResult<DbmFleetAnswer<DbmPlanChange[]>> {
  return useQuery({
    queryKey: dbmFleetKeys.planChanges(entityId, range),
    queryFn: ({ signal }) => getDbmPlanChanges(entityId, range, signal),
    staleTime: 60_000,
    placeholderData: keepPreviousData,
  });
}

export function useDbmAlertBands(
  entityId: string,
  range: DbmRange,
  refetchMs: number | false = false,
): UseQueryResult<DbmFleetAnswer<DbmAlertBand[]>> {
  return useQuery({
    queryKey: dbmFleetKeys.alertBands(entityId, range),
    queryFn: ({ signal }) => getDbmAlertBands(entityId, range, signal),
    staleTime: 30_000,
    refetchInterval: refetchMs,
    placeholderData: keepPreviousData,
  });
}

export function useDbmFleetSamples(
  scope: DbmFleetScope,
  range: DbmRange,
  filter: DbmFleetSampleFilter,
  enabled = true,
): UseQueryResult<DbmFleetAnswer<DbmFleetSamples>> {
  const read = samplesRange(range);
  const key: Record<string, string> = {
    ...scopeKey(scope),
    from: String(read.from),
    to: String(read.to),
  };
  for (const [k, v] of Object.entries(filter)) {
    if (v !== undefined) {
      key[`f_${k}`] = String(v);
    }
  }
  return useQuery({
    queryKey: dbmFleetKeys.read('samples', key),
    queryFn: ({ signal }) => getDbmFleetSamples(scope, range, filter, signal),
    enabled,
    staleTime: 30_000,
    placeholderData: keepPreviousData,
  });
}
