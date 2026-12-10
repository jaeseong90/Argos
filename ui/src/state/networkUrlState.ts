// SPDX-License-Identifier: Apache-2.0
//
// URL state of the Network screens (docs/24 §12, ADR-0011 C-307): the device list's search and
// filters (the team filter is the top bar's), one device's tab and interface filters, the
// administration's tab. Built from the shared field kinds of urlState.ts (docs/15 §4.2), kept in
// a file of its own so the network screens add their keys without touching the other schemas.
import { z } from '../app/zod';

import {
  CommonQ,
  enumField,
  flagField,
  stringField,
  textField,
  type UrlField,
  type UrlSchema,
  type UrlStateOf,
} from './urlState';

/** Device states the list filter takes (`all` = no filter; docs/14 §4.27). */
export const NETWORK_STATE_FILTERS = [
  'all',
  'down',
  'unresponsive',
  'unknown',
  'up',
  'disabled',
] as const;

/**
 * The device list `/network`: search (`q`: name, address or sysName, server-side), state,
 * vendor, device type, namespace, tag (`key` or `key:value`) and team (a team name: the link of the
 * team administration screen, ADR-0011 C-307 PD-5; while present it stands for the top bar's team
 * filter). The sort is CommonQ `sort`.
 */
/** How the device list groups its rows (docs/26 §3.1.2); `none` = one table. */
export const NETWORK_LIST_GROUPS = ['none', 'site', 'type', 'vendor', 'team'] as const;
export type NetworkListGroup = (typeof NETWORK_LIST_GROUPS)[number];

export const NetworkListQ = {
  ...CommonQ,
  q: textField('q'),
  state: enumField('state', NETWORK_STATE_FILTERS, 'all'),
  vendor: textField('vendor'),
  type: textField('type'),
  namespace: textField('namespace'),
  tag: textField('tag'),
  team: textField('team'),
  group: enumField('group', NETWORK_LIST_GROUPS, 'none'),
} as const satisfies UrlSchema;

export type NetworkListState = UrlStateOf<typeof NetworkListQ>;

/**
 * The keys of the device list that the old `/network` address carried (before the network area
 * got its overview, docs/26 §3.1): such an address goes on to `/network/devices` with its query.
 */
export const NETWORK_LIST_KEYS = [
  'q',
  'state',
  'vendor',
  'type',
  'namespace',
  'tag',
  'team',
  'group',
] as const;

/** The network overview `/network` (docs/26 §3.1.1): the current state, the global keys only. */
export const NetworkOverviewQ = { ...CommonQ } as const satisfies UrlSchema;

/** Quick filters of the interface list (docs/26 §3.1.3); several apply together. */
export const INTERFACE_QUICK_FILTERS = [
  'down',
  'critical',
  'util',
  'errors',
  'speed',
  'flapping',
] as const;
export type InterfaceQuickFilter = (typeof INTERFACE_QUICK_FILTERS)[number];

const ENTITY_ID = z.string().regex(/^[0-9]{1,20}$/);
const UUID_TEXT = z.string().regex(/^[0-9a-f-]{36}$/);

/**
 * The interfaces of every device `/network/interfaces` (docs/26 §3.1.3): search (`q`: interface
 * name, alias, description or device name), the quick filters (`filter`: a comma list of
 * {@link INTERFACE_QUICK_FILTERS}) and one device. The sort is CommonQ `sort`.
 */
export const NetworkInterfacesQ = {
  ...CommonQ,
  q: textField('q'),
  filter: stringField(
    'filter',
    z
      .string()
      .regex(
        /^(down|critical|util|errors|speed|flapping)(,(down|critical|util|errors|speed|flapping)){0,5}$/,
      ),
  ),
  device: stringField('device', ENTITY_ID),
} as const satisfies UrlSchema;

export type NetworkInterfacesState = UrlStateOf<typeof NetworkInterfacesQ>;

/** The views of the events screen: the merged stream, or the trap list with its filters. */
export const NETWORK_EVENT_VIEWS = ['stream', 'traps'] as const;
/** The line kinds of the stream filter (`all` = every kind). */
export const NETWORK_EVENT_SOURCES = ['all', 'state', 'trap', 'alert'] as const;
/** The stream's grouping. */
export const NETWORK_EVENT_GROUPS = ['none', 'device'] as const;

/** The tabs of one device (docs/24 §12.2). Settings is the administrators' tab. */
/**
 * The tabs of one device (docs/26 §3.2): `ports` (the port panel) and `connection` (was
 * `neighbors`: neighbours, manual links, dependencies and the impact range) came with the network
 * area; an old `tab=neighbors` link opens the connection tab.
 */
export const NETWORK_DEVICE_TABS = [
  'overview',
  'interfaces',
  'ports',
  'hardware',
  'connection',
  'events',
  'metrics',
  'settings',
  'collection',
] as const;

export type NetworkDeviceTab = (typeof NETWORK_DEVICE_TABS)[number];

/** Old device tab names still found in links, and the tab each one opens now. */
const DEVICE_TAB_ALIASES: Readonly<Record<string, NetworkDeviceTab>> = { neighbors: 'connection' };

function deviceTabField(): UrlField<NetworkDeviceTab> {
  const base = enumField('tab', NETWORK_DEVICE_TABS, 'overview');
  return {
    ...base,
    parse(params) {
      const value = params.get('tab');
      const alias = value === null ? undefined : DEVICE_TAB_ALIASES[value];
      if (alias === undefined) {
        return base.parse(params);
      }
      const copy = new URLSearchParams(params);
      copy.set('tab', alias);
      return base.parse(copy);
    },
  };
}

/** The interface list filters of one device. */
export const INTERFACE_STATE_FILTERS = [
  'all',
  'down',
  'degraded',
  'up',
  'off',
  'absent',
  'unknown',
] as const;

export const INTERFACE_SORTS = [
  'index',
  'name',
  'status',
  'utilization',
  'traffic',
  'errors',
] as const;

export type InterfaceSort = (typeof INTERFACE_SORTS)[number];

/**
 * One device `/network/devices/:entityId`: the tab, the interface list's state filter, monitored
 * selection (monitored, all, not monitored), critical-only flag and sort, and the event type
 * filter of the events tab.
 */
export const NetworkDeviceQ = {
  ...CommonQ,
  tab: deviceTabField(),
  ifstate: enumField('ifstate', INTERFACE_STATE_FILTERS, 'all'),
  monitored: enumField('monitored', ['true', 'all', 'false'], 'true'),
  critical: flagField('critical'),
  ifsort: enumField('ifsort', INTERFACE_SORTS, 'index'),
  ifq: textField('ifq'),
  event: stringField('event', z.string().regex(/^[a-z_]{1,32}$/)),
  /**
   * The events tab's source (docs/26 §3.2): `all`, `trap` and `alert` are the merged stream of the
   * events screen for this device; `state` is the device's state-event table with its type filter.
   */
  evsource: enumField('evsource', NETWORK_EVENT_SOURCES, 'all'),
} as const satisfies UrlSchema;

export type NetworkDeviceState = UrlStateOf<typeof NetworkDeviceQ>;

/** One interface `/network/interfaces/:entityId`: the global keys only. */
export const NetworkInterfaceQ = { ...CommonQ } as const satisfies UrlSchema;

/** Trap severities the trap list filter takes (`all` = no filter). */
export const TRAP_SEVERITY_FILTERS = ['all', 'critical', 'warning', 'info'] as const;
/** How a trap was matched to its device (docs/24 §8.4); `all` = no filter. */
export const TRAP_MATCH_FILTERS = [
  'all',
  'engine_id',
  'agent_addr',
  'trap_address',
  'source',
] as const;

/**
 * Traps `/network/traps` (docs/24 §8, §12.5): severity, match method, search (`q`: a numeric OID
 * and below, else a name), one device (`device`: its entity id, from the device page), unmatched
 * traps only (administrators) and the trap whose detail is open (`trap`). The range is the global
 * time range (at most 90 days).
 */
export const NetworkTrapsQ = {
  ...CommonQ,
  severity: enumField('severity', TRAP_SEVERITY_FILTERS, 'all'),
  match: enumField('match', TRAP_MATCH_FILTERS, 'all'),
  q: textField('q'),
  device: stringField('device', z.string().regex(/^[0-9]{1,20}$/)),
  unmatched: flagField('unmatched'),
  trap: stringField('trap', z.string().regex(/^[0-9a-f-]{36}$/)),
} as const satisfies UrlSchema;

export type NetworkTrapsState = UrlStateOf<typeof NetworkTrapsQ>;

/**
 * Network events `/network/events` (docs/26 §3.1.5): the view (`view`: the merged stream of state
 * events, traps and network alerts, or the trap list), the stream's line kind (`source`),
 * severity, one device, a site or room, critical only and grouping by device; the trap list's
 * match method, search and unmatched-only switch; the trap whose detail is open (`trap`, both
 * views). The range is the global time range (at most 30 days). The trap keys are those of the
 * old `/network/traps` address, which goes on here.
 */
export const NetworkEventsQ = {
  ...CommonQ,
  view: enumField('view', NETWORK_EVENT_VIEWS, 'stream'),
  source: enumField('source', NETWORK_EVENT_SOURCES, 'all'),
  severity: enumField('severity', TRAP_SEVERITY_FILTERS, 'all'),
  device: stringField('device', ENTITY_ID),
  site: stringField('site', UUID_TEXT),
  room: stringField('room', UUID_TEXT),
  critical: flagField('critical'),
  group: enumField('group', NETWORK_EVENT_GROUPS, 'none'),
  match: enumField('match', TRAP_MATCH_FILTERS, 'all'),
  q: textField('q'),
  unmatched: flagField('unmatched'),
  trap: stringField('trap', UUID_TEXT),
} as const satisfies UrlSchema;

export type NetworkEventsState = UrlStateOf<typeof NetworkEventsQ>;

/** The parts of the performance screen (docs/26 §3.1.7). */
export const NETWORK_PERFORMANCE_TABS = ['top', 'capacity'] as const;

/** Network performance `/network/performance`: the part; the period is the global time range. */
export const NetworkPerformanceQ = {
  ...CommonQ,
  tab: enumField('tab', NETWORK_PERFORMANCE_TABS, 'top'),
} as const satisfies UrlSchema;

/** The tabs of Administration › Network devices. */
export const ADMIN_NETWORK_TABS = [
  'devices',
  'credentials',
  'discovery',
  'traps',
  'rules',
] as const;

export type AdminNetworkTab = (typeof ADMIN_NETWORK_TABS)[number];

/**
 * Administration › Network devices `/admin/network`: the tab and the device whose form is open
 * (`edit`: a device id, so the device page's settings tab links straight to its form), and the
 * registration form to open (`register`: an address to fill in, or 1 for an empty form; the
 * topology map's shortcut for a neighbour Argos does not monitor, ADR-0011 C-322).
 */
export const AdminNetworkQ = {
  ...CommonQ,
  tab: enumField('tab', ADMIN_NETWORK_TABS, 'devices'),
  edit: stringField('edit', z.string().regex(/^[A-Za-z0-9_-]{1,64}$/)),
  register: stringField('register', z.string().regex(/^(1|[0-9a-fA-F:.]{2,45})$/)),
} as const satisfies UrlSchema;

/**
 * The redirect of an earlier device list address (docs/26 §3.1): `/network` with a key of the
 * device list goes on to `/network/devices` with the same query; `/network` alone is the overview.
 */
export function networkDevicesRedirect(url: URL): string | null {
  const keys = new Set(url.searchParams.keys());
  const listed = NETWORK_LIST_KEYS.some((key) => keys.has(key)) || keys.has('sort');
  return listed ? `/network/devices${url.search}` : null;
}

/**
 * The redirect of the earlier trap list (docs/26 §3.1.5): `/network/traps?…` goes on to the trap
 * view of the events screen with the same filters and open trap.
 */
export function networkTrapsRedirect(url: URL): string {
  const params = new URLSearchParams(url.search);
  params.delete('view');
  const rest = params.toString();
  return `/network/events?view=traps${rest === '' ? '' : `&${rest}`}`;
}
