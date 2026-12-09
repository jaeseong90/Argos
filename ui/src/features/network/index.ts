// SPDX-License-Identifier: Apache-2.0
//
// Network devices (docs/24 §12, ADR-0011 C-307): the device list /network, one device
// /network/devices/:entityId, one interface /network/interfaces/:entityId, the trap list
// /network/traps, the profiles /network/profiles and the administration page /admin/network
// (lazy route chunks, screens.ts).
export { NetworkListPage } from './NetworkListPage';
export { DevicePage } from './DevicePage';
export { InterfacePage } from './InterfacePage';
export { TrapsPage } from './TrapsPage';
export { ProfilesPage } from './ProfilesPage';
export { AdminNetworkPage } from './admin/AdminNetworkPage';
