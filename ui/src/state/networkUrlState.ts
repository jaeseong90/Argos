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
export const NetworkListQ = {
  ...CommonQ,
  q: textField('q'),
  state: enumField('state', NETWORK_STATE_FILTERS, 'all'),
  vendor: textField('vendor'),
  type: textField('type'),
  namespace: textField('namespace'),
  tag: textField('tag'),
  team: textField('team'),
} as const satisfies UrlSchema;

export type NetworkListState = UrlStateOf<typeof NetworkListQ>;

/** The tabs of one device (docs/24 §12.2). Settings is the administrators' tab. */
export const NETWORK_DEVICE_TABS = [
  'overview',
  'interfaces',
  'hardware',
  'neighbors',
  'events',
  'metrics',
  'settings',
  'collection',
] as const;

export type NetworkDeviceTab = (typeof NETWORK_DEVICE_TABS)[number];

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
  tab: enumField('tab', NETWORK_DEVICE_TABS, 'overview'),
  ifstate: enumField('ifstate', INTERFACE_STATE_FILTERS, 'all'),
  monitored: enumField('monitored', ['true', 'all', 'false'], 'true'),
  critical: flagField('critical'),
  ifsort: enumField('ifsort', INTERFACE_SORTS, 'index'),
  ifq: textField('ifq'),
  event: stringField('event', z.string().regex(/^[a-z_]{1,32}$/)),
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
