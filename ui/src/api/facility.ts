// SPDX-License-Identifier: Apache-2.0
//
// Facility views API (docs/25 §3, docs/14 §4.28, ADR-0011 C-322): the sites with their rooms, one
// room's floor plan, one rack's elevation, where an entity is mounted, the edits of sites, rooms,
// racks, structures and mounted items (each with the version read: 409 version_conflict), and the
// CSV import (dry run, then apply). Through the generated client and the generated `Facility*`
// types (docs/api/openapi.yaml → generated/schema.ts); features/facility/model/wire.ts maps the
// answers onto the drawings' own types. Every name, label and note is Untrusted (SafeText or
// SafeSvgText only, SEC-131). An item whose entity the user may not see carries no name, label,
// notes, status or metrics (`target: hidden`, SEC-132). The cache keys of these reads live in this
// file only.
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

export type FacilitySite = Schemas['FacilitySite'];
export type FacilityRoomSummary = Schemas['FacilityRoomSummary'];
export type FacilityRoom = Schemas['FacilityRoom'];
export type FacilityRackCell = Schemas['FacilityRackCell'];
export type FacilityStructure = Schemas['FacilityStructure'];
export type FacilityRack = Schemas['FacilityRack'];
export type FacilityRackItem = Schemas['FacilityRackItem'];
export type FacilityMetrics = Schemas['FacilityMetrics'];
export type FacilityCounts = Schemas['FacilityCounts'];
export type FacilityLocation = Schemas['FacilityLocation'];
/**
 * A request body as the screens write it: a field the server may go without may be null (no
 * value, a new object's version); nulls are left out of the body sent (absent = no value).
 */
type Loose<T> = { [K in keyof T]: undefined extends T[K] ? T[K] | null : T[K] };

export type FacilitySiteRequest = Loose<Schemas['FacilitySiteRequest']>;
export type FacilityRoomRequest = Loose<Schemas['FacilityRoomRequest']>;
export type FacilityRackRequest = Loose<Schemas['FacilityRackRequest']>;
export type FacilityStructureRequest = Loose<Schemas['FacilityStructureRequest']>;
export type FacilityItemRequest = Loose<Schemas['FacilityItemRequest']>;

/** The body without its null fields. */
export function compact<T extends object>(body: Loose<T>): T {
  return Object.fromEntries(
    Object.entries(body).filter(([, value]) => value !== null && value !== undefined),
  ) as T;
}
export type FacilityImportResult = Schemas['FacilityImportResult'];
export type FacilityImportRow = Schemas['FacilityImportRow'];

/** How often the facility screens re-read their status (docs/25 §3.4: 15 seconds). */
export const FACILITY_REFRESH_MS = 15_000;

export const facilityKeys = {
  all: () => ['facility'] as const,
  sites: () => ['facility', 'sites'] as const,
  room: (roomId: string) => ['facility', 'room', roomId] as const,
  rack: (rackId: string) => ['facility', 'rack', rackId] as const,
  locate: (entityId: string) => ['facility', 'locate', entityId] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

// ---------------------------------------------------------------------------------------------
// Reads (viewer and above)
// ---------------------------------------------------------------------------------------------

/** `GET /facility/sites`: every site with its rooms and their status. */
export async function listFacilitySites(signal?: AbortSignal): Promise<Enveloped<FacilitySite[]>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/sites', 'get'>>(
    api().client.GET('/api/v1/facility/sites', { ...signalOf(signal) }),
  );
}

export function useFacilitySites(enabled = true): UseQueryResult<Enveloped<FacilitySite[]>> {
  return useQuery({
    queryKey: facilityKeys.sites(),
    queryFn: ({ signal }) => listFacilitySites(signal),
    enabled,
    staleTime: 10_000,
    refetchInterval: FACILITY_REFRESH_MS,
    placeholderData: keepPreviousData,
    retry: false,
  });
}

/** `GET /facility/rooms/{roomId}`. */
export async function getFacilityRoom(
  roomId: string,
  signal?: AbortSignal,
): Promise<Enveloped<FacilityRoom>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/rooms/{roomId}', 'get'>>(
    api().client.GET('/api/v1/facility/rooms/{roomId}', {
      params: { path: { roomId } },
      ...signalOf(signal),
    }),
  );
}

export function useFacilityRoom(roomId: string | null): UseQueryResult<Enveloped<FacilityRoom>> {
  return useQuery({
    queryKey: facilityKeys.room(roomId ?? ''),
    queryFn: ({ signal }) => getFacilityRoom(roomId ?? '', signal),
    enabled: roomId !== null,
    staleTime: 10_000,
    refetchInterval: FACILITY_REFRESH_MS,
    placeholderData: keepPreviousData,
    retry: false,
  });
}

/** `GET /facility/racks/{rackId}`. */
export async function getFacilityRack(
  rackId: string,
  signal?: AbortSignal,
): Promise<Enveloped<FacilityRack>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/racks/{rackId}', 'get'>>(
    api().client.GET('/api/v1/facility/racks/{rackId}', {
      params: { path: { rackId } },
      ...signalOf(signal),
    }),
  );
}

export function useFacilityRack(rackId: string | null): UseQueryResult<Enveloped<FacilityRack>> {
  return useQuery({
    queryKey: facilityKeys.rack(rackId ?? ''),
    queryFn: ({ signal }) => getFacilityRack(rackId ?? '', signal),
    enabled: rackId !== null,
    staleTime: 10_000,
    refetchInterval: FACILITY_REFRESH_MS,
    placeholderData: keepPreviousData,
    retry: false,
  });
}

/** `GET /facility/locate?entity=`: the racks an entity is mounted in (empty when none). */
export async function locateEntity(
  entityId: string,
  signal?: AbortSignal,
): Promise<Enveloped<FacilityLocation[]>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/locate', 'get'>>(
    api().client.GET('/api/v1/facility/locate', {
      params: { query: { entity: entityId } },
      ...signalOf(signal),
    }),
  );
}

export function useEntityLocation(
  entityId: string | null,
): UseQueryResult<Enveloped<FacilityLocation[]>> {
  return useQuery({
    queryKey: facilityKeys.locate(entityId ?? ''),
    queryFn: ({ signal }) => locateEntity(entityId ?? '', signal),
    enabled: entityId !== null,
    staleTime: 60_000,
    retry: false,
  });
}

// ---------------------------------------------------------------------------------------------
// Writes (operator and above; audit FACILITY_CHANGED, the import FACILITY_IMPORTED)
// ---------------------------------------------------------------------------------------------

export async function createFacilitySite(body: FacilitySiteRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/sites', 'post'>>(
    api().client.POST('/api/v1/facility/sites', { body: compact(body) }),
  );
}

export async function updateFacilitySite(siteId: string, body: FacilitySiteRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/sites/{siteId}', 'put'>>(
    api().client.PUT('/api/v1/facility/sites/{siteId}', {
      params: { path: { siteId } },
      body: compact(body),
    }),
  );
}

export async function deleteFacilitySite(siteId: string, version: number): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/facility/sites/{siteId}', {
      params: { path: { siteId }, query: { version } },
    }),
  );
}

export async function createFacilityRoom(body: FacilityRoomRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/rooms', 'post'>>(
    api().client.POST('/api/v1/facility/rooms', { body: compact(body) }),
  );
}

export async function updateFacilityRoom(roomId: string, body: FacilityRoomRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/rooms/{roomId}', 'put'>>(
    api().client.PUT('/api/v1/facility/rooms/{roomId}', {
      params: { path: { roomId } },
      body: compact(body),
    }),
  );
}

export async function deleteFacilityRoom(roomId: string, version: number): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/facility/rooms/{roomId}', {
      params: { path: { roomId }, query: { version } },
    }),
  );
}

export async function createFacilityRack(body: FacilityRackRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/racks', 'post'>>(
    api().client.POST('/api/v1/facility/racks', { body: compact(body) }),
  );
}

export async function updateFacilityRack(rackId: string, body: FacilityRackRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/racks/{rackId}', 'put'>>(
    api().client.PUT('/api/v1/facility/racks/{rackId}', {
      params: { path: { rackId } },
      body: compact(body),
    }),
  );
}

export async function deleteFacilityRack(rackId: string, version: number): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/facility/racks/{rackId}', {
      params: { path: { rackId }, query: { version } },
    }),
  );
}

export async function createFacilityStructure(body: FacilityStructureRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/structures', 'post'>>(
    api().client.POST('/api/v1/facility/structures', { body: compact(body) }),
  );
}

export async function updateFacilityStructure(structureId: string, body: FacilityStructureRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/structures/{structureId}', 'put'>>(
    api().client.PUT('/api/v1/facility/structures/{structureId}', {
      params: { path: { structureId } },
      body: compact(body),
    }),
  );
}

export async function deleteFacilityStructure(structureId: string, version: number): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/facility/structures/{structureId}', {
      params: { path: { structureId }, query: { version } },
    }),
  );
}

export async function createFacilityItem(body: FacilityItemRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/items', 'post'>>(
    api().client.POST('/api/v1/facility/items', { body: compact(body) }),
  );
}

export async function updateFacilityItem(itemId: string, body: FacilityItemRequest) {
  return unwrap<EnvelopeOf<'/api/v1/facility/items/{itemId}', 'put'>>(
    api().client.PUT('/api/v1/facility/items/{itemId}', {
      params: { path: { itemId } },
      body: compact(body),
    }),
  );
}

export async function deleteFacilityItem(itemId: string, version: number): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/facility/items/{itemId}', {
      params: { path: { itemId }, query: { version } },
    }),
  );
}

/** `POST /facility/import`: `dryRun` checks every row and changes nothing. */
export async function importFacility(
  csv: string,
  dryRun: boolean,
): Promise<Enveloped<FacilityImportResult>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/import', 'post'>>(
    api().client.POST('/api/v1/facility/import', { body: { csv, dry_run: dryRun } }),
  );
}

// ---------------------------------------------------------------------------------------------
// Edit sessions, unplaced entities and find (docs/26 4.2, 4.6, 3.1.6, ADR-0011 C-328)
// ---------------------------------------------------------------------------------------------

export type FacilityRoomBatchOp = Schemas['FacilityRoomBatchOp'];
export type FacilityRoomBatchRequest = Schemas['FacilityRoomBatchRequest'];
export type FacilityRoomPatch = Schemas['FacilityRoomPatch'];
export type FacilityRoomBatchResult = Schemas['FacilityRoomBatchResult'];
export type FacilityRackBatchOp = Schemas['FacilityRackBatchOp'];
export type FacilityRackBatchRequest = Schemas['FacilityRackBatchRequest'];
export type FacilityRackBatchResult = Schemas['FacilityRackBatchResult'];
export type FacilityBatchCreated = Schemas['FacilityBatchCreated'];
export type FacilityEntity = Schemas['FacilityEntity'];
export type FacilityUnplacedEntity = Schemas['FacilityUnplacedEntity'];
export type FacilitySearchHit = Schemas['FacilitySearchHit'];
export type FacilityEntityKind = FacilityEntity['kind'];

/**
 * `POST /facility/rooms/{roomId}/batch`: every change of a floor plan edit session in one
 * transaction (at most 500 operations); `dry_run` checks the final layout and changes nothing.
 */
export async function batchFacilityRoom(
  roomId: string,
  body: FacilityRoomBatchRequest,
): Promise<Enveloped<FacilityRoomBatchResult>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/rooms/{roomId}/batch', 'post'>>(
    api().client.POST('/api/v1/facility/rooms/{roomId}/batch', {
      params: { path: { roomId } },
      body,
    }),
  );
}

/** `POST /facility/racks/{rackId}/batch`: every change of a rack edit session (at most 200). */
export async function batchFacilityRack(
  rackId: string,
  body: FacilityRackBatchRequest,
): Promise<Enveloped<FacilityRackBatchResult>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/racks/{rackId}/batch', 'post'>>(
    api().client.POST('/api/v1/facility/racks/{rackId}/batch', {
      params: { path: { rackId } },
      body,
    }),
  );
}

/**
 * `GET /facility/unplaced`: the monitored entities no rack holds, by name, a page of 200 at a time
 * (`meta.next_cursor` while there are more).
 */
export async function listUnplacedEntities(
  query: {
    readonly kind?: FacilityEntityKind | null;
    readonly q?: string;
    readonly cursor?: string | null;
  },
  signal?: AbortSignal,
): Promise<Enveloped<FacilityUnplacedEntity[]>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/unplaced', 'get'>>(
    api().client.GET('/api/v1/facility/unplaced', {
      params: {
        query: {
          ...(query.kind === null || query.kind === undefined ? {} : { kind: query.kind }),
          ...(query.q === undefined || query.q === '' ? {} : { q: query.q }),
          ...(query.cursor === null || query.cursor === undefined ? {} : { cursor: query.cursor }),
        },
      },
      ...signalOf(signal),
    }),
  );
}

/** `GET /facility/search?q=`: where a device, a label or a rack is (at most 50 hits). */
export async function searchFacility(
  q: string,
  signal?: AbortSignal,
): Promise<Enveloped<FacilitySearchHit[]>> {
  return unwrap<EnvelopeOf<'/api/v1/facility/search', 'get'>>(
    api().client.GET('/api/v1/facility/search', {
      params: { query: { q } },
      ...signalOf(signal),
    }),
  );
}

/** Most characters of a facility search (docs/14 §4.28). */
export const FACILITY_SEARCH_MAX = 64;

export function useFacilitySearch(q: string): UseQueryResult<Enveloped<FacilitySearchHit[]>> {
  const text = q.trim().slice(0, FACILITY_SEARCH_MAX);
  return useQuery({
    queryKey: [...facilityKeys.all(), 'search', text] as const,
    queryFn: ({ signal }) => searchFacility(text, signal),
    enabled: text !== '',
    staleTime: 30_000,
    placeholderData: keepPreviousData,
    retry: false,
  });
}
