// SPDX-License-Identifier: Apache-2.0
//
// The entity catalog (docs/14 §4.23, docs/15 §9.2 and §9.8 "Related", §9.10 team databases;
// ADR-0011 C-288, C-289, C-295 (1), C-301): entities of an application or an instance with their
// relations (`GET /api/v1/entities`, `/{id}`, `/{id}/relations`) and the database entities of a
// team (`GET`/`PUT /api/v1/admin/teams/{teamId}/entities`).
//
// Until these operations are in the generated contract (docs/api/openapi.yaml → generated/
// schema.ts, regenerated at integration) the calls go through the shared transport (CSRF, 401
// refresh) and every answer is checked with zod: an answer of another form is an
// `invalid_response` ApiError shown as an error state, never a half-rendered row.
//
// Entity ids are unsigned 64-bit decimals (strings, never numbers). Names, addresses, tags and
// aliases are collected or operator-typed: Untrusted, rendered through SafeText only (SEC-60).
import { useQuery } from '@tanstack/react-query';

import { z } from '../app/zod';

import { api } from './client';
import { ApiError, isApiError, networkError, toApiError } from './errors';
import { untrusted, type Untrusted } from './untrusted';

/** An entity id in the API (EntityIds.format). */
export const ENTITY_ID = /^(0|[1-9]\d{0,19})$/;
/** Most databases one team is assigned (server limit, C-295 (1)). */
export const TEAM_DATABASES_MAX = 200;
/** Most hosts one team holds (EntityCatalog.MAX_TEAM_ENTITIES, ADR-0011 C-341 (1)). */
export const TEAM_HOSTS_MAX = 200;
/** Most entities of one list request (the entity API's limit). */
export const ENTITY_PAGE_MAX = 200;
/** Most relations one answer holds (the entity API's limit). */
export const RELATIONS_MAX = 1_000;

export type EntityKind = 'service' | 'instance' | 'host' | 'database';

export interface EntityTeam {
  readonly id: string;
  readonly name: Untrusted;
}

export interface EntityAlias {
  readonly identityKey: Untrusted;
  readonly source: string;
}

/** An entity as the screens show it. */
export interface Entity {
  readonly id: string;
  readonly kind: EntityKind;
  readonly name: Untrusted;
  readonly identityKey: Untrusted;
  readonly env: Untrusted | null;
  /** Current tags (computed and operator tags) by key, sorted. */
  readonly tags: readonly (readonly [Untrusted, Untrusted])[];
  readonly teams: readonly EntityTeam[];
  readonly appId: number | null;
  readonly instanceId: number | null;
  readonly sources: readonly string[];
  /** A database registered as a monitoring target. */
  readonly monitored: boolean;
  readonly aliases: readonly EntityAlias[];
  /** The clusters a database instance is a member of (member_of, C-301). */
  readonly memberOf: readonly { readonly id: string; readonly name: Untrusted }[];
  /** The member instances of a database cluster. */
  readonly memberCount: number;
  /** A database: the services that use it and that the caller may see. */
  readonly usedByCount: number;
  /** A database: the first of those services by name (at most 3). */
  readonly usedBy: readonly {
    readonly id: string;
    readonly name: Untrusted;
    readonly env: Untrusted | null;
    readonly appId: number | null;
  }[];
  readonly firstSeen: string;
  readonly lastSeen: string;
}

export type RelationName =
  'instance_of' | 'runs_on' | 'uses' | 'hosted_on' | 'calls' | 'member_of' | (string & {});

/** One relation of an entity, seen from that entity. */
export interface EntityRelation {
  readonly relation: RelationName;
  readonly direction: 'in' | 'out';
  readonly other: Entity;
  readonly source: string;
  readonly lastSeen: string;
}

export interface EntityPage {
  readonly items: readonly Entity[];
  readonly nextCursor: string | null;
  readonly truncated: boolean;
}

// --- answers ----------------------------------------------------------------------------------

const Id = z.string().regex(ENTITY_ID);
const Text = z.string().max(4096);
const Instant = z.string().max(40);

const AliasDto = z.object({ identity_key: Text, source: z.string().max(16) });

const EntityDto = z.object({
  id: Id,
  kind: z.enum(['service', 'instance', 'host', 'database']),
  name: Text,
  identity_key: Text,
  env: Text.nullable().optional(),
  tags: z.record(z.string().max(64), Text),
  teams: z.array(z.object({ id: z.string().max(64), name: Text })).max(200),
  app_id: z.number().int().positive().nullable().optional(),
  instance_id: z.number().int().positive().nullable().optional(),
  sources: z.array(z.string().max(16)).max(8),
  monitored: z.boolean(),
  aliases: z.array(AliasDto).max(64).optional(),
  member_of: z
    .array(z.object({ id: Id, name: Text }))
    .max(64)
    .optional(),
  member_count: z.number().int().nonnegative().optional(),
  used_by_count: z.number().int().nonnegative().optional(),
  used_by: z
    .array(
      z.object({
        id: Id,
        name: Text,
        env: Text.nullable().optional(),
        app_id: z.number().int().positive().nullable().optional(),
      }),
    )
    .max(16)
    .optional(),
  first_seen: Instant,
  last_seen: Instant,
});
type EntityDto = z.infer<typeof EntityDto>;

const RelationDto = z.object({
  relation: z.string().max(32),
  direction: z.enum(['in', 'out']),
  entity: EntityDto,
  source: z.string().max(16),
  first_seen: Instant,
  last_seen: Instant,
});

const Meta = z.looseObject({
  next_cursor: z.string().max(1024).nullable().optional(),
  truncated: z.boolean().nullable().optional(),
});

const Envelope = z.object({ data: z.unknown(), meta: Meta.nullable().optional() });

/** The screens' view of an entity answer. */
export function toEntity(dto: EntityDto): Entity {
  return {
    id: dto.id,
    kind: dto.kind,
    name: untrusted(dto.name),
    identityKey: untrusted(dto.identity_key),
    env: dto.env === null || dto.env === undefined ? null : untrusted(dto.env),
    tags: Object.keys(dto.tags)
      .sort()
      .map((key) => [untrusted(key), untrusted(dto.tags[key] ?? '')] as const),
    teams: dto.teams.map((team) => ({ id: team.id, name: untrusted(team.name) })),
    appId: dto.app_id ?? null,
    instanceId: dto.instance_id ?? null,
    sources: dto.sources,
    monitored: dto.monitored,
    aliases: (dto.aliases ?? []).map((a) => ({
      identityKey: untrusted(a.identity_key),
      source: a.source,
    })),
    memberOf: (dto.member_of ?? []).map((c) => ({ id: c.id, name: untrusted(c.name) })),
    memberCount: dto.member_count ?? 0,
    usedByCount: dto.used_by_count ?? 0,
    usedBy: (dto.used_by ?? []).map((s) => ({
      id: s.id,
      name: untrusted(s.name),
      env: s.env === null || s.env === undefined ? null : untrusted(s.env),
      appId: s.app_id ?? null,
    })),
    firstSeen: dto.first_seen,
    lastSeen: dto.last_seen,
  };
}

/** The value of a tag, or null. */
export function tagValue(entity: Entity, key: string): Untrusted | null {
  for (const [k, v] of entity.tags) {
    if (k === key) {
      return v;
    }
  }
  return null;
}

/** `host:port[/SERVICE]` of a database identity (the identity without its vendor). */
export function databaseAddress(identityKey: string): string {
  const at = identityKey.indexOf('://');
  return at <= 0 ? identityKey : identityKey.slice(at + 3);
}

// --- calls ------------------------------------------------------------------------------------

function invalid(status: number): ApiError {
  return new ApiError({
    kind: 'invalid_response',
    status,
    code: 'invalid_response',
    message: 'The response does not have the documented form',
  });
}

async function call<T extends z.ZodType>(
  method: 'GET' | 'PUT',
  path: string,
  schema: T,
  options: {
    readonly query?: URLSearchParams;
    readonly body?: unknown;
    readonly signal?: AbortSignal | undefined;
  } = {},
): Promise<{ data: z.infer<T>; meta: z.infer<typeof Meta> | null }> {
  const runtime = api();
  const search = options.query?.toString() ?? '';
  const request = new Request(runtime.transport.url(search === '' ? path : `${path}?${search}`), {
    method,
    credentials: 'include',
    headers:
      options.body === undefined
        ? { Accept: 'application/json' }
        : { Accept: 'application/json', 'Content-Type': 'application/json' },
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
  return { data: data.data, meta: envelope.data.meta ?? null };
}

export interface EntityListParams {
  readonly kind?: EntityKind | undefined;
  readonly q?: string | undefined;
  /** `key:value` tag filters. */
  readonly tags?: readonly string[] | undefined;
  readonly appId?: number | undefined;
  readonly instanceId?: number | undefined;
  readonly cursor?: string | undefined;
  readonly limit?: number | undefined;
}

/** One page of the entities the caller may see (C-289), in (kind, name) order. */
export async function listEntities(
  params: EntityListParams,
  signal?: AbortSignal,
): Promise<EntityPage> {
  const query = new URLSearchParams();
  if (params.kind !== undefined) query.set('kind', params.kind);
  if (params.q !== undefined && params.q !== '') query.set('q', params.q);
  for (const tag of params.tags ?? []) query.append('tag', tag);
  if (params.appId !== undefined) query.set('app_id', String(params.appId));
  if (params.instanceId !== undefined) query.set('instance_id', String(params.instanceId));
  if (params.cursor !== undefined) query.set('cursor', params.cursor);
  query.set('limit', String(Math.min(params.limit ?? 50, ENTITY_PAGE_MAX)));
  const { data, meta } = await call(
    'GET',
    '/api/v1/entities',
    z.array(EntityDto).max(ENTITY_PAGE_MAX),
    {
      query,
      signal,
    },
  );
  return {
    items: data.map(toEntity),
    nextCursor: meta?.next_cursor ?? null,
    truncated: meta?.truncated === true,
  };
}

/** The relations of an entity whose other end the caller may see, seen from it. */
export async function getRelations(
  id: string,
  signal?: AbortSignal,
): Promise<{ readonly items: readonly EntityRelation[]; readonly truncated: boolean }> {
  if (!ENTITY_ID.test(id)) {
    throw new ApiError({ kind: 'http', status: 404, code: 'not_found', message: 'not_found' });
  }
  const { data, meta } = await call(
    'GET',
    `/api/v1/entities/${id}/relations`,
    z.array(RelationDto).max(RELATIONS_MAX),
    { signal },
  );
  return {
    items: data.map((r) => ({
      relation: r.relation,
      direction: r.direction,
      other: toEntity(r.entity),
      source: r.source,
      lastSeen: r.last_seen,
    })),
    truncated: meta?.truncated === true,
  };
}

/** The database entities assigned to a team. */
export async function getTeamDatabases(teamId: string, signal?: AbortSignal): Promise<Entity[]> {
  const { data } = await call(
    'GET',
    `/api/v1/admin/teams/${encodeURIComponent(teamId)}/entities`,
    z.array(EntityDto).max(TEAM_DATABASES_MAX),
    { signal },
  );
  return data.map(toEntity);
}

/** Replaces the database entities of a team; the answer is the new set. */
export async function replaceTeamDatabases(
  teamId: string,
  entityIds: readonly string[],
): Promise<Entity[]> {
  const { data } = await call(
    'PUT',
    `/api/v1/admin/teams/${encodeURIComponent(teamId)}/entities`,
    z.array(EntityDto).max(TEAM_DATABASES_MAX),
    { body: { entity_ids: entityIds } },
  );
  return data.map(toEntity);
}

/** The host entities assigned to a team (`?kind=host`, ADR-0011 C-341 (1)). */
export async function getTeamHosts(teamId: string, signal?: AbortSignal): Promise<Entity[]> {
  const { data } = await call(
    'GET',
    `/api/v1/admin/teams/${encodeURIComponent(teamId)}/entities`,
    z.array(EntityDto).max(TEAM_HOSTS_MAX),
    { query: new URLSearchParams({ kind: 'host' }), signal },
  );
  return data.map(toEntity);
}

/**
 * Replaces the host entities of a team (its databases stay); the answer is the new set. Members of
 * the team see these hosts, and a host-down incident names the team.
 */
export async function replaceTeamHosts(
  teamId: string,
  entityIds: readonly string[],
): Promise<Entity[]> {
  const { data } = await call(
    'PUT',
    `/api/v1/admin/teams/${encodeURIComponent(teamId)}/entities`,
    z.array(EntityDto).max(TEAM_HOSTS_MAX),
    { query: new URLSearchParams({ kind: 'host' }), body: { entity_ids: entityIds } },
  );
  return data.map(toEntity);
}

export const entityKeys = {
  all: () => ['entities'] as const,
  subject: (kind: 'service' | 'instance', id: number) => ['entities', 'subject', kind, id] as const,
  relations: (id: string) => ['entities', 'relations', id] as const,
  search: (kind: EntityKind, q: string) => ['entities', 'search', kind, q] as const,
  teamDatabases: (teamId: string) => ['entities', 'team', teamId] as const,
  teamHosts: (teamId: string) => ['entities', 'team-hosts', teamId] as const,
};

/**
 * The entity of an application (service) or of an instance, or null when the catalog has none
 * (yet) or the caller may not see it.
 */
export function useSubjectEntity(kind: 'service' | 'instance', id: number | null) {
  return useQuery({
    queryKey: entityKeys.subject(kind, id ?? 0),
    queryFn: async ({ signal }) => {
      try {
        const page = await listEntities(
          kind === 'service'
            ? { kind, appId: id ?? 0, limit: 1 }
            : { kind, instanceId: id ?? 0, limit: 1 },
          signal,
        );
        return page.items[0] ?? null;
      } catch (error) {
        // A server without the catalog (an older version) answers 404: nothing to relate.
        if (isApiError(error) && error.status === 404) {
          return null;
        }
        throw error;
      }
    },
    enabled: id !== null && id > 0,
    staleTime: 60_000,
  });
}

/** The relations of an entity (cached for 30 s). */
export function useRelations(id: string | null) {
  return useQuery({
    queryKey: entityKeys.relations(id ?? ''),
    queryFn: ({ signal }) => getRelations(id ?? '', signal),
    enabled: id !== null,
    staleTime: 30_000,
  });
}

/** The databases of a team (administration). */
/** The hosts assigned to a team (Administration > Teams, the Hosts tab). */
export function useTeamHosts(teamId: string | null) {
  return useQuery({
    queryKey: entityKeys.teamHosts(teamId ?? ''),
    queryFn: ({ signal }) => getTeamHosts(teamId ?? '', signal),
    enabled: teamId !== null,
  });
}

export function useTeamDatabases(teamId: string | null) {
  return useQuery({
    queryKey: entityKeys.teamDatabases(teamId ?? ''),
    queryFn: ({ signal }) => getTeamDatabases(teamId ?? '', signal),
    enabled: teamId !== null,
    staleTime: 5_000,
  });
}
