// SPDX-License-Identifier: Apache-2.0
//
// Network device monitoring API (docs/14 §4.27, docs/24 §11, ADR-0011 C-307): the reads of the
// Network screens (summary, device list and detail, interfaces, hardware, neighbours, events,
// collection state, one interface, profiles) and the administration calls (devices, CSV import,
// connection test, dependencies, interface overrides, credentials, discovery ranges and runs,
// profile reload, recommended alert rules), all through the generated client and the generated
// `Network*` types (docs/api/openapi.yaml → generated/schema.ts): a field the server renames or
// drops fails the type check, not the screen.
//
// Visibility (PD-5) is the server's: a device the user may not see answers 404 like one that does
// not exist, and the lists hold the visible devices only. Every string a device reported (sysName,
// sysDescr, ifAlias, hardware and LLDP/CDP values, facts) is Untrusted in the generated types:
// render it with SafeText only, never in a `title` attribute (SEC-124). Credential secrets are
// write-only: no answer carries them, and the forms keep what is typed in component state only.
// The cache keys of these reads live in this file only.
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

export type NetworkSummary = Schemas['NetworkSummary'];
export type NetworkDeviceRow = Schemas['NetworkDeviceRow'];
export type NetworkDeviceRef = Schemas['NetworkDeviceRef'];
export type NetworkDeviceDetail = Schemas['NetworkDeviceDetail'];
export type NetworkAvailability = Schemas['NetworkAvailability'];
export type NetworkInterface = Schemas['NetworkInterface'];
export type NetworkInterfaceRates = Schemas['NetworkInterfaceRates'];
export type NetworkInterfaceDetail = Schemas['NetworkInterfaceDetail'];
export type NetworkHardware = Schemas['NetworkHardware'];
export type NetworkNeighbor = Schemas['NetworkNeighbor'];
export type NetworkEvent = Schemas['NetworkEvent'];
export type NetworkMonitoring = Schemas['NetworkMonitoring'];
export type NetworkItemHealth = Schemas['NetworkItemHealth'];
export type NetworkProfiles = Schemas['NetworkProfiles'];
export type NetworkProfile = Schemas['NetworkProfile'];
export type NetworkDeviceSettings = Schemas['NetworkDeviceSettings'];
export type NetworkDeviceRequest = Schemas['NetworkDeviceRequest'];
export type NetworkTestRequest = Schemas['NetworkTestRequest'];
export type NetworkTestResult = Schemas['NetworkTestResult'];
export type NetworkTestStep = Schemas['NetworkTestStep'];
export type NetworkImportResult = Schemas['NetworkImportResult'];
export type NetworkCredential = Schemas['NetworkCredential'];
export type NetworkCredentialRequest = Schemas['NetworkCredentialRequest'];
export type NetworkDependencies = Schemas['NetworkDependencies'];
export type NetworkInterfaceOverrideRequest = Schemas['NetworkInterfaceOverrideRequest'];
export type NetworkRecommendedRules = Schemas['NetworkRecommendedRules'];
export type NetworkRecommendedRulesApplied = Schemas['NetworkRecommendedRulesApplied'];
export type DiscoveryRange = Schemas['RangeView'];
export type DiscoveryRangeRequest = Schemas['RangeRequest'];
export type DiscoveryRun = Schemas['RunView'];
export type DiscoveryResult = Schemas['ResultView'];
export type NetworkTrap = Schemas['NetworkTrap'];
export type NetworkTrapDetail = Schemas['NetworkTrapDetail'];
export type NetworkTrapVarbind = Schemas['NetworkTrapVarbind'];
export type NetworkTrapSettings = Schemas['NetworkTrapSettings'];
export type NetworkTrapSettingsRequest = Schemas['NetworkTrapSettingsRequest'];
export type NetworkTrapOverride = Schemas['NetworkTrapOverride'];
export type NetworkTrapOverrideRequest = Schemas['NetworkTrapOverrideRequest'];
export type NetworkTrapUnmatchedSource = Schemas['NetworkTrapUnmatchedSource'];
export type NetworkPrivacyModes = Schemas['NetworkPrivacyModes'];

/** Device states (docs/14 §4.27): `unresponsive` = SNMP silent while ping answers. */
export const DEVICE_STATES = ['down', 'unresponsive', 'unknown', 'up', 'disabled'] as const;
export type DeviceState = NetworkDeviceRow['state'];

/** Interface states (docs/24 §6.4). */
export const INTERFACE_STATES = ['down', 'degraded', 'absent', 'unknown', 'off', 'up'] as const;
export type InterfaceState = NetworkInterface['status'];

/** Item health of the collection state (docs/24 §3.6). */
export type ItemStatus = NetworkItemHealth['status'];

/** The server's page limit of the device and interface lists (NetworkQueries.MAX_LIMIT). */
export const NETWORK_PAGE_LIMIT = 200;
/** Most devices one list screen keeps loaded (five pages), then it says to search. */
export const NETWORK_LIST_MAX = 1_000;
/** Most events one read returns (the events API's limit). */
export const NETWORK_EVENTS_MAX = 500;
/** Refresh of the network screens (docs/24 §12.1: 15-second polling, no WebSocket in v1). */
export const NETWORK_REFRESH_MS = 15_000;

export interface DeviceListParams {
  readonly q?: string;
  readonly namespace?: string;
  readonly vendor?: string;
  readonly type?: string;
  readonly state?: DeviceState;
  readonly team?: string;
  readonly tag?: string;
  readonly sort?: string;
  readonly cursor?: string;
  readonly limit?: number;
}

export interface InterfaceListParams {
  readonly monitored?: 'true' | 'false' | 'all';
  readonly state?: string;
  readonly critical?: boolean;
  readonly sort?: string;
  readonly limit?: number;
  readonly cursor?: string;
}

export const networkKeys = {
  all: () => ['network'] as const,
  summary: () => ['network', 'summary'] as const,
  devices: (params: Readonly<Record<string, string | null>>) =>
    ['network', 'devices', params] as const,
  device: (entityId: string) => ['network', 'device', entityId] as const,
  read: (entityId: string, what: string, params: Readonly<Record<string, string>> = {}) =>
    ['network', 'device', entityId, what, params] as const,
  iface: (entityId: string) => ['network', 'interface', entityId] as const,
  profiles: () => ['network', 'profiles'] as const,
  traps: (params: Readonly<Record<string, string | null>>) => ['network', 'traps', params] as const,
  trap: (id: string) => ['network', 'trap', id] as const,
  admin: (what: string, id = '') => ['network', 'admin', what, id] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** Drops absent and empty query values (the generated client sends `key=` otherwise). */
function definedQuery<T extends object>(params: T): Partial<T> {
  const out: Partial<T> = {};
  for (const [key, value] of Object.entries(params) as [keyof T, T[keyof T]][]) {
    if (value !== undefined && value !== null && value !== '') {
      out[key] = value;
    }
  }
  return out;
}

// ---------------------------------------------------------------------------------------------
// Reads (viewer and above, PD-5 visibility)
// ---------------------------------------------------------------------------------------------

/** `GET /network/summary`. */
export async function getNetworkSummary(signal?: AbortSignal): Promise<Enveloped<NetworkSummary>> {
  return unwrap<EnvelopeOf<'/api/v1/network/summary', 'get'>>(
    api().client.GET('/api/v1/network/summary', { ...signalOf(signal) }),
  );
}

/** The network summary, refreshed every 15 seconds (null `enabled`: not read). */
export function useNetworkSummary(enabled = true): UseQueryResult<Enveloped<NetworkSummary>> {
  return useQuery({
    queryKey: networkKeys.summary(),
    queryFn: ({ signal }) => getNetworkSummary(signal),
    enabled,
    staleTime: 10_000,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
}

/** `GET /network/devices`: one page of the visible devices. */
export async function listNetworkDevices(
  params: DeviceListParams,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkDeviceRow[]>> {
  return unwrap<EnvelopeOf<'/api/v1/network/devices', 'get'>>(
    api().client.GET('/api/v1/network/devices', {
      params: { query: definedQuery({ limit: NETWORK_PAGE_LIMIT, ...params }) },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/devices/{entityId}`. */
export async function getNetworkDevice(
  entityId: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkDeviceDetail>> {
  return unwrap<EnvelopeOf<'/api/v1/network/devices/{entityId}', 'get'>>(
    api().client.GET('/api/v1/network/devices/{entityId}', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
}

/** One device (null id: nothing to read), refreshed every 15 seconds. */
export function useNetworkDevice(
  entityId: string | null,
): UseQueryResult<Enveloped<NetworkDeviceDetail>> {
  return useQuery({
    queryKey: networkKeys.device(entityId ?? ''),
    queryFn: ({ signal }) => getNetworkDevice(entityId ?? '', signal),
    enabled: entityId !== null,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
}

/** `GET /network/devices/{entityId}/interfaces`: one page. */
export async function listNetworkInterfaces(
  entityId: string,
  params: InterfaceListParams,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkInterface[]>> {
  return unwrap<EnvelopeOf<'/api/v1/network/devices/{entityId}/interfaces', 'get'>>(
    api().client.GET('/api/v1/network/devices/{entityId}/interfaces', {
      params: {
        path: { entityId },
        query: definedQuery({ limit: NETWORK_PAGE_LIMIT, ...params }),
      },
      ...signalOf(signal),
    }),
  );
}

/** One page of a device's interfaces, refreshed every 15 seconds. */
export function useNetworkInterfaces(
  entityId: string,
  params: InterfaceListParams,
  enabled = true,
): UseQueryResult<Enveloped<NetworkInterface[]>> {
  const key: Record<string, string> = {};
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined) {
      key[k] = String(v);
    }
  }
  return useQuery({
    queryKey: networkKeys.read(entityId, 'interfaces', key),
    queryFn: ({ signal }) => listNetworkInterfaces(entityId, params, signal),
    enabled,
    placeholderData: keepPreviousData,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
}

/** `GET /network/devices/{entityId}/hardware`. */
export async function listNetworkHardware(
  entityId: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkHardware[]>> {
  return unwrap<EnvelopeOf<'/api/v1/network/devices/{entityId}/hardware', 'get'>>(
    api().client.GET('/api/v1/network/devices/{entityId}/hardware', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/devices/{entityId}/neighbors`. */
export async function listNetworkNeighbors(
  entityId: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkNeighbor[]>> {
  return unwrap<EnvelopeOf<'/api/v1/network/devices/{entityId}/neighbors', 'get'>>(
    api().client.GET('/api/v1/network/devices/{entityId}/neighbors', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/devices/{entityId}/events` over a range (at most 90 days), newest first. */
export async function listNetworkEvents(
  entityId: string,
  range: { readonly from: number; readonly to: number },
  options: { readonly iface?: string; readonly limit?: number } = {},
  signal?: AbortSignal,
): Promise<Enveloped<NetworkEvent[]>> {
  return unwrap<EnvelopeOf<'/api/v1/network/devices/{entityId}/events', 'get'>>(
    api().client.GET('/api/v1/network/devices/{entityId}/events', {
      params: {
        path: { entityId },
        query: definedQuery({
          from: new Date(range.from).toISOString(),
          to: new Date(range.to).toISOString(),
          interface: options.iface,
          limit: options.limit ?? 200,
        }),
      },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/devices/{entityId}/monitoring`. */
export async function getNetworkMonitoring(
  entityId: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkMonitoring>> {
  return unwrap<EnvelopeOf<'/api/v1/network/devices/{entityId}/monitoring', 'get'>>(
    api().client.GET('/api/v1/network/devices/{entityId}/monitoring', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
}

/** A device read of one kind (hardware, neighbours, monitoring, events), one cache entry each. */
export function useNetworkRead<T>(
  entityId: string,
  what: string,
  params: Readonly<Record<string, string>>,
  read: (signal: AbortSignal) => Promise<Enveloped<T>>,
  options: { readonly enabled?: boolean; readonly refetchMs?: number | false } = {},
): UseQueryResult<Enveloped<T>> {
  return useQuery({
    queryKey: networkKeys.read(entityId, what, params),
    queryFn: ({ signal }) => read(signal),
    enabled: options.enabled ?? true,
    placeholderData: keepPreviousData,
    refetchInterval: options.refetchMs ?? NETWORK_REFRESH_MS,
    retry: false,
  });
}

/** `GET /network/interfaces/{entityId}`. */
export async function getNetworkInterface(
  entityId: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkInterfaceDetail>> {
  return unwrap<EnvelopeOf<'/api/v1/network/interfaces/{entityId}', 'get'>>(
    api().client.GET('/api/v1/network/interfaces/{entityId}', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
}

/** One monitored interface, refreshed every 15 seconds. */
export function useNetworkInterface(
  entityId: string | null,
): UseQueryResult<Enveloped<NetworkInterfaceDetail>> {
  return useQuery({
    queryKey: networkKeys.iface(entityId ?? ''),
    queryFn: ({ signal }) => getNetworkInterface(entityId ?? '', signal),
    enabled: entityId !== null,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
}

/** `GET /network/profiles`. */
export async function getNetworkProfiles(
  signal?: AbortSignal,
): Promise<Enveloped<NetworkProfiles>> {
  return unwrap<EnvelopeOf<'/api/v1/network/profiles', 'get'>>(
    api().client.GET('/api/v1/network/profiles', { ...signalOf(signal) }),
  );
}

export function useNetworkProfiles(): UseQueryResult<Enveloped<NetworkProfiles>> {
  return useQuery({
    queryKey: networkKeys.profiles(),
    queryFn: ({ signal }) => getNetworkProfiles(signal),
    staleTime: 30_000,
    retry: false,
  });
}

// ---------------------------------------------------------------------------------------------
// Traps (docs/24 §8; unmatched traps for administrators only)
// ---------------------------------------------------------------------------------------------

/** The longest range of the trap list (the traps API). */
export const TRAP_RANGE_MAX_MS = 90 * 24 * 60 * 60 * 1000;
/** One page of the trap list. */
export const TRAP_PAGE_LIMIT = 100;

export interface TrapListParams {
  readonly from: number;
  readonly to: number;
  readonly device?: string;
  readonly severity?: 'info' | 'warning' | 'critical';
  readonly q?: string;
  readonly match?: 'engine_id' | 'agent_addr' | 'trap_address' | 'source' | 'unmatched';
  readonly unmatched?: boolean;
  readonly cursor?: string;
}

/** `GET /network/traps`: one page, newest first. */
export async function listNetworkTraps(
  params: TrapListParams,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkTrap[]>> {
  const { from, to, ...rest } = params;
  return unwrap<EnvelopeOf<'/api/v1/network/traps', 'get'>>(
    api().client.GET('/api/v1/network/traps', {
      params: {
        query: definedQuery({
          from: new Date(from).toISOString(),
          to: new Date(to).toISOString(),
          limit: TRAP_PAGE_LIMIT,
          ...rest,
        }),
      },
      ...signalOf(signal),
    }),
  );
}

/** `GET /network/traps/{id}`: the trap with its varbinds. */
export async function getNetworkTrap(
  id: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkTrapDetail>> {
  return unwrap<EnvelopeOf<'/api/v1/network/traps/{id}', 'get'>>(
    api().client.GET('/api/v1/network/traps/{id}', {
      params: { path: { id } },
      ...signalOf(signal),
    }),
  );
}

export function useNetworkTrap(id: string | null): UseQueryResult<Enveloped<NetworkTrapDetail>> {
  return useQuery({
    queryKey: networkKeys.trap(id ?? ''),
    queryFn: ({ signal }) => getNetworkTrap(id ?? '', signal),
    enabled: id !== null,
    staleTime: 60_000,
    retry: false,
  });
}

/** `GET /admin/network/traps/settings`. */
export async function getTrapSettings(
  signal?: AbortSignal,
): Promise<Enveloped<NetworkTrapSettings>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/traps/settings', 'get'>>(
    api().client.GET('/api/v1/admin/network/traps/settings', { ...signalOf(signal) }),
  );
}

/** `PUT /admin/network/traps/settings`. */
export async function updateTrapSettings(
  body: NetworkTrapSettingsRequest,
): Promise<Enveloped<NetworkTrapSettings>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/traps/settings', 'put'>>(
    api().client.PUT('/api/v1/admin/network/traps/settings', { body }),
  );
}

/** `GET /admin/network/traps/overrides`. */
export async function listTrapOverrides(
  signal?: AbortSignal,
): Promise<Enveloped<NetworkTrapOverride[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/traps/overrides', 'get'>>(
    api().client.GET('/api/v1/admin/network/traps/overrides', { ...signalOf(signal) }),
  );
}

/** `PUT /admin/network/traps/overrides`: the list replaces the stored one. */
export async function updateTrapOverrides(
  overrides: readonly NetworkTrapOverrideRequest[],
): Promise<Enveloped<NetworkTrapOverride[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/traps/overrides', 'put'>>(
    api().client.PUT('/api/v1/admin/network/traps/overrides', {
      body: { overrides: [...overrides] },
    }),
  );
}

/** `GET /admin/network/traps/unmatched-sources`: the top sources of unmatched traps. */
export async function listUnmatchedTrapSources(
  signal?: AbortSignal,
): Promise<Enveloped<NetworkTrapUnmatchedSource[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/traps/unmatched-sources', 'get'>>(
    api().client.GET('/api/v1/admin/network/traps/unmatched-sources', {
      params: { query: { limit: 20 } },
      ...signalOf(signal),
    }),
  );
}

// ---------------------------------------------------------------------------------------------
// Administration (admin only; every change is audited by the server)
// ---------------------------------------------------------------------------------------------

/** `GET /admin/network/devices`. */
export async function listAdminDevices(
  signal?: AbortSignal,
): Promise<Enveloped<NetworkDeviceSettings[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/devices', 'get'>>(
    api().client.GET('/api/v1/admin/network/devices', { ...signalOf(signal) }),
  );
}

/** `GET /admin/network/devices/{id}`. */
export async function getAdminDevice(
  id: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkDeviceSettings>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/devices/{id}', 'get'>>(
    api().client.GET('/api/v1/admin/network/devices/{id}', {
      params: { path: { id } },
      ...signalOf(signal),
    }),
  );
}

/** `POST /admin/network/devices`. */
export async function createNetworkDevice(
  body: NetworkDeviceRequest,
): Promise<Enveloped<NetworkDeviceSettings>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/devices', 'post'>>(
    api().client.POST('/api/v1/admin/network/devices', { body }),
  );
}

/** `PUT /admin/network/devices/{id}`. */
export async function updateNetworkDevice(
  id: string,
  body: NetworkDeviceRequest,
): Promise<Enveloped<NetworkDeviceSettings>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/devices/{id}', 'put'>>(
    api().client.PUT('/api/v1/admin/network/devices/{id}', { params: { path: { id } }, body }),
  );
}

/** `DELETE /admin/network/devices/{id}`. */
export async function deleteNetworkDevice(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/admin/network/devices/{id}', { params: { path: { id } } }),
  );
}

/** `POST /admin/network/devices/import` (`dry_run` validates only). */
export async function importNetworkDevices(
  csv: string,
  dryRun: boolean,
): Promise<Enveloped<NetworkImportResult>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/devices/import', 'post'>>(
    api().client.POST('/api/v1/admin/network/devices/import', {
      body: { csv, dry_run: dryRun },
    }),
  );
}

/** `POST /admin/network/devices/test` (nothing stored; 10 per minute per user). */
export async function testNetworkDevice(
  body: NetworkTestRequest,
): Promise<Enveloped<NetworkTestResult>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/devices/test', 'post'>>(
    api().client.POST('/api/v1/admin/network/devices/test', { body }),
  );
}

/** `GET /admin/network/devices/{id}/dependencies`. */
export async function getNetworkDependencies(
  id: string,
  signal?: AbortSignal,
): Promise<Enveloped<NetworkDependencies>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/devices/{id}/dependencies', 'get'>>(
    api().client.GET('/api/v1/admin/network/devices/{id}/dependencies', {
      params: { path: { id } },
      ...signalOf(signal),
    }),
  );
}

/** `PUT /admin/network/devices/{id}/dependencies`: the upstream devices (at most 8). */
export async function updateNetworkDependencies(
  id: string,
  parents: readonly string[],
): Promise<Enveloped<NetworkDependencies>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/devices/{id}/dependencies', 'put'>>(
    api().client.PUT('/api/v1/admin/network/devices/{id}/dependencies', {
      params: { path: { id } },
      body: { parents: [...parents] },
    }),
  );
}

/** `PUT /admin/network/interfaces/{entityId}`: monitoring, speed and critical overrides. */
export async function overrideNetworkInterface(
  entityId: string,
  body: NetworkInterfaceOverrideRequest,
): Promise<Enveloped<NetworkInterface>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/interfaces/{entityId}', 'put'>>(
    api().client.PUT('/api/v1/admin/network/interfaces/{entityId}', {
      params: { path: { entityId } },
      body,
    }),
  );
}

/** `POST /admin/network/profiles/reload`. */
export async function reloadNetworkProfiles(): Promise<Enveloped<NetworkProfiles>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/profiles/reload', 'post'>>(
    api().client.POST('/api/v1/admin/network/profiles/reload', {}),
  );
}

/** `GET /admin/network/credentials`. */
export async function listNetworkCredentials(
  signal?: AbortSignal,
): Promise<Enveloped<NetworkCredential[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/credentials', 'get'>>(
    api().client.GET('/api/v1/admin/network/credentials', { ...signalOf(signal) }),
  );
}

/** `POST /admin/network/credentials` (secrets write-only). */
export async function createNetworkCredential(
  body: NetworkCredentialRequest,
): Promise<Enveloped<NetworkCredential>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/credentials', 'post'>>(
    api().client.POST('/api/v1/admin/network/credentials', { body }),
  );
}

/** `PUT /admin/network/credentials/{id}`: a secret left out is kept. */
export async function updateNetworkCredential(
  id: string,
  body: NetworkCredentialRequest,
): Promise<Enveloped<NetworkCredential>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/credentials/{id}', 'put'>>(
    api().client.PUT('/api/v1/admin/network/credentials/{id}', { params: { path: { id } }, body }),
  );
}

/** `DELETE /admin/network/credentials/{id}`. */
export async function deleteNetworkCredential(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/admin/network/credentials/{id}', { params: { path: { id } } }),
  );
}

/** `GET /admin/network/discovery/ranges`. */
export async function listDiscoveryRanges(
  signal?: AbortSignal,
): Promise<Enveloped<DiscoveryRange[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/discovery/ranges', 'get'>>(
    api().client.GET('/api/v1/admin/network/discovery/ranges', { ...signalOf(signal) }),
  );
}

/** `POST /admin/network/discovery/ranges`. */
export async function createDiscoveryRange(
  body: DiscoveryRangeRequest,
): Promise<Enveloped<DiscoveryRange>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/discovery/ranges', 'post'>>(
    api().client.POST('/api/v1/admin/network/discovery/ranges', { body }),
  );
}

/** `PUT /admin/network/discovery/ranges/{id}`. */
export async function updateDiscoveryRange(
  id: string,
  body: DiscoveryRangeRequest,
): Promise<Enveloped<DiscoveryRange>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/discovery/ranges/{id}', 'put'>>(
    api().client.PUT('/api/v1/admin/network/discovery/ranges/{id}', {
      params: { path: { id } },
      body,
    }),
  );
}

/** `DELETE /admin/network/discovery/ranges/{id}` (found devices stay). */
export async function deleteDiscoveryRange(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/admin/network/discovery/ranges/{id}', {
      params: { path: { id } },
    }),
  );
}

/** `POST /admin/network/discovery/ranges/{id}/run` (202; one run at a time). */
export async function runDiscovery(id: string): Promise<Enveloped<DiscoveryRun>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/discovery/ranges/{id}/run', 'post'>>(
    api().client.POST('/api/v1/admin/network/discovery/ranges/{id}/run', {
      params: { path: { id } },
    }),
  );
}

/** `GET /admin/network/discovery/ranges/{id}/runs`. */
export async function listDiscoveryRuns(
  id: string,
  signal?: AbortSignal,
): Promise<Enveloped<DiscoveryRun[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/discovery/ranges/{id}/runs', 'get'>>(
    api().client.GET('/api/v1/admin/network/discovery/ranges/{id}/runs', {
      params: { path: { id }, query: { limit: 20 } },
      ...signalOf(signal),
    }),
  );
}

/** `GET /admin/network/discovery/runs/{runId}/results`. */
export async function listDiscoveryResults(
  runId: string,
  signal?: AbortSignal,
): Promise<Enveloped<DiscoveryResult[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/discovery/runs/{runId}/results', 'get'>>(
    api().client.GET('/api/v1/admin/network/discovery/runs/{runId}/results', {
      params: { path: { runId }, query: { limit: 1000 } },
      ...signalOf(signal),
    }),
  );
}

/** `GET /admin/network/recommended-rules`. */
export async function getRecommendedRules(
  signal?: AbortSignal,
): Promise<Enveloped<NetworkRecommendedRules>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/recommended-rules', 'get'>>(
    api().client.GET('/api/v1/admin/network/recommended-rules', { ...signalOf(signal) }),
  );
}

/** `POST /admin/network/recommended-rules/apply` (absent keys: every recommended template). */
export async function applyRecommendedRules(
  keys?: readonly string[],
): Promise<Enveloped<NetworkRecommendedRulesApplied>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/network/recommended-rules/apply', 'post'>>(
    api().client.POST('/api/v1/admin/network/recommended-rules/apply', {
      body: keys === undefined ? {} : { keys: [...keys] },
    }),
  );
}

/** An admin read, one cache entry per kind and id. */
export function useNetworkAdminRead<T>(
  what: string,
  id: string,
  read: (signal: AbortSignal) => Promise<Enveloped<T>>,
  options: { readonly enabled?: boolean; readonly refetchMs?: number | false } = {},
): UseQueryResult<Enveloped<T>> {
  return useQuery({
    queryKey: networkKeys.admin(what, id),
    queryFn: ({ signal }) => read(signal),
    enabled: options.enabled ?? true,
    refetchInterval: options.refetchMs ?? false,
    retry: false,
  });
}
