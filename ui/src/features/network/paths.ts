// SPDX-License-Identifier: Apache-2.0
//
// The paths of the Network screens (docs/24 §12, routes/screens.ts).

export const NETWORK_PATH = '/network';
/** The network area's screens (docs/26 §3.1): the overview is NETWORK_PATH. */
export const DEVICES_PATH = '/network/devices';
export const INTERFACES_PATH = '/network/interfaces';
export const EVENTS_PATH = '/network/events';
export const PERFORMANCE_PATH = '/network/performance';
export const PROFILES_PATH = '/network/profiles';
export const TRAPS_PATH = '/network/traps';
export const ADMIN_NETWORK_PATH = '/admin/network';

/** One device, by its entity id. */
export function devicePath(entityId: string): string {
  return `/network/devices/${encodeURIComponent(entityId)}`;
}

/** One monitored interface. */
export function interfacePath(entityId: string): string {
  return `/network/interfaces/${encodeURIComponent(entityId)}`;
}

/** The topology map of every visible device, and a saved map (docs/25 §5). */
export const TOPOLOGY_PATH = '/network/topology';

export function topologyMapPath(mapId: string | null): string {
  return mapId === null ? TOPOLOGY_PATH : `${TOPOLOGY_PATH}/${encodeURIComponent(mapId)}`;
}

/** The topology map focused on one node (the "View on map" link of a device). */
export function topologyNodePath(nodeId: string, mapId: string | null = null): string {
  return `${topologyMapPath(mapId)}?node=${encodeURIComponent(nodeId)}`;
}

/** Sites and rooms, one room's floor plan and one rack's elevation (docs/25 §5). */
export const FACILITY_PATH = '/network/facility';

export function facilityRoomPath(roomId: string): string {
  return `${FACILITY_PATH}/rooms/${encodeURIComponent(roomId)}`;
}

export function facilityRackPath(rackId: string, itemId: string | null = null): string {
  const path = `${FACILITY_PATH}/racks/${encodeURIComponent(rackId)}`;
  return itemId === null ? path : `${path}?item=${encodeURIComponent(itemId)}`;
}

/**
 * The screen of a monitored entity of the facility and status views: a network device or a
 * database; a host has no screen of its own (null: shown without a link).
 */
export function entityScreenPath(kind: string, entityId: string): string | null {
  switch (kind) {
    case 'network_device':
      return devicePath(entityId);
    case 'database':
      return `/databases/${encodeURIComponent(entityId)}`;
    default:
      return null;
  }
}
