// SPDX-License-Identifier: Apache-2.0
//
// Device topology API (docs/25 §2.4, docs/14 §4.28, ADR-0011 C-322): the graph of the visible
// devices (or of a saved map), the detail of one link, and the saved maps (list, read, create,
// update with the version read, delete), through the generated client and types.
// features/topology/model/wire.ts maps the answers onto the drawing's own types. Device names,
// vendors, interface names and site/room/rack names are Untrusted: SafeText or SafeSvgText only
// (SEC-131). A map the user may not see answers 404 like one that does not exist (PD-5); a write
// with an old version answers 409 version_conflict.
// The cache keys of these reads live in this file only.
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

export type NetworkTopology = Schemas['NetworkTopology'];
export type TopologyNodeWire = Schemas['TopologyNode'];
export type TopologyLinkWire = Schemas['TopologyLink'];
export type TopologyLinkDetailWire = Schemas['TopologyLinkDetail'];
export type TopologyLinkEndDetailWire = Schemas['TopologyLinkEndDetail'];
export type TopologyMapSummary = Schemas['TopologyMapSummary'];
export type TopologyMapDetail = Schemas['TopologyMapDetail'];
export type TopologyMapRequest = Schemas['TopologyMapRequest'];
export type TopologyScope = Schemas['TopologyScope'];

/** How often the map re-reads the graph (docs/25 §2.4: 15 seconds, like the device list). */
export const TOPOLOGY_REFRESH_MS = 15_000;

export const topologyKeys = {
  all: () => ['topology'] as const,
  graph: (mapId: string | null) => ['topology', 'graph', mapId ?? ''] as const,
  link: (linkId: string, mapId: string | null) =>
    ['topology', 'link', linkId, mapId ?? ''] as const,
  maps: () => ['topology', 'maps'] as const,
  map: (mapId: string) => ['topology', 'map', mapId] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

// ---------------------------------------------------------------------------------------------
// Reads
// ---------------------------------------------------------------------------------------------

/** `GET /network/topology` (a saved map's scope and layout with `map`). */
export async function getTopology(
  mapId: string | null,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkTopology>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology', 'get'>>(
    api().client.GET('/api/v1/network/topology', {
      params: { query: mapId === null ? {} : { map: mapId } },
      ...signalOf(signal),
    }),
  );
}

/** The graph, refreshed every 15 seconds; the last answer stays while a refresh fails. */
export function useTopology(
  mapId: string | null,
  enabled = true,
): UseQueryResult<Enveloped<NetworkTopology>> {
  return useQuery({
    queryKey: topologyKeys.graph(mapId),
    queryFn: ({ signal }) => getTopology(mapId, signal),
    enabled,
    staleTime: 10_000,
    refetchInterval: TOPOLOGY_REFRESH_MS,
    placeholderData: keepPreviousData,
    retry: false,
  });
}

/** `GET /network/topology/links/{linkId}`. */
export async function getTopologyLink(
  linkId: string,
  mapId: string | null,
  signal?: AbortSignal,
): Promise<Enveloped<TopologyLinkDetailWire>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/links/{linkId}', 'get'>>(
    api().client.GET('/api/v1/network/topology/links/{linkId}', {
      params: { path: { linkId }, query: mapId === null ? {} : { map: mapId } },
      ...signalOf(signal),
    }),
  );
}

/** One link's detail (null id: nothing to read), refreshed with the map. */
export function useTopologyLink(
  linkId: string | null,
  mapId: string | null,
): UseQueryResult<Enveloped<TopologyLinkDetailWire>> {
  return useQuery({
    queryKey: topologyKeys.link(linkId ?? '', mapId),
    queryFn: ({ signal }) => getTopologyLink(linkId ?? '', mapId, signal),
    enabled: linkId !== null,
    refetchInterval: TOPOLOGY_REFRESH_MS,
    retry: false,
  });
}

/** `GET /network/topology/maps`. */
export async function listTopologyMaps(
  signal?: AbortSignal,
): Promise<Enveloped<TopologyMapSummary[]>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/maps', 'get'>>(
    api().client.GET('/api/v1/network/topology/maps', { ...signalOf(signal) }),
  );
}

export function useTopologyMaps(enabled = true): UseQueryResult<Enveloped<TopologyMapSummary[]>> {
  return useQuery({
    queryKey: topologyKeys.maps(),
    queryFn: ({ signal }) => listTopologyMaps(signal),
    enabled,
    staleTime: 30_000,
    retry: false,
  });
}

/** `GET /network/topology/maps/{mapId}`. */
export async function getTopologyMap(
  mapId: string,
  signal?: AbortSignal,
): Promise<Enveloped<TopologyMapDetail>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/maps/{mapId}', 'get'>>(
    api().client.GET('/api/v1/network/topology/maps/{mapId}', {
      params: { path: { mapId } },
      ...signalOf(signal),
    }),
  );
}

export function useTopologyMap(mapId: string | null): UseQueryResult<Enveloped<TopologyMapDetail>> {
  return useQuery({
    queryKey: topologyKeys.map(mapId ?? ''),
    queryFn: ({ signal }) => getTopologyMap(mapId ?? '', signal),
    enabled: mapId !== null,
    retry: false,
  });
}

// ---------------------------------------------------------------------------------------------
// Writes (operator and above; audit TOPOLOGY_MAP_CHANGED)
// ---------------------------------------------------------------------------------------------

/** `POST /network/topology/maps`. */
export async function createTopologyMap(
  body: TopologyMapRequest,
): Promise<Enveloped<TopologyMapDetail>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/maps', 'post'>>(
    api().client.POST('/api/v1/network/topology/maps', { body }),
  );
}

/** `PUT /network/topology/maps/{mapId}` (`version`: the version read; 409 version_conflict). */
export async function updateTopologyMap(
  mapId: string,
  body: TopologyMapRequest,
): Promise<Enveloped<TopologyMapDetail>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/maps/{mapId}', 'put'>>(
    api().client.PUT('/api/v1/network/topology/maps/{mapId}', {
      params: { path: { mapId } },
      body,
    }),
  );
}

/** `DELETE /network/topology/maps/{mapId}`. */
export async function deleteTopologyMap(mapId: string, version: number): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/network/topology/maps/{mapId}', {
      params: { path: { mapId }, query: { version } },
    }),
  );
}

/** The request that keeps a map's name, description and scope and writes a new layout. */
export function layoutRequest(
  detail: TopologyMapDetail,
  layoutMode: 'auto' | 'manual',
  layout: Record<string, [number, number]>,
  version: number,
): TopologyMapRequest {
  return {
    name: String(detail.name),
    // An absent description is none (the request replaces the map whole).
    ...(detail.description === null ? {} : { description: String(detail.description) }),
    scope: scopeRequest(detail.scope),
    layout_mode: layoutMode,
    layout,
    version,
  };
}

/** A scope read back as the request that keeps it. */
export function scopeRequest(scope: TopologyScope): TopologyMapRequest['scope'] {
  return {
    teams: scope.teams.map(String),
    namespaces: [...scope.namespaces],
    device_types: [...scope.device_types],
    tags: scope.tags.map(String),
    devices: [...scope.devices],
    include_unmanaged: scope.include_unmanaged,
    include_dependencies: scope.include_dependencies,
    util_threshold: scope.util_threshold,
  };
}
