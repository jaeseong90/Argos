// SPDX-License-Identifier: Apache-2.0
//
// Database entities for the Databases area (docs/15 §9.22, ADR-0011 C-288, C-293, C-295 (5)): the
// database list of the area and of the top bar's database selector (`GET /api/v1/entities?kind=
// database`), one database (`GET /api/v1/entities/{id}`), its relations (`GET /api/v1/entities/
// {id}/relations`; the ENTITY lane's API, docs/14 §4.23) and the last connection check of the
// monitored ones (`argos_integration_status` through `POST /api/v1/metrics/query`, C-295 (2), (4)).
//
// Until those operations are in the generated contract (docs/api/openapi.yaml → generated/
// schema.ts) this module calls them through the shared transport (CSRF, 401 refresh) and checks
// every answer with zod instead of trusting a type: a field that does not have the documented
// form makes the answer invalid (an `invalid_response` ApiError, shown as an error state), never
// a half-rendered row. At integration the local schemas below give way to the generated types
// (the screens use the normalised DatabaseEntity only).
//
// Entity ids are unsigned 64-bit decimals in JSON (EntityIds.format): strings here, never numbers.
// Names, addresses, tag keys and values, team names and aliases are collected or operator-typed
// strings: Untrusted, so they reach the DOM through SafeText only (SEC-60).
import { useQuery } from '@tanstack/react-query';

import { z } from '../app/zod';

import { api, type ResponseMeta } from './client';
import { ApiError, networkError, toApiError } from './errors';
import { untrusted, type Untrusted } from './untrusted';

/** Most entities one list request returns (the entity API's limit, C-295 (1)). */
export const DATABASE_PAGE_LIMIT = 200;
/**
 * Most databases a list screen keeps loaded (five pages): beyond it the screen says to search,
 * so a very large catalog never grows the page without bound.
 */
export const DATABASE_LIST_MAX = 1_000;
/**
 * Rows of the list whose "used by" services are read (one relations request each): the first rows
 * of the shown order only, so one page view stays far below the API rate limit (50/s, burst 100,
 * docs/16 §7.13). The other rows link to their database screen.
 */
export const USED_BY_LOOKUP_MAX = 25;
/** How far back the last connection check is looked for (a check cycle is at most 5 minutes). */
export const HEALTH_WINDOW_MS = 15 * 60_000;
/** The integration health metric (C-295 fixed facts): 0 ok, 1 warning, 2 critical, 3 unknown. */
export const HEALTH_METRIC = 'argos_integration_status';

/** An entity id in the API: an unsigned 64-bit decimal (EntityIds.format). */
export const ENTITY_ID = /^(0|[1-9]\d{0,19})$/;

/** The four vendors of stage 2 (DatabaseIdentity.Vendor) and everything else. */
export const DATABASE_VENDORS = ['postgresql', 'mysql', 'sqlserver', 'oracle'] as const;
export type DatabaseVendor = (typeof DATABASE_VENDORS)[number] | 'other';

/** Whether the database is registered for monitoring (an integration target). */
export type MonitoringState = 'monitored' | 'unmonitored';

/** The last connection check of a monitored database (`argos_integration_status`). */
export type MonitoringHealth = 'ok' | 'warning' | 'critical' | 'unknown';

/** Another entity of a relation, or a service that uses a database. */
export interface EntityRef {
  readonly id: string;
  readonly kind: string | null;
  readonly name: Untrusted | null;
  readonly appId: number | null;
  readonly env: Untrusted | null;
  /** Member instances of a database cluster (C-301); 0 otherwise. */
  readonly memberCount: number;
}

/** The last check of one monitored database. */
export interface DatabaseHealth {
  readonly health: MonitoringHealth;
  /** When the check ran (the step of its point, ISO-8601). */
  readonly at: string;
}

/** A database entity as the Databases area shows it. */
export interface DatabaseEntity {
  readonly id: string;
  readonly name: Untrusted;
  /** `vendor://host:port[/SERVICE]` (DatabaseIdentity.key). */
  readonly identityKey: Untrusted;
  readonly vendor: DatabaseVendor;
  /** The vendor as reported (db_vendor tag or identity prefix), e.g. `db2` for "other". */
  readonly vendorName: Untrusted | null;
  /** `host:port[/SERVICE]`, the identity without its vendor (the `db_instance` tag). */
  readonly address: Untrusted;
  readonly env: Untrusted | null;
  /** Current tags (computed reserved keys, producer and operator tags), sorted by key. */
  readonly tags: readonly (readonly [Untrusted, Untrusted])[];
  /** The teams it belongs to (assigned or through its applications), by name. */
  readonly teams: readonly Untrusted[];
  /** Other identities that count as this database (C-301: a second host name, an endpoint). */
  readonly aliases: readonly Untrusted[];
  /** The clusters it is a member of (C-301). */
  readonly memberOf: readonly EntityRef[];
  /** Member instances when it is a cluster (C-301); 0 otherwise. */
  readonly memberCount: number;
  /** The producers that registered it (agent, discovery, integration, admin). */
  readonly sources: readonly string[];
  readonly monitoring: MonitoringState;
  /**
   * The last check of a monitored database: set from the health query (withHealth); null when it
   * was not read (yet), could not be read, or for a database that is not monitored.
   */
  readonly health: DatabaseHealth | 'none' | null;
  readonly firstSeen: string | null;
  readonly lastSeen: string | null;
}

/** One relation of an entity, seen from that entity. */
export interface EntityRelation {
  /** instance_of, runs_on, uses, hosted_on, calls, member_of (or a later one). */
  readonly relation: string;
  /** out: this entity → other; in: other → this entity. */
  readonly direction: 'in' | 'out';
  readonly other: EntityRef;
}

export interface DatabasePage {
  readonly items: readonly DatabaseEntity[];
  readonly nextCursor: string | null;
  readonly meta: ResponseMeta | null;
}

// ---------------------------------------------------------------------------------------------
// The answers as this module expects them (docs/14 §4.23 Entity, EntityRelation; §4.24 metrics)
// ---------------------------------------------------------------------------------------------

const EntityId = z.string().regex(ENTITY_ID);
const Text = z.string().max(4096);
const Instant = z.string().max(40);

const NamedRef = z.object({ id: z.string().max(64), name: Text });

const EntityDto = z.object({
  id: EntityId,
  kind: z.string().max(32),
  identity_key: Text,
  name: Text,
  env: Text.nullable().optional(),
  tags: z.record(z.string().max(64), Text),
  teams: z.array(NamedRef).max(1000).optional(),
  app_id: z.number().int().positive().nullable().optional(),
  instance_id: z.number().int().positive().nullable().optional(),
  sources: z.array(z.string().max(32)).max(16),
  monitored: z.boolean(),
  aliases: z
    .array(z.object({ identity_key: Text, source: z.string().max(32) }))
    .max(1000)
    .optional(),
  member_of: z.array(NamedRef).max(1000).optional(),
  member_count: z.number().int().nonnegative().optional(),
  first_seen: Instant.nullable().optional(),
  last_seen: Instant.nullable().optional(),
});
type EntityDto = z.infer<typeof EntityDto>;

const RelationDto = z.object({
  relation: z.string().max(32),
  direction: z.enum(['in', 'out']),
  entity: EntityDto,
});

const Meta = z.looseObject({
  request_id: z.string().optional(),
  next_cursor: z.string().max(1024).nullable().optional(),
});

/** The docs/14 §2.5 envelope; `data` is checked by each call's own schema. */
const Envelope = z.object({ data: z.unknown(), meta: Meta.nullable().optional() });

const HealthResult = z.object({
  results: z
    .array(
      z.object({
        timestamps: z.array(Instant).max(10_000),
        series: z
          .array(
            z.object({
              group: z.record(z.string().max(64), Text),
              values: z.array(z.number().nullable()).max(10_000),
            }),
          )
          .max(1000),
        error: z.looseObject({ code: z.string() }).nullable().optional(),
      }),
    )
    .min(1),
});

// ---------------------------------------------------------------------------------------------
// Normalisation
// ---------------------------------------------------------------------------------------------

/** The vendor of a name as the agent or an operator writes it (DatabaseIdentity.Vendor.parse). */
export function parseVendor(name: string | null | undefined): DatabaseVendor {
  switch ((name ?? '').trim().toLowerCase()) {
    case 'postgresql':
    case 'postgres':
    case 'pgsql':
      return 'postgresql';
    case 'mysql':
    case 'mariadb':
      return 'mysql';
    case 'sqlserver':
    case 'mssql':
    case 'jtds':
      return 'sqlserver';
    case 'oracle':
      return 'oracle';
    default:
      return 'other';
  }
}

/** Splits `vendor://rest` into its parts (no `://`: no vendor, the whole key is the address). */
export function splitIdentity(identityKey: string): { vendor: string | null; address: string } {
  const at = identityKey.indexOf('://');
  if (at <= 0) {
    return { vendor: null, address: identityKey };
  }
  return { vendor: identityKey.slice(0, at), address: identityKey.slice(at + 3) };
}

function toRef(dto: EntityDto): EntityRef {
  return {
    id: dto.id,
    kind: dto.kind,
    name: untrusted(dto.name),
    appId: dto.app_id ?? null,
    env: dto.env === null || dto.env === undefined ? null : untrusted(dto.env),
    memberCount: dto.member_count ?? 0,
  };
}

/** The Databases area's view of an entity answer. */
export function toDatabaseEntity(dto: EntityDto): DatabaseEntity {
  const tags = dto.tags;
  const { vendor: prefix, address } = splitIdentity(dto.identity_key);
  const vendorName = tags.db_vendor ?? prefix;
  return {
    id: dto.id,
    name: untrusted(dto.name),
    identityKey: untrusted(dto.identity_key),
    vendor: parseVendor(vendorName),
    vendorName: vendorName === null ? null : untrusted(vendorName),
    address: untrusted(address),
    env: dto.env === null || dto.env === undefined ? null : untrusted(dto.env),
    tags: Object.keys(tags)
      .sort()
      .map((key) => [untrusted(key), untrusted(tags[key] ?? '')] as const),
    teams: (dto.teams ?? []).map((team) => untrusted(team.name)),
    aliases: (dto.aliases ?? []).map((alias) => untrusted(alias.identity_key)),
    memberOf: (dto.member_of ?? []).map((cluster) => ({
      id: cluster.id,
      kind: 'database',
      name: untrusted(cluster.name),
      appId: null,
      env: null,
      memberCount: 0,
    })),
    memberCount: dto.member_count ?? 0,
    sources: dto.sources,
    monitoring: dto.monitored || dto.sources.includes('integration') ? 'monitored' : 'unmonitored',
    health: null,
    firstSeen: dto.first_seen ?? null,
    lastSeen: dto.last_seen ?? null,
  };
}

/**
 * The database with its last check: from the health map for a monitored database (`none` when
 * the map has no point for it), unchanged when the map was not read.
 */
export function withHealth(
  database: DatabaseEntity,
  health: ReadonlyMap<string, DatabaseHealth> | null,
): DatabaseEntity {
  if (health === null || database.monitoring !== 'monitored') {
    return database;
  }
  return { ...database, health: health.get(database.address) ?? 'none' };
}

/** The relations of an entity, seen from it. */
export function toRelations(items: readonly z.infer<typeof RelationDto>[]): EntityRelation[] {
  return items.map((item) => ({
    relation: item.relation,
    direction: item.direction,
    other: toRef(item.entity),
  }));
}

/** The services that use a database (`service uses database`, seen from the database). */
export function usedByOf(relations: readonly EntityRelation[]): EntityRef[] {
  const seen = new Set<string>();
  const services: EntityRef[] = [];
  for (const relation of relations) {
    if (relation.relation !== 'uses' || relation.direction !== 'in') {
      continue;
    }
    if (relation.other.kind !== 'service') {
      continue;
    }
    if (!seen.has(relation.other.id)) {
      seen.add(relation.other.id);
      services.push(relation.other);
    }
  }
  return services;
}

const HEALTH_OF_VALUE: readonly MonitoringHealth[] = ['ok', 'warning', 'critical', 'unknown'];

/**
 * The last check per database address from a health query answer: the last step with a point of
 * each `db_instance` group (0 ok, 1 warning, 2 critical, 3 unknown; any other value is unknown).
 */
export function healthByAddress(answer: z.infer<typeof HealthResult>): Map<string, DatabaseHealth> {
  const out = new Map<string, DatabaseHealth>();
  const result = answer.results[0];
  if (result === undefined) {
    return out;
  }
  for (const series of result.series) {
    const address = series.group.db_instance;
    if (address === undefined || address === '') {
      continue;
    }
    for (let i = series.values.length - 1; i >= 0; i -= 1) {
      const value = series.values[i];
      const at = result.timestamps[i];
      if (value !== null && value !== undefined && at !== undefined) {
        const health = Number.isInteger(value) ? HEALTH_OF_VALUE[value] : undefined;
        out.set(address, { health: health ?? 'unknown', at });
        break;
      }
    }
  }
  return out;
}

// ---------------------------------------------------------------------------------------------
// Calls
// ---------------------------------------------------------------------------------------------

function invalid(status: number): ApiError {
  return new ApiError({
    kind: 'invalid_response',
    status,
    code: 'invalid_response',
    message: 'The response does not have the documented form',
  });
}

function notFound(): ApiError {
  return new ApiError({ kind: 'http', status: 404, code: 'not_found', message: 'not_found' });
}

/**
 * A request of an API path through the shared transport: the envelope's data checked by `schema`,
 * or an ApiError (HTTP error body, network failure, or an answer of another form).
 */
async function requestChecked<T extends z.ZodType>(
  method: 'GET' | 'POST',
  path: string,
  query: URLSearchParams,
  schema: T,
  options: { readonly body?: unknown; readonly signal?: AbortSignal | undefined } = {},
): Promise<{ data: z.infer<T>; meta: ResponseMeta | null }> {
  const runtime = api();
  const search = query.toString();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json';
  }
  const request = new Request(runtime.transport.url(search === '' ? path : `${path}?${search}`), {
    method,
    credentials: 'include',
    headers,
    ...(options.body === undefined ? {} : { body: JSON.stringify(options.body) }),
    ...(options.signal === undefined ? {} : { signal: options.signal }),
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
  return { data: data.data, meta: (envelope.data.meta ?? null) as ResponseMeta | null };
}

export interface DatabaseListParams {
  /** Name or identity search (the entity API's `q`, at most 128 characters). */
  readonly q?: string | undefined;
  /** The team filter of the shell (`team=<id>|mine`), or undefined for all teams. */
  readonly team?: string | undefined;
  readonly cursor?: string | undefined;
  readonly limit?: number | undefined;
}

/** Longest search text the entity API takes. */
export const DATABASE_SEARCH_MAX = 128;

/** One page of the database entities the caller may see (C-289), by name. */
export async function listDatabases(
  params: DatabaseListParams = {},
  signal?: AbortSignal,
): Promise<DatabasePage> {
  const query = new URLSearchParams({ kind: 'database' });
  query.set('limit', String(Math.min(params.limit ?? DATABASE_PAGE_LIMIT, DATABASE_PAGE_LIMIT)));
  if (params.q !== undefined && params.q !== '') {
    query.set('q', params.q.slice(0, DATABASE_SEARCH_MAX));
  }
  if (params.team !== undefined) query.set('team', params.team);
  if (params.cursor !== undefined) query.set('cursor', params.cursor);
  const { data, meta } = await requestChecked(
    'GET',
    '/api/v1/entities',
    query,
    z.array(EntityDto).max(DATABASE_PAGE_LIMIT),
    { signal },
  );
  return {
    // Entities of another kind are left out even if a server answered them.
    items: data.filter((dto) => dto.kind === 'database').map(toDatabaseEntity),
    nextCursor: meta?.next_cursor ?? null,
    meta,
  };
}

/**
 * One database entity; ApiError 404 not_found for an unknown or hidden id (C-289), for a
 * malformed one (the API's 400 entityId invalid) and for an entity of another kind (the Databases
 * area shows databases only).
 */
export async function getDatabase(id: string, signal?: AbortSignal): Promise<DatabaseEntity> {
  if (!ENTITY_ID.test(id)) {
    throw notFound();
  }
  let data: EntityDto;
  try {
    ({ data } = await requestChecked(
      'GET',
      `/api/v1/entities/${id}`,
      new URLSearchParams(),
      EntityDto,
      { signal },
    ));
  } catch (error) {
    if (error instanceof ApiError && error.status === 400 && error.code === 'invalid_request') {
      throw notFound();
    }
    throw error;
  }
  if (data.kind !== 'database') {
    throw notFound();
  }
  return toDatabaseEntity(data);
}

/** The relations of an entity in both directions (at most 1,000), seen from it. */
export async function getEntityRelations(
  id: string,
  signal?: AbortSignal,
): Promise<{ readonly relations: EntityRelation[]; readonly truncated: boolean }> {
  const { data, meta } = await requestChecked(
    'GET',
    `/api/v1/entities/${id}/relations`,
    new URLSearchParams(),
    z.array(RelationDto).max(1000),
    { signal },
  );
  return { relations: toRelations(data), truncated: meta?.truncated === true };
}

/**
 * The last connection check of the monitored databases (of `addresses` only, when given) over the
 * last 15 minutes: `argos_integration_status{item="connection"}` grouped by `db_instance`.
 */
export async function getDatabaseHealth(
  addresses: readonly string[] | null,
  now: number,
  signal?: AbortSignal,
): Promise<Map<string, DatabaseHealth>> {
  const filters: Record<string, string[]> = { item: ['connection'] };
  if (addresses !== null) {
    filters.db_instance = addresses.slice(0, 32);
  }
  const { data } = await requestChecked(
    'POST',
    '/api/v1/metrics/query',
    new URLSearchParams(),
    HealthResult,
    {
      signal,
      body: {
        from: new Date(now - HEALTH_WINDOW_MS).toISOString(),
        to: new Date(now).toISOString(),
        queries: [
          {
            id: 'health',
            name: HEALTH_METRIC,
            filters,
            time_aggregation: 'last',
            space_aggregation: 'max',
            group_by: ['db_instance'],
          },
        ],
      },
    },
  );
  const result = data.results[0];
  if (result?.error !== null && result?.error !== undefined) {
    throw new ApiError({
      kind: 'http',
      status: 400,
      code: result.error.code,
      message: result.error.code,
    });
  }
  return healthByAddress(data);
}

export const databaseKeys = {
  all: () => ['databases'] as const,
  list: (params: { readonly q: string | null; readonly team: string | null }) =>
    ['databases', 'list', params.q, params.team] as const,
  picker: (params: { readonly q: string | null; readonly team: string | null }) =>
    ['databases', 'picker', params.q, params.team] as const,
  detail: (id: string) => ['databases', 'detail', id] as const,
  relations: (id: string) => ['databases', 'relations', id] as const,
  health: (address: string | null) => ['databases', 'health', address] as const,
};

/** One database (cached for a minute; shared by the detail page and the top bar's selector). */
export function useDatabase(id: string | null) {
  return useQuery({
    queryKey: databaseKeys.detail(id ?? ''),
    queryFn: ({ signal }) => getDatabase(id ?? '', signal),
    enabled: id !== null,
    staleTime: 60_000,
    retry: false,
  });
}

/**
 * The last checks of the monitored databases (all of them, or one address), refreshed every
 * minute while `enabled`; null data until the first answer.
 */
export function useDatabaseHealth(address: string | null, enabled: boolean) {
  return useQuery({
    queryKey: databaseKeys.health(address),
    queryFn: ({ signal }) =>
      getDatabaseHealth(address === null ? null : [address], Date.now(), signal),
    enabled,
    staleTime: 30_000,
    refetchInterval: 60_000,
    retry: false,
  });
}
