// SPDX-License-Identifier: Apache-2.0
//
// URL state of the topology map, the facility views and the wall display (TV) mode (docs/25 §4.2,
// §5, ADR-0011 C-322). Built from the shared field kinds of urlState.ts (docs/15 §4.2) in a file of
// its own, like networkUrlState.ts, so these screens add their keys without touching the others.
// Edit mode is not in the address: a shared link always opens the read-only view.
import { z } from '../app/zod';

import {
  CommonQ,
  enumField,
  flagField,
  intField,
  stringField,
  textField,
  type UrlSchema,
  type UrlStateOf,
} from './urlState';

/** A topology node id: a device entity id, or `u:` and 16 hex digits of an unmanaged chassis. */
export const TOPOLOGY_NODE_ID = /^(?:[1-9]\d{0,18}|u:[0-9a-f]{16})$/;
/** A topology link id: 16 hex digits of the sorted node pair. */
export const TOPOLOGY_LINK_ID = /^[0-9a-f]{16}$/;
/** A facility object or saved map id (the server's lower-case UUIDs). */
export const VIEW_UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

const uuidField = (key: string) => stringField(key, z.string().regex(VIEW_UUID));

/**
 * The topology map (`/network/topology`, `/network/topology/:mapId`): the search text that focuses
 * a node (`q`), problems only (`problems=1`: nodes that are down or alerting and links that are
 * down or busy, with their neighbours), the selected node (`node`, the "View on map" link of a
 * device) or link (`link`) whose side panel is open.
 */
export const TopologyQ = {
  ...CommonQ,
  q: textField('q'),
  problems: flagField('problems'),
  node: stringField('node', z.string().regex(TOPOLOGY_NODE_ID)),
  link: stringField('link', z.string().regex(TOPOLOGY_LINK_ID)),
} as const satisfies UrlSchema;

export type TopologyState = UrlStateOf<typeof TopologyQ>;

/** The facility overview (`/network/facility`): the selected room of the site tree. */
export const FacilityQ = {
  ...CommonQ,
  room: uuidField('room'),
  rack: uuidField('rack'),
} as const satisfies UrlSchema;

export type FacilityState = UrlStateOf<typeof FacilityQ>;

/** One room (`/network/facility/rooms/:roomId`): the rack whose elevation the side panel shows. */
export const FacilityRoomQ = {
  ...CommonQ,
  rack: uuidField('rack'),
} as const satisfies UrlSchema;

export type FacilityRoomState = UrlStateOf<typeof FacilityRoomQ>;

/** Faces of a rack elevation. */
export const RACK_FACES = ['both', 'front', 'rear'] as const;

/**
 * One rack (`/network/facility/racks/:rackId`): the faces drawn (both by default) and the selected
 * item (`item`, the "Location" link of a device), whose port panel opens for a switch.
 */
export const FacilityRackQ = {
  ...CommonQ,
  face: enumField('face', RACK_FACES, 'both'),
  item: uuidField('item'),
} as const satisfies UrlSchema;

export type FacilityRackState = UrlStateOf<typeof FacilityRackQ>;

/** One user-defined dashboard: `tv=1` shows it alone on a wall display (docs/25 §4.2). */
export const CustomDashboardQ = {
  ...CommonQ,
  tv: flagField('tv'),
} as const satisfies UrlSchema;

/**
 * The rotation of wall displays (`/dashboards/tv?ids=<id>,<id>…&interval=<s>`, docs/25 §4.2): the
 * dashboard ids (tv.ts parseTvIds keeps the valid ones) and the seconds each one stays (30–600,
 * default 60; out-of-range values are clamped by parseTvInterval).
 */
export const TvQ = {
  ...CommonQ,
  ids: stringField('ids', z.string().regex(/^[0-9A-Za-z_,-]{1,1400}$/)),
  interval: intField('interval'),
} as const satisfies UrlSchema;
