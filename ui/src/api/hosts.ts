// SPDX-License-Identifier: Apache-2.0
//
// Server calls of the host screens (docs/27 §4, ADR-0011 C-335~C-337): the visible hosts with the
// figures of their last five minutes (`GET /hosts`: search, `key:value` tags, source, sort), one
// host with its filesystems, watched processes, nginx endpoints and the Java instances on it
// (`GET /hosts/{entityId}`), and the EC2 facts of the AWS integration (`GET /aws/ec2/instances`,
// `GET /aws/ec2/instances/{entityId}`, keyed by the host entity). Generated types only (03 §3.3);
// host, tag and process names are collected strings (Untrusted, SafeText only).
// ADR-0011 C-342~C-344 (docs/27 §3.3.11, §3.3.12): a host agent host's remote settings (the
// `settings` of the list and detail), its top processes at a time (`GET /hosts/{id}/processes`,
// executable names only, never a pid, command line or owner), its local HTTP checks (`/checks`,
// names only, never the URL), the agent's own health (`/agent-health`) and its log sources,
// configured against seen (`/log-sources`).
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

export type HostList = Schemas['HostList'];
export type HostRow = Schemas['HostRow'];
export type HostDetail = Schemas['HostDetail'];
export type HostAgentFacts = Schemas['AgentFacts'];
export type HostFilesystem = Schemas['FilesystemRow'];
export type HostProcess = Schemas['ProcessRow'];
export type HostNginx = Schemas['NginxRow'];
export type HostInstanceRef = Schemas['InstanceRef'];
export type Ec2Instance = Schemas['Ec2InstanceView'];
export type Ec2ScheduledEvent = Schemas['ScheduledEventView'];
export type HostSettings = Schemas['HostSettingsFacts'];
export type HostTopProcesses = Schemas['HostProcesses'];
export type HostTopProcess = Schemas['HostProcess'];
export type HostHttpChecks = Schemas['HostHttpChecks'];
export type HostHttpCheck = Schemas['HostHttpCheck'];
export type HostAgentHealth = Schemas['HostAgentHealth'];
export type HostAgentQueue = Schemas['HostAgentQueue'];
export type HostLogSources = Schemas['LogSources'];
export type HostLogSource = Schemas['LogSource'];
export type HostSeenFile = Schemas['SeenFile'];

/** Refresh of the host screens (the server's figures are the last five minutes). */
export const HOSTS_REFRESH_MS = 30_000;

/** Who reports a host (docs/27 §2.1). */
export const HOST_SOURCES = ['host_agent', 'ec2', 'java_agent'] as const;
export type HostSource = (typeof HOST_SOURCES)[number];

/** The server's sorts of the host list (worst status first by default). */
export const HOST_SORTS = ['status', 'name', 'cpu', 'memory', 'disk', 'load'] as const;
export type HostSort = (typeof HOST_SORTS)[number];

/** Most `tag` filters of one request (HostsController). */
export const HOST_TAG_FILTERS_MAX = 20;
/** Most rows of one host list request. */
export const HOSTS_LIMIT = 500;

/** The sorts of the top processes (HostAgentDataController). */
export const HOST_PROCESS_SORTS = ['cpu', 'memory'] as const;
export type HostProcessSort = (typeof HOST_PROCESS_SORTS)[number];
/** Days the top processes are kept (CH V012 TTL): the earliest time worth asking for. */
export const HOST_PROCESSES_KEPT_DAYS = 8;

export interface HostListParams {
  /** Part of the name or an alias. */
  readonly q?: string;
  /** `key:value` filters, every one must match. */
  readonly tags: readonly string[];
  readonly source?: HostSource;
  readonly sort: HostSort;
}

export const hostKeys = {
  all: () => ['hosts'] as const,
  list: (params: HostListParams) => ['hosts', 'list', params] as const,
  detail: (entityId: string) => ['hosts', 'detail', entityId] as const,
  ec2: () => ['hosts', 'ec2'] as const,
  ec2One: (entityId: string) => ['hosts', 'ec2', entityId] as const,
  processes: (entityId: string, at: string | null, sort: HostProcessSort) =>
    ['hosts', 'processes', entityId, at, sort] as const,
  checks: (entityId: string) => ['hosts', 'checks', entityId] as const,
  agentHealth: (entityId: string) => ['hosts', 'agent-health', entityId] as const,
  logSources: (entityId: string) => ['hosts', 'log-sources', entityId] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** The query of a host list request (defaults left out). */
export function hostListQuery(params: HostListParams): {
  q?: string;
  tag?: string[];
  source?: string;
  sort?: string;
  limit: number;
} {
  const query: { q?: string; tag?: string[]; source?: string; sort?: string; limit: number } = {
    limit: HOSTS_LIMIT,
  };
  if (params.q !== undefined && params.q.trim() !== '') {
    query.q = params.q.trim();
  }
  const tags = params.tags.filter((tag) => tag.includes(':')).slice(0, HOST_TAG_FILTERS_MAX);
  if (tags.length > 0) {
    query.tag = [...tags];
  }
  if (params.source !== undefined) {
    query.source = params.source;
  }
  if (params.sort !== 'status') {
    query.sort = params.sort;
  }
  return query;
}

export async function listHosts(
  params: HostListParams,
  signal?: AbortSignal,
): Promise<Enveloped<HostList>> {
  return unwrap<EnvelopeOf<'/api/v1/hosts', 'get'>>(
    api().client.GET('/api/v1/hosts', {
      params: { query: hostListQuery(params) },
      ...signalOf(signal),
    }),
  );
}

export async function getHost(entityId: string, signal?: AbortSignal): Promise<HostDetail> {
  const result = await unwrap<EnvelopeOf<'/api/v1/hosts/{entityId}', 'get'>>(
    api().client.GET('/api/v1/hosts/{entityId}', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/** The EC2 instances of every AWS connection the caller may see (at most 5,000). */
export async function listEc2Instances(signal?: AbortSignal): Promise<Ec2Instance[]> {
  const result = await unwrap<EnvelopeOf<'/api/v1/aws/ec2/instances', 'get'>>(
    api().client.GET('/api/v1/aws/ec2/instances', signalOf(signal)),
  );
  return result.data;
}

/** The EC2 facts of a host entity (404 when it is not an instance of a connection). */
export async function getEc2Instance(entityId: string, signal?: AbortSignal): Promise<Ec2Instance> {
  const result = await unwrap<EnvelopeOf<'/api/v1/aws/ec2/instances/{entityId}', 'get'>>(
    api().client.GET('/api/v1/aws/ec2/instances/{entityId}', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/**
 * The top processes scrape newest at or before `at` (ISO time; null: now) within 2 minutes, by
 * executable name, sorted by CPU or resident memory.
 */
export async function getHostProcesses(
  entityId: string,
  at: string | null,
  sort: HostProcessSort,
  signal?: AbortSignal,
): Promise<HostTopProcesses> {
  const result = await unwrap<EnvelopeOf<'/api/v1/hosts/{entityId}/processes', 'get'>>(
    api().client.GET('/api/v1/hosts/{entityId}/processes', {
      params: { path: { entityId }, query: { ...(at === null ? {} : { at }), sort } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/** The host's local HTTP checks of the last 12 hours (names only, never the URL). */
export async function getHostChecks(
  entityId: string,
  signal?: AbortSignal,
): Promise<HostHttpChecks> {
  const result = await unwrap<EnvelopeOf<'/api/v1/hosts/{entityId}/checks', 'get'>>(
    api().client.GET('/api/v1/hosts/{entityId}/checks', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/** The host agent's own health: its queues, what it gave up sending or refused, memory, uptime. */
export async function getHostAgentHealth(
  entityId: string,
  signal?: AbortSignal,
): Promise<HostAgentHealth> {
  const result = await unwrap<EnvelopeOf<'/api/v1/hosts/{entityId}/agent-health', 'get'>>(
    api().client.GET('/api/v1/hosts/{entityId}/agent-health', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/** The log sources of the applied settings with the files each matched in 24 hours. */
export async function getHostLogSources(
  entityId: string,
  signal?: AbortSignal,
): Promise<HostLogSources> {
  const result = await unwrap<EnvelopeOf<'/api/v1/hosts/{entityId}/log-sources', 'get'>>(
    api().client.GET('/api/v1/hosts/{entityId}/log-sources', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

export function useHosts(
  params: HostListParams,
  enabled = true,
): UseQueryResult<Enveloped<HostList>> {
  return useQuery({
    queryKey: hostKeys.list(params),
    queryFn: ({ signal }) => listHosts(params, signal),
    enabled,
    placeholderData: keepPreviousData,
    refetchInterval: HOSTS_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useHost(entityId: string | null): UseQueryResult<HostDetail> {
  return useQuery({
    queryKey: hostKeys.detail(entityId ?? ''),
    queryFn: ({ signal }) => getHost(entityId ?? '', signal),
    enabled: entityId !== null,
    refetchInterval: HOSTS_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

/** The EC2 facts of the list (asked only when a row comes from EC2). */
export function useEc2Instances(enabled: boolean): UseQueryResult<Ec2Instance[]> {
  return useQuery({
    queryKey: hostKeys.ec2(),
    queryFn: ({ signal }) => listEc2Instances(signal),
    enabled,
    refetchInterval: HOSTS_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useEc2Instance(entityId: string, enabled: boolean): UseQueryResult<Ec2Instance> {
  return useQuery({
    queryKey: hostKeys.ec2One(entityId),
    queryFn: ({ signal }) => getEc2Instance(entityId, signal),
    enabled,
    retry: false,
    refetchInterval: HOSTS_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

/** The top processes at `at` (null: now, refreshed with the screen). */
export function useHostProcesses(
  entityId: string,
  at: string | null,
  sort: HostProcessSort,
  enabled: boolean,
): UseQueryResult<HostTopProcesses> {
  return useQuery({
    queryKey: hostKeys.processes(entityId, at, sort),
    queryFn: ({ signal }) => getHostProcesses(entityId, at, sort, signal),
    enabled,
    placeholderData: keepPreviousData,
    ...(at === null
      ? { refetchInterval: HOSTS_REFRESH_MS, refetchIntervalInBackground: false }
      : {}),
  });
}

export function useHostChecks(entityId: string, enabled: boolean): UseQueryResult<HostHttpChecks> {
  return useQuery({
    queryKey: hostKeys.checks(entityId),
    queryFn: ({ signal }) => getHostChecks(entityId, signal),
    enabled,
    refetchInterval: HOSTS_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useHostAgentHealth(
  entityId: string,
  enabled: boolean,
): UseQueryResult<HostAgentHealth> {
  return useQuery({
    queryKey: hostKeys.agentHealth(entityId),
    queryFn: ({ signal }) => getHostAgentHealth(entityId, signal),
    enabled,
    refetchInterval: HOSTS_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useHostLogSources(
  entityId: string,
  enabled: boolean,
): UseQueryResult<HostLogSources> {
  return useQuery({
    queryKey: hostKeys.logSources(entityId),
    queryFn: ({ signal }) => getHostLogSources(entityId, signal),
    enabled,
    refetchInterval: HOSTS_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}
