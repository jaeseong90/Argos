// SPDX-License-Identifier: Apache-2.0
//
// The network area's reads over every device (docs/26 §3.1, docs/14 §4.27, ADR-0011 C-327): the
// overview, the interfaces of every device, the merged event stream and its counts, the
// performance rankings and capacity forecast, and one device's context (open alerts, location,
// recent changes, neighbour states). Through the generated client and the generated `Network*`
// types only (docs/api/openapi.yaml → generated/schema.ts).
//
// Visibility (SEC-135, PD-5) is the server's: a device the user may not see is in no row, count,
// ranking or bucket. Device- and operator-typed strings (names, ifAlias, trap names, rule names,
// locations) are Untrusted in the generated types: render them with SafeText only (SEC-124).
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';
import { NETWORK_REFRESH_MS } from './network';

type Schemas = components['schemas'];

export type NetworkOverview = Schemas['NetworkOverview'];
export type NetworkOverviewTiles = Schemas['NetworkOverviewTiles'];
export type NetworkProblemDevice = Schemas['NetworkProblemDevice'];
export type NetworkLinkDown = Schemas['NetworkLinkDown'];
export type NetworkHotInterface = Schemas['NetworkHotInterface'];
export type NetworkHotDevice = Schemas['NetworkHotDevice'];
export type NetworkOpenAlert = Schemas['NetworkOpenAlert'];
export type NetworkLocation = Schemas['NetworkLocation'];
export type NetworkFleetEvent = Schemas['NetworkFleetEvent'];
export type NetworkFleetInterface = Schemas['NetworkFleetInterface'];
export type NetworkEventStats = Schemas['NetworkEventStats'];
export type NetworkEventBucket = Schemas['NetworkEventBucket'];
export type NetworkEventDeviceCount = Schemas['NetworkEventDeviceCount'];
export type NetworkTop = Schemas['NetworkTop'];
export type NetworkTopRow = Schemas['NetworkTopRow'];
export type NetworkCapacity = Schemas['NetworkCapacity'];
export type NetworkCapacityRow = Schemas['NetworkCapacityRow'];
export type NetworkDeviceContext = Schemas['NetworkDeviceContext'];

/** Most interfaces the interface list answers (then `meta.truncated`). */
export const FLEET_INTERFACES_MAX = 2_000;
/** Most lines of one events read (the API's limit). */
export const FLEET_EVENTS_PAGE = 200;
/** Most lines the events screen keeps loaded. */
export const FLEET_EVENTS_MAX = 1_000;
/** The events API's longest range (the traps' retention). */
export const FLEET_EVENTS_RANGE_MAX_MS = 30 * 24 * 60 * 60 * 1000;
/** The rankings' longest period. */
export const FLEET_TOP_RANGE_MAX_MS = 31 * 24 * 60 * 60 * 1000;

/** The rankings of the performance screen (docs/26 §3.1.7). */
export const TOP_METRICS = [
  'if_util_max',
  'if_util_avg',
  'if_errors',
  'if_discards',
  'if_traffic',
  'dev_cpu',
  'dev_memory',
  'dev_temperature',
  'dev_response',
  'dev_availability',
  'dev_traps',
] as const;
export type TopMetric = (typeof TOP_METRICS)[number];

export interface FleetEventFilter {
  readonly from: number;
  readonly to: number;
  readonly kinds?: readonly string[];
  readonly severities?: readonly string[];
  readonly devices?: readonly string[];
  readonly site?: string;
  readonly room?: string;
  readonly critical?: boolean;
  readonly teams?: readonly string[];
}

export const networkFleetKeys = {
  overview: (teams: readonly string[]) => ['network', 'fleet', 'overview', teams] as const,
  interfaces: (params: Readonly<Record<string, string | null>>) =>
    ['network', 'fleet', 'interfaces', params] as const,
  events: (params: Readonly<Record<string, string | null>>) =>
    ['network', 'fleet', 'events', params] as const,
  stats: (params: Readonly<Record<string, string | null>>) =>
    ['network', 'fleet', 'events-stats', params] as const,
  top: (params: Readonly<Record<string, string | null>>) =>
    ['network', 'fleet', 'top', params] as const,
  capacity: (teams: readonly string[]) => ['network', 'fleet', 'capacity', teams] as const,
  context: (entityId: string) => ['network', 'device', entityId, 'context'] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

function nonEmpty<T>(values: readonly T[] | undefined): T[] | undefined {
  return values === undefined || values.length === 0 ? undefined : [...values];
}

/** The query of an events read or its counts. */
export function eventQuery(filter: FleetEventFilter): Record<string, unknown> {
  const out: Record<string, unknown> = {
    from: new Date(filter.from).toISOString(),
    to: new Date(filter.to).toISOString(),
  };
  const kinds = nonEmpty(filter.kinds);
  const severities = nonEmpty(filter.severities);
  const devices = nonEmpty(filter.devices);
  const teams = nonEmpty(filter.teams);
  if (kinds !== undefined) out.kind = kinds;
  if (severities !== undefined) out.severity = severities;
  if (devices !== undefined) out.device = devices;
  if (teams !== undefined) out.team = teams;
  if (filter.site !== undefined) out.site = filter.site;
  if (filter.room !== undefined) out.room = filter.room;
  if (filter.critical === true) out.critical = true;
  return out;
}

/** `GET /network/overview`. */
export async function getNetworkOverview(
  teams: readonly string[],
  signal?: AbortSignal,
): Promise<Enveloped<NetworkOverview>> {
  return unwrap<EnvelopeOf<'/api/v1/network/overview', 'get'>>(
    api().client.GET('/api/v1/network/overview', {
      params: { query: teams.length === 0 ? {} : { team: [...teams] } },
      ...signalOf(signal),
    }),
  );
}

/** The overview, refreshed every 15 seconds. */
export function useNetworkOverview(
  teams: readonly string[],
  enabled = true,
): UseQueryResult<Enveloped<NetworkOverview>> {
  return useQuery({
    queryKey: networkFleetKeys.overview(teams),
    queryFn: ({ signal }) => getNetworkOverview(teams, signal),
    enabled,
    placeholderData: keepPreviousData,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
}

export interface FleetInterfaceParams {
  readonly q?: string;
  readonly device?: string;
  readonly filters?: readonly string[];
  readonly teams?: readonly string[];
  readonly sort?: string;
}

/** `GET /network/interfaces`. */
export async function listFleetInterfaces(
  params: FleetInterfaceParams,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkFleetInterface[]>> {
  const query: Record<string, unknown> = {};
  if (params.q !== undefined && params.q !== '') query.q = params.q;
  if (params.device !== undefined) query.device = params.device;
  const filters = nonEmpty(params.filters);
  if (filters !== undefined) query.filter = filters;
  const teams = nonEmpty(params.teams);
  if (teams !== undefined) query.team = teams;
  if (params.sort !== undefined) query.sort = params.sort;
  return unwrap<EnvelopeOf<'/api/v1/network/interfaces', 'get'>>(
    api().client.GET('/api/v1/network/interfaces', {
      params: { query },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/events`: one page of the merged stream, newest first. */
export async function listFleetEvents(
  filter: FleetEventFilter,
  options: { readonly limit?: number; readonly cursor?: string } = {},
  signal?: AbortSignal,
): Promise<Enveloped<NetworkFleetEvent[]>> {
  const query = eventQuery(filter);
  query.limit = options.limit ?? FLEET_EVENTS_PAGE;
  if (options.cursor !== undefined) query.cursor = options.cursor;
  return unwrap<EnvelopeOf<'/api/v1/network/events', 'get'>>(
    api().client.GET('/api/v1/network/events', {
      params: { query },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/events/stats`. */
export async function getFleetEventStats(
  filter: FleetEventFilter,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkEventStats>> {
  return unwrap<EnvelopeOf<'/api/v1/network/events/stats', 'get'>>(
    api().client.GET('/api/v1/network/events/stats', {
      params: { query: eventQuery(filter) },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/performance/top`. */
export async function getNetworkTop(
  metric: TopMetric,
  range: { readonly from: number; readonly to: number },
  options: { readonly limit?: number; readonly teams?: readonly string[] } = {},
  signal?: AbortSignal,
): Promise<Enveloped<NetworkTop>> {
  const teams = nonEmpty(options.teams);
  const query = {
    metric,
    from: new Date(range.from).toISOString(),
    to: new Date(range.to).toISOString(),
    limit: options.limit ?? 10,
    ...(teams === undefined ? {} : { team: [...teams] }),
  };
  return unwrap<EnvelopeOf<'/api/v1/network/performance/top', 'get'>>(
    api().client.GET('/api/v1/network/performance/top', {
      params: { query },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/performance/capacity`. */
export async function getNetworkCapacity(
  teams: readonly string[],
  signal?: AbortSignal,
): Promise<Enveloped<NetworkCapacity>> {
  const query: Record<string, unknown> = { limit: 500 };
  if (teams.length > 0) query.team = [...teams];
  return unwrap<EnvelopeOf<'/api/v1/network/performance/capacity', 'get'>>(
    api().client.GET('/api/v1/network/performance/capacity', {
      params: { query },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/devices/{entityId}/context`. */
export async function getNetworkDeviceContext(
  entityId: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkDeviceContext>> {
  return unwrap<EnvelopeOf<'/api/v1/network/devices/{entityId}/context', 'get'>>(
    api().client.GET('/api/v1/network/devices/{entityId}/context', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
}

/** One device's context, refreshed every 15 seconds. */
export function useNetworkDeviceContext(
  entityId: string,
): UseQueryResult<Enveloped<NetworkDeviceContext>> {
  return useQuery({
    queryKey: networkFleetKeys.context(entityId),
    queryFn: ({ signal }) => getNetworkDeviceContext(entityId, signal),
    placeholderData: keepPreviousData,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
}

// ---------------------------------------------------------------------------------------------
// The connection tab's reads of the topology API (docs/26 §3.2, §3.3; lane TOPO-FACILITY owns the
// endpoints and their writes): the impact range of one device and its manual links.
// ---------------------------------------------------------------------------------------------

export type TopologyImpact = Schemas['TopologyImpact'];
export type TopologyImpactNode = Schemas['TopologyImpactNode'];
export type TopologyManualLinks = Schemas['TopologyManualLinks'];
export type TopologyManualLink = Schemas['TopologyManualLink'];

/** `GET /network/topology/impact?device=`: what this device takes down with it. */
export function useDeviceImpact(entityId: string): UseQueryResult<Enveloped<TopologyImpact>> {
  return useQuery({
    queryKey: ['network', 'device', entityId, 'impact'] as const,
    queryFn: ({ signal }) =>
      unwrap<EnvelopeOf<'/api/v1/network/topology/impact', 'get'>>(
        api().client.GET('/api/v1/network/topology/impact', {
          params: { query: { device: entityId } },
          ...signalOf(signal),
        }),
      ),
    placeholderData: keepPreviousData,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
}

/** `GET /network/topology/manual-links?device=`: the manual links of one device. */
export function useDeviceManualLinks(
  entityId: string,
): UseQueryResult<Enveloped<TopologyManualLinks>> {
  return useQuery({
    queryKey: ['network', 'device', entityId, 'manual-links'] as const,
    queryFn: ({ signal }) =>
      unwrap<EnvelopeOf<'/api/v1/network/topology/manual-links', 'get'>>(
        api().client.GET('/api/v1/network/topology/manual-links', {
          params: { query: { device: entityId } },
          ...signalOf(signal),
        }),
      ),
    placeholderData: keepPreviousData,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
}
