// SPDX-License-Identifier: Apache-2.0
//
// Pure logic of the Network screens (docs/24 §6, §12, ADR-0011 C-307), kept apart from React so it
// is tested without a DOM: the state vocabulary and its colours (device states, interface states,
// item health), the order that puts problems first, bit rates and speeds as network people read
// them, the in/out pair of an interface's rates, the hardware tree from entPhysicalContainedIn,
// the reason codes of the collection state (docs/24 §3.6) the UI translates, the CSV import
// preview and the size of a discovery range.
import type { NetworkHardware, NetworkInterfaceRates } from '../../api/network';

/** The status badge colour (components/badges.css `status-badge--<tone>`). */
export type StateTone = 'up' | 'stale' | 'down' | 'warn' | 'unknown';

/**
 * A device state's colour: down red, SNMP not responding (the device answers ping) yellow, up
 * green, unknown and disabled grey.
 */
export function deviceStateTone(state: string): StateTone {
  switch (state) {
    case 'up':
      return 'up';
    case 'unresponsive':
      return 'stale';
    case 'down':
      return 'down';
    default:
      return 'unknown';
  }
}

/** Device states worst first (the list's default order, the summary tiles). */
export const DEVICE_STATE_RANK: Readonly<Record<string, number>> = {
  down: 0,
  unresponsive: 1,
  unknown: 2,
  up: 3,
  disabled: 4,
};

/**
 * An interface state's colour (docs/24 §6.4): down red, degraded (admin and oper disagree, or
 * testing) orange, up green, administratively off, absent and unknown grey.
 */
export function interfaceStateTone(state: string): StateTone {
  switch (state) {
    case 'up':
      return 'up';
    case 'down':
      return 'down';
    case 'degraded':
      return 'warn';
    default:
      return 'unknown';
  }
}

/** Interface states worst first. */
export const INTERFACE_STATE_RANK: Readonly<Record<string, number>> = {
  down: 0,
  degraded: 1,
  absent: 2,
  unknown: 3,
  up: 4,
  off: 5,
};

/** An item health's colour (collection state, docs/24 §3.6). */
export function itemTone(status: string): StateTone {
  switch (status) {
    case 'ok':
      return 'up';
    case 'warning':
      return 'warn';
    case 'critical':
      return 'down';
    default:
      return 'unknown';
  }
}

/** Utilisation above which a value is shown as a warning, and as critical (percent). */
export const UTILIZATION_WARN = 70;
export const UTILIZATION_CRITICAL = 90;

/** The level of a utilisation in percent (null: no speed, nothing to say). */
export function utilizationLevel(percent: number | null | undefined): 'ok' | 'warn' | 'critical' {
  if (percent === null || percent === undefined || !Number.isFinite(percent)) {
    return 'ok';
  }
  return percent >= UTILIZATION_CRITICAL ? 'critical' : percent >= UTILIZATION_WARN ? 'warn' : 'ok';
}

/** Error and discard rates above this (percent) are a warning. */
export const ERROR_PERCENT_WARN = 1;

/** The larger of two values that may be missing (null when both are). */
export function maxOf(a: number | null | undefined, b: number | null | undefined): number | null {
  const x = a === null || a === undefined || !Number.isFinite(a) ? null : a;
  const y = b === null || b === undefined || !Number.isFinite(b) ? null : b;
  if (x === null) return y;
  if (y === null) return x;
  return Math.max(x, y);
}

/** The in/out pair of an interface rate, and the larger of them (the sort and the colour). */
export interface RatePair {
  readonly in: number | null;
  readonly out: number | null;
  readonly max: number | null;
}

type RateKey = 'bps' | 'utilization_percent' | 'pps' | 'error_percent' | 'discard_percent';

/** One rate of an interface as an in/out pair (all null without rates). */
export function ratePair(rates: NetworkInterfaceRates | null | undefined, key: RateKey): RatePair {
  if (rates === null || rates === undefined) {
    return { in: null, out: null, max: null };
  }
  const inValue = rates[`in_${key}`];
  const outValue = rates[`out_${key}`];
  return { in: inValue, out: outValue, max: maxOf(inValue, outValue) };
}

/**
 * A link speed the way it is printed on a port: "100Mbps", "1Gbps", "10Gbps", "2.5Gbps"
 * (decimal units, no trailing zeros); null when unknown.
 */
export function formatSpeed(bps: number | null | undefined): string | null {
  if (bps === null || bps === undefined || !Number.isFinite(bps) || bps <= 0) {
    return null;
  }
  const units: readonly (readonly [number, string])[] = [
    [1e12, 'Tbps'],
    [1e9, 'Gbps'],
    [1e6, 'Mbps'],
    [1e3, 'Kbps'],
  ];
  for (const [size, unit] of units) {
    if (bps >= size) {
      const value = Math.round((bps / size) * 100) / 100;
      return `${String(value)}${unit}`;
    }
  }
  return `${String(Math.round(bps))}bps`;
}

/** The management address, with the UDP port when it is not the default 161. */
export function addressText(address: string, port: number): string {
  if (port === 161) {
    return address;
  }
  return address.includes(':') ? `[${address}]:${String(port)}` : `${address}:${String(port)}`;
}

/**
 * When an interface last changed state, in seconds ago: ifLastChange is the device's sysUpTime
 * (hundredths of a second) at the change, so it is `uptime − ticks / 100`. Null when either is
 * unknown or the change lies before the last reboot (ifLastChange 0, or beyond the uptime).
 */
export function lastChangeAgoSeconds(
  uptimeSeconds: number | null | undefined,
  ticks: number | null | undefined,
): number | null {
  if (
    uptimeSeconds === null ||
    uptimeSeconds === undefined ||
    ticks === null ||
    ticks === undefined ||
    ticks <= 0
  ) {
    return null;
  }
  const ago = uptimeSeconds - ticks / 100;
  return ago >= 0 ? ago : null;
}

/** An availability ratio (0..1) as a percentage with the nines it needs ("99.95%"). */
export function availabilityDigits(ratio: number): number {
  if (ratio >= 0.9999) return 3;
  if (ratio >= 0.999) return 2;
  return 1;
}

// ---------------------------------------------------------------------------------------------
// Hardware tree
// ---------------------------------------------------------------------------------------------

export interface HardwareNode {
  readonly item: NetworkHardware;
  readonly depth: number;
  readonly children: number;
}

/** Deepest hardware level shown (entPhysical trees of a chassis are 4 to 6 levels). */
export const HARDWARE_MAX_DEPTH = 16;

/**
 * The parts in tree order (a part after its container, siblings by index) with their depth:
 * entPhysicalContainedIn 0 or a container the device did not report makes a root. A loop in the
 * device's answer cannot repeat a part: each part is placed once, deeper levels are cut.
 */
export function hardwareTree(items: readonly NetworkHardware[]): HardwareNode[] {
  const byIndex = new Map<number, NetworkHardware>();
  for (const item of items) {
    if (!byIndex.has(item.index)) byIndex.set(item.index, item);
  }
  const children = new Map<number, NetworkHardware[]>();
  const roots: NetworkHardware[] = [];
  for (const item of byIndex.values()) {
    if (
      item.parent_index === 0 ||
      !byIndex.has(item.parent_index) ||
      item.parent_index === item.index
    ) {
      roots.push(item);
    } else {
      const list = children.get(item.parent_index) ?? [];
      list.push(item);
      children.set(item.parent_index, list);
    }
  }
  const byNumber = (a: NetworkHardware, b: NetworkHardware): number => a.index - b.index;
  roots.sort(byNumber);
  const out: HardwareNode[] = [];
  const placed = new Set<number>();
  const visit = (item: NetworkHardware, depth: number): void => {
    if (placed.has(item.index) || depth > HARDWARE_MAX_DEPTH) return;
    placed.add(item.index);
    const kids = (children.get(item.index) ?? []).slice().sort(byNumber);
    out.push({ item, depth, children: kids.length });
    for (const kid of kids) visit(kid, depth + 1);
  };
  for (const root of roots) visit(root, 0);
  // Parts only reachable through a loop: shown as roots so none is lost.
  for (const item of [...byIndex.values()].sort(byNumber)) {
    if (!placed.has(item.index)) visit(item, 0);
  }
  return out;
}

// ---------------------------------------------------------------------------------------------
// Reason codes (docs/24 §3.6)
// ---------------------------------------------------------------------------------------------

/** Reason codes the UI translates; any other code is shown as the server sent it. */
export const KNOWN_REASONS = [
  'timeout',
  'usm_unknown_user',
  'usm_wrong_digest',
  'usm_decryption_error',
  'usm_not_in_time_window',
  'usm_unsupported_security_level',
  'credential_out_of_scope',
  'secret_unavailable',
  'no_such_object',
  'too_big',
  'poll_budget_exceeded',
  'series_cap',
  'icmp_unavailable',
  'address_blocked',
  'no_credential',
  'speed_mismatch',
  'ping_off',
  'no_inventory',
  'device_unresponsive',
  'poll_varbind_cap',
  'interface_cap',
  'missing_metrics',
  'internal_error',
] as const;

export type KnownReason = (typeof KNOWN_REASONS)[number];

export function isKnownReason(code: string | null | undefined): code is KnownReason {
  return code !== null && code !== undefined && (KNOWN_REASONS as readonly string[]).includes(code);
}

/** Collection items the UI names (docs/24 §5.1); others show their id. */
export const KNOWN_ITEMS = [
  'snmp_reachability',
  'ping',
  'snmp_if_state',
  'snmp_interfaces',
  'snmp_health',
  'snmp_inventory',
  'snmp_topology',
] as const;

export type KnownItem = (typeof KNOWN_ITEMS)[number];

export function isKnownItem(item: string): item is KnownItem {
  return (KNOWN_ITEMS as readonly string[]).includes(item);
}

/** Why an interface is not monitored (`filter_reason`). */
export const FILTER_REASONS = [
  'software_loopback',
  'null_name',
  'never_up_admin_down',
  'rule',
  'cap',
  'override',
] as const;

export type FilterReason = (typeof FILTER_REASONS)[number];

export function isFilterReason(code: string | null | undefined): code is FilterReason {
  return (
    code !== null && code !== undefined && (FILTER_REASONS as readonly string[]).includes(code)
  );
}

/** Event types of `ndm_event` (docs/14 §4.27). */
export const EVENT_TYPES = [
  'device_down',
  'device_up',
  'snmp_unresponsive',
  'reboot',
  'if_state',
  'speed_change',
  'profile_changed',
  'inventory_changed',
  'engine_id_changed',
  'discovered',
  'missing',
] as const;

/** Event types shown as problems (red or orange marks). */
export function eventTone(type: string): StateTone {
  switch (type) {
    case 'device_down':
      return 'down';
    case 'snmp_unresponsive':
    case 'reboot':
    case 'engine_id_changed':
    case 'missing':
      return 'warn';
    case 'device_up':
      return 'up';
    default:
      return 'unknown';
  }
}

// ---------------------------------------------------------------------------------------------
// Administration helpers
// ---------------------------------------------------------------------------------------------

/** SNMPv3 authentication protocols (docs/24 §3.2); md5 and sha1 carry a warning. */
export const AUTH_PROTOCOLS = ['sha256', 'sha384', 'sha512', 'sha224', 'sha1', 'md5'] as const;
/** SNMPv3 privacy protocols; `none` is authNoPriv (warned). des carries a warning. */
export const PRIV_PROTOCOLS = [
  'aes128',
  'aes192-blumenthal',
  'aes256-blumenthal',
  'aes192-cisco',
  'aes256-cisco',
  'des',
  'none',
] as const;

export type AuthProtocol = (typeof AUTH_PROTOCOLS)[number];
export type PrivProtocol = (typeof PRIV_PROTOCOLS)[number];

/** Weak protocol choices the form warns about before saving (the server warns too). */
export function credentialWarnings(input: {
  readonly version: 'v2c' | 'v3';
  readonly auth: AuthProtocol;
  readonly priv: PrivProtocol;
}): ('v2c_plaintext' | 'weak_auth' | 'weak_privacy' | 'v3_no_privacy')[] {
  if (input.version === 'v2c') {
    return ['v2c_plaintext'];
  }
  const out: ('weak_auth' | 'weak_privacy' | 'v3_no_privacy')[] = [];
  if (input.auth === 'md5' || input.auth === 'sha1') out.push('weak_auth');
  if (input.priv === 'des') out.push('weak_privacy');
  if (input.priv === 'none') out.push('v3_no_privacy');
  return out;
}

/** Splits a list typed one per line or comma-separated, trimmed, empty entries dropped. */
export function splitList(text: string): string[] {
  return text
    .split(/[\n,]/)
    .map((part) => part.trim())
    .filter((part) => part !== '');
}

const IPV4_CIDR = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?:\/(\d{1,2}))?$/;

/** The number of addresses of an IPv4 address or CIDR (null when it is not one). */
export function cidrSize(text: string): number | null {
  const m = IPV4_CIDR.exec(text.trim());
  if (m === null) return null;
  for (let i = 1; i <= 4; i += 1) {
    if (Number(m[i]) > 255) return null;
  }
  const prefix = m[5] === undefined ? 32 : Number(m[5]);
  if (prefix > 32) return null;
  return 2 ** (32 - prefix);
}

/**
 * The rough size of a discovery range before the server counts it: the sum of the CIDRs, minus
 * network and broadcast addresses of the /30-or-wider ones; null when a line is not IPv4.
 */
export function rangeAddresses(cidrs: readonly string[]): number | null {
  let total = 0;
  for (const cidr of cidrs) {
    const size = cidrSize(cidr);
    if (size === null) return null;
    total += size >= 4 ? size - 2 : size;
  }
  return total;
}

/** The CSV import header the server expects (docs/14 §4.27). */
export const CSV_HEADER = 'address,port,namespace,name,credential,profile,tags,teams';

/** Data rows of a CSV text (lines after the header that are not blank). */
export function csvDataRows(csv: string): number {
  const lines = csv.split(/\r?\n/).filter((line) => line.trim() !== '');
  return Math.max(0, lines.length - 1);
}

// ---------------------------------------------------------------------------------------------
// Interface state timeline
// ---------------------------------------------------------------------------------------------

export interface StateSpan {
  readonly from: number;
  readonly to: number;
  readonly state: string;
}

/**
 * The state spans of an interface over a range from its `if_state` events (any order): before the
 * first change the interface was in that change's `from` state, after each change in its `to`
 * state; without a change in the range the whole range is the current state. Spans are clipped to
 * the range; an unknown state is `unknown`.
 */
export function stateSpans(
  events: readonly {
    readonly ts: string;
    readonly type: string;
    readonly from: string | null;
    readonly to: string | null;
  }[],
  range: { readonly from: number; readonly to: number },
  current: string,
): StateSpan[] {
  const changes = events
    .filter((event) => event.type === 'if_state')
    .map((event) => ({ at: Date.parse(event.ts), from: event.from, to: event.to }))
    .filter(
      (change) => Number.isFinite(change.at) && change.at >= range.from && change.at <= range.to,
    )
    .sort((a, b) => a.at - b.at);
  if (range.to <= range.from) {
    return [];
  }
  if (changes.length === 0) {
    return [{ from: range.from, to: range.to, state: current }];
  }
  const spans: StateSpan[] = [];
  let start = range.from;
  let state = changes[0]?.from ?? 'unknown';
  for (const change of changes) {
    if (change.at > start) {
      spans.push({ from: start, to: change.at, state });
    }
    start = change.at;
    state = change.to ?? 'unknown';
  }
  if (range.to > start) {
    spans.push({ from: start, to: range.to, state });
  }
  return spans;
}
