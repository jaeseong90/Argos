// SPDX-License-Identifier: Apache-2.0
//
// The paths of the Network screens (docs/24 §12, routes/screens.ts).

export const NETWORK_PATH = '/network';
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
