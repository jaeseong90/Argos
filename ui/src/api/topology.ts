// SPDX-License-Identifier: Apache-2.0
//
// Device topology API (docs/25 §2.4, docs/14 §4.28, ADR-0011 C-322): the graph of the visible
// devices (or of a saved map), the detail of one link, and the saved maps (list, read, create,
// update with the version read, delete), through the generated client and types.
// features/topology/model/wire.ts maps the answers onto the drawing's own types. Device names,
// vendors, interface names and site/room/rack names are Untrusted: SafeText or SafeSvgText only
// (SEC-131). A map the user may not see answers 404 like one that does not exist (PD-5); a write
// with an old version answers 409 version_conflict.
// Added by docs/26 §3.3 and §3.4 (ADR-0011 C-327): the impact range of a device ("if this device
// stops"), the manual links operators draw (global facts, every map with both devices shows them),
// and the annotations of a saved map (area boxes, text notes, sub-map nodes, utilisation labels).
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
export type TopologyMapRefWire = Schemas['TopologyMapRef'];
export type TopologyImpact = Schemas['TopologyImpact'];
export type TopologyImpactNode = Schemas['TopologyImpactNode'];
export type TopologyManualLinks = Schemas['TopologyManualLinks'];
export type TopologyManualLink = Schemas['TopologyManualLink'];
export type TopologyManualLinkEnd = Schemas['TopologyManualLinkEnd'];
export type TopologyManualLinkRequest = Schemas['TopologyManualLinkRequest'];
export type TopologyAnnotations = Schemas['TopologyAnnotations'];
export type TopologyAnnotationsRequest = Schemas['TopologyAnnotationsRequest'];
export type TopologySubmapStatus = Schemas['TopologySubmapStatus'];

/** How often the map re-reads the graph (docs/25 §2.4: 15 seconds, like the device list). */
export const TOPOLOGY_REFRESH_MS = 15_000;

export const topologyKeys = {
  all: () => ['topology'] as const,
  graph: (mapId: string | null) => ['topology', 'graph', mapId ?? ''] as const,
  link: (linkId: string, mapId: string | null) =>
    ['topology', 'link', linkId, mapId ?? ''] as const,
  maps: () => ['topology', 'maps'] as const,
  map: (mapId: string) => ['topology', 'map', mapId] as const,
  impact: (device: string, mapId: string | null) =>
    ['topology', 'impact', device, mapId ?? ''] as const,
  manualLinks: (device: string | null) => ['topology', 'manual-links', device ?? ''] as const,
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

/** `GET /network/topology/impact?device=&map=`: what the network loses if the device stops. */
export async function getTopologyImpact(
  device: string,
  mapId: string | null,
  signal?: AbortSignal,
): Promise<Enveloped<TopologyImpact>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/impact', 'get'>>(
    api().client.GET('/api/v1/network/topology/impact', {
      params: { query: mapId === null ? { device } : { device, map: mapId } },
      ...signalOf(signal),
    }),
  );
}

/**
 * The impact range of one device (null: nothing to read), refreshed with the map. The answer is
 * the same whatever the device's state, so a running device shows what would go with it.
 */
export function useTopologyImpactQuery(
  device: string | null,
  mapId: string | null,
): UseQueryResult<Enveloped<TopologyImpact>> {
  return useQuery({
    queryKey: topologyKeys.impact(device ?? '', mapId),
    queryFn: ({ signal }) => getTopologyImpact(device ?? '', mapId, signal),
    enabled: device !== null,
    staleTime: 10_000,
    refetchInterval: TOPOLOGY_REFRESH_MS,
    placeholderData: keepPreviousData,
    retry: false,
  });
}

/** `GET /network/topology/manual-links[?device=]`: the manual links (of one device). */
export async function listManualLinks(
  device: string | null,
  signal?: AbortSignal,
): Promise<Enveloped<TopologyManualLinks>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/manual-links', 'get'>>(
    api().client.GET('/api/v1/network/topology/manual-links', {
      params: { query: device === null ? {} : { device } },
      ...signalOf(signal),
    }),
  );
}

/** The manual links of every visible device, or of one device, refreshed with the map. */
export function useManualLinks(
  device: string | null,
  enabled = true,
): UseQueryResult<Enveloped<TopologyManualLinks>> {
  return useQuery({
    queryKey: topologyKeys.manualLinks(device),
    queryFn: ({ signal }) => listManualLinks(device, signal),
    enabled,
    staleTime: 10_000,
    refetchInterval: TOPOLOGY_REFRESH_MS,
    placeholderData: keepPreviousData,
    retry: false,
  });
}

// ---------------------------------------------------------------------------------------------
// Writes (operator and above; audit TOPOLOGY_MAP_CHANGED)
// ---------------------------------------------------------------------------------------------

/**
 * `POST /network/topology/manual-links`. 400 `a_device|b_device: entity_not_found`, `b_device:
 * same_device`, `a_if_index|b_if_index: interface_not_found`, `description: length|
 * control_character`; 409 `already_exists` (`a_device: duplicate`); 400 `limit_exceeded`.
 */
export async function createManualLink(
  body: TopologyManualLinkRequest,
): Promise<Enveloped<TopologyManualLink>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/manual-links', 'post'>>(
    api().client.POST('/api/v1/network/topology/manual-links', { body }),
  );
}

/** `PUT /network/topology/manual-links/{linkId}` (the whole link with the version read). */
export async function updateManualLink(
  linkId: string,
  body: TopologyManualLinkRequest,
): Promise<Enveloped<TopologyManualLink>> {
  return unwrap<EnvelopeOf<'/api/v1/network/topology/manual-links/{linkId}', 'put'>>(
    api().client.PUT('/api/v1/network/topology/manual-links/{linkId}', {
      params: { path: { linkId } },
      body,
    }),
  );
}

/** `DELETE /network/topology/manual-links/{linkId}?version=`. */
export async function deleteManualLink(linkId: string, version: number): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/network/topology/manual-links/{linkId}', {
      params: { path: { linkId }, query: { version } },
    }),
  );
}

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

/**
 * The request that keeps a map's name, description and scope and writes a new layout. The map is
 * replaced whole (absent annotations are none): `annotations` is the editor's, else the map keeps
 * the ones it has.
 */
export function layoutRequest(
  detail: TopologyMapDetail,
  layoutMode: 'auto' | 'manual',
  layout: Record<string, [number, number]>,
  version: number,
  annotations?: TopologyAnnotationsRequest | null,
): TopologyMapRequest {
  const kept = annotations === undefined ? annotationsRequest(detail.annotations) : annotations;
  return {
    name: String(detail.name),
    // An absent description is none (the request replaces the map whole).
    ...(detail.description === null ? {} : { description: String(detail.description) }),
    scope: scopeRequest(detail.scope),
    layout_mode: layoutMode,
    layout,
    version,
    ...(kept === null ? {} : { annotations: kept }),
  };
}

/**
 * A map's annotations read back as the request that keeps them; null when there are none (an
 * absent `annotations` is none, so the request leaves it out).
 */
export function annotationsRequest(
  annotations: TopologyAnnotations | null | undefined,
): TopologyAnnotationsRequest | null {
  // Answers of servers before C-327 carry no annotations.
  if (annotations === null || annotations === undefined) return null;
  const empty =
    annotations.areas.length === 0 &&
    annotations.notes.length === 0 &&
    annotations.submaps.length === 0 &&
    !annotations.utilization_labels;
  if (empty) return null;
  return {
    areas: annotations.areas.map((a) => ({
      id: a.id,
      x: a.x,
      y: a.y,
      w: a.w,
      h: a.h,
      name: String(a.name),
      color: a.color,
    })),
    notes: annotations.notes.map((n) => ({ id: n.id, x: n.x, y: n.y, text: String(n.text) })),
    submaps: annotations.submaps.map((s) => ({ id: s.id, x: s.x, y: s.y, map_id: s.map_id })),
    utilization_labels: annotations.utilization_labels,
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
