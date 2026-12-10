// SPDX-License-Identifier: Apache-2.0
//
// Manual links of the topology map (docs/26 §3.3 and §3.4, docs/14 §4.28, ADR-0011 C-327): a link
// an operator draws where LLDP and CDP see nothing (a firewall, a load balancer, a carrier line),
// between two devices and optionally an interface of each, with a short description. A manual
// link is a global fact (every map with both devices draws it); when an observation reports the
// same connection, the observation wins and the manual link is marked "observed". Its state comes
// from the chosen interfaces (unknown without a monitored one). Kept apart from React and from the
// wire format: the form validates a draft with the server's rules before sending, and server
// refusals are mapped onto the form's messages.
import { isApiError } from '../../../api/errors';
import type { TopologyManualLink, TopologyManualLinkRequest } from '../../../api/topology';
import type { Untrusted } from '../../../api/untrusted';
import { hasControlCharacter } from '../../../state/urlState';

import { linkStateOf, pairKey, type LinkState } from './graph';

/** Longest description (docs/26 §3.3). */
export const MAX_MANUAL_DESCRIPTION = 128;

export interface ManualLinkEndModel {
  readonly device: string;
  readonly deviceName: Untrusted;
  readonly interfaceName: Untrusted | null;
  readonly ifIndex: number | null;
  /** The NETWORK_INTERFACE entity of a monitored interface (its screen), null otherwise. */
  readonly interfaceId: string | null;
  /** The interface state (docs/24 §6.4) when monitored, else null. */
  readonly interfaceStatus: string | null;
}

export interface ManualLinkModel {
  readonly id: string;
  readonly a: ManualLinkEndModel;
  readonly b: ManualLinkEndModel;
  readonly description: Untrusted | null;
  readonly state: LinkState;
  /** An LLDP or CDP observation reports the same connection: the map draws the observation. */
  readonly observed: boolean;
  /** The link of the two devices in the graph. */
  readonly linkId: string;
  /** The bundle key of the two devices (pairKey). */
  readonly key: string;
  readonly version: number;
  readonly createdAt: string;
  readonly createdBy: Untrusted | null;
  readonly updatedAt: string;
  readonly updatedBy: Untrusted | null;
}

function toEnd(end: TopologyManualLink['a']): ManualLinkEndModel {
  return {
    device: end.device,
    deviceName: end.device_name,
    interfaceName: end.interface ?? null,
    ifIndex: end.if_index ?? null,
    interfaceId: end.interface_entity_id ?? null,
    interfaceStatus: end.interface_status ?? null,
  };
}

export function toManualLink(wire: TopologyManualLink): ManualLinkModel {
  return {
    id: wire.id,
    a: toEnd(wire.a),
    b: toEnd(wire.b),
    description: wire.description ?? null,
    state: linkStateOf(wire.status),
    observed: wire.observed,
    linkId: wire.link_id,
    key: pairKey(wire.a.device, wire.b.device),
    version: wire.version,
    createdAt: wire.created_at,
    createdBy: wire.created_by ?? null,
    updatedAt: wire.updated_at,
    updatedBy: wire.updated_by ?? null,
  };
}

/** A device chosen for one end of the form. */
export interface ManualDevice {
  readonly id: string;
  readonly name: Untrusted;
}

export interface ManualDraft {
  readonly a: ManualDevice | null;
  readonly aIfIndex: number | null;
  readonly b: ManualDevice | null;
  readonly bIfIndex: number | null;
  readonly description: string;
}

export type ManualProblem =
  'aDevice' | 'bDevice' | 'sameDevice' | 'descriptionLength' | 'descriptionControl';

/** The first problem of a draft (the server's rules), or null. */
export function manualProblem(draft: ManualDraft): ManualProblem | null {
  if (draft.a === null) return 'aDevice';
  if (draft.b === null) return 'bDevice';
  if (draft.a.id === draft.b.id) return 'sameDevice';
  const text = draft.description.trim();
  if (text.length > MAX_MANUAL_DESCRIPTION) return 'descriptionLength';
  if (hasControlCharacter(text)) return 'descriptionControl';
  return null;
}

/** The request of a valid draft (`version`: the version read, to replace a link). */
export function manualRequest(draft: ManualDraft, version?: number): TopologyManualLinkRequest {
  if (draft.a === null || draft.b === null) {
    throw new Error('manualRequest: both devices are required');
  }
  const text = draft.description.trim();
  return {
    a_device: draft.a.id,
    ...(draft.aIfIndex === null ? {} : { a_if_index: draft.aIfIndex }),
    b_device: draft.b.id,
    ...(draft.bIfIndex === null ? {} : { b_if_index: draft.bIfIndex }),
    ...(text === '' ? {} : { description: text }),
    ...(version === undefined ? {} : { version }),
  };
}

/** The draft of an existing manual link (its form when it is changed). */
export function draftOf(link: ManualLinkModel): ManualDraft {
  return {
    a: { id: link.a.device, name: link.a.deviceName },
    aIfIndex: link.a.ifIndex,
    b: { id: link.b.device, name: link.b.deviceName },
    bIfIndex: link.b.ifIndex,
    description: link.description === null ? '' : String(link.description),
  };
}

/** What the server refused, as the form says it. */
export type ManualRefusal =
  | 'deviceGone'
  | 'sameDevice'
  | 'interfaceGone'
  | 'descriptionLength'
  | 'descriptionControl'
  | 'duplicate'
  | 'versionConflict'
  | 'tooMany'
  | 'forbidden'
  | 'notFound'
  | 'failed';

/** The refusal of a failed write (docs/14 §4.28 error details). */
export function manualRefusal(error: unknown): ManualRefusal {
  if (!isApiError(error)) return 'failed';
  if (error.status === 403) return 'forbidden';
  if (error.status === 404) return 'notFound';
  if (error.code === 'version_conflict') return 'versionConflict';
  if (error.code === 'already_exists' || error.hasDetail('duplicate')) return 'duplicate';
  if (error.code === 'limit_exceeded') return 'tooMany';
  if (error.hasDetail('entity_not_found')) return 'deviceGone';
  if (error.hasDetail('same_device')) return 'sameDevice';
  if (error.hasDetail('interface_not_found')) return 'interfaceGone';
  if (error.hasDetail('length', 'description')) return 'descriptionLength';
  if (error.hasDetail('control_character', 'description')) return 'descriptionControl';
  return 'failed';
}

/** The manual links of a pair of nodes (a link bundle's key). */
export function manualLinksOfPair(
  links: readonly ManualLinkModel[],
  key: string,
): ManualLinkModel[] {
  return links.filter((l) => l.key === key);
}
