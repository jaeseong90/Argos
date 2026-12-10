// SPDX-License-Identifier: Apache-2.0
//
// The detail of one link of the topology map (docs/25 §2.4 `GET /network/topology/links/{id}`) as
// the side panel shows it: both ends of every member with the interface state, speed, traffic,
// utilisation and errors, and which end the 1-hour traffic chart reads. Kept apart from React and
// from the wire format (api/topology.ts maps the answer onto these types).
import type { Untrusted } from '../../../api/untrusted';

import type { LinkState } from './graph';

/** One end of a member. */
export interface LinkEndDetail {
  readonly node: string;
  readonly nodeName: Untrusted;
  readonly interfaceName: Untrusted | null;
  /** The interface entity of a monitored interface (its screen), null otherwise. */
  readonly interfaceId: string | null;
  readonly ifIndex: number | null;
  readonly monitored: boolean;
  /** The interface state (docs/24 §6.4: up, degraded, down, off, absent, unknown), or null. */
  readonly status: string | null;
  readonly speedBps: number | null;
  readonly inBps: number | null;
  readonly outBps: number | null;
  readonly inUtilization: number | null;
  readonly outUtilization: number | null;
  readonly inErrors: number | null;
  readonly outErrors: number | null;
}

/** One physical link of a bundle. */
export interface LinkMemberDetail {
  readonly id: string;
  readonly a: LinkEndDetail;
  readonly b: LinkEndDetail;
  readonly state: LinkState;
  readonly oneSide: boolean;
  /** A manual link no observation reports (docs/26 §3.3); default false. */
  readonly manual?: boolean;
  /**
   * The manual link of this connection (the manual member itself, or the manual link an
   * observation supersedes: then the member is observed and the manual link is marked so).
   */
  readonly manualLinkId?: string | null;
  readonly stale: boolean;
  readonly protocols: readonly string[];
  /** The latest neighbour row of this member (ISO), or null. */
  readonly lastSeen: string | null;
}

export interface TopoLinkDetail {
  readonly id: string;
  readonly state: LinkState;
  readonly utilThreshold: number;
  readonly members: readonly LinkMemberDetail[];
}

/** Most members the server returns (docs/25 §2.4). */
export const MAX_DETAIL_MEMBERS = 64;

/**
 * The monitored end whose traffic the panel charts: the first member's end on `preferNode` when it
 * is monitored, else the first monitored end of any member (members in the server's order), else
 * null (no chart: neither end is a monitored interface).
 */
export function chartEnd(detail: TopoLinkDetail, preferNode: string | null): LinkEndDetail | null {
  const ends = detail.members.flatMap((m) => [m.a, m.b]);
  const usable = (end: LinkEndDetail): boolean =>
    end.monitored && end.interfaceName !== null && String(end.interfaceName) !== '';
  return ends.find((end) => end.node === preferNode && usable(end)) ?? ends.find(usable) ?? null;
}

/** The highest of in and out (utilisation or errors), or null when neither is known. */
export function higher(a: number | null, b: number | null): number | null {
  if (a === null) return b;
  if (b === null) return a;
  return Math.max(a, b);
}
