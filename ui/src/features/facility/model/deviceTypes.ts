// SPDX-License-Identifier: Apache-2.0
//
// The built-in generic device types of the rack editor (docs/26 4.6, ADR-0011 C-328): a server
// of 1, 2 or 4 U, a switch of 1 or 2 U, a 1 U patch panel, a 1 U blank, a horizontal 1 U PDU and a
// storage unit of 2 or 4 U, each full depth (it takes the front and the rear of its units). The
// rack model has no zero-U side mount (an item is 1 to 20 U on the front, the rear or both), so a
// vertical "0U" PDU is drawn as the horizontal 1 U PDU. A type is a starting point: the item it
// makes gets the type's name as its label, which the operator can change.
import type { Face, ItemKind } from './rack';

/** The built-in types (their names are translations: topology:facilityEditor.device.<id>). */
export type DeviceTypeId =
  | 'server1'
  | 'server2'
  | 'server4'
  | 'switch1'
  | 'switch2'
  | 'patchPanel1'
  | 'blank1'
  | 'pdu1'
  | 'storage2'
  | 'storage4';

export interface DeviceType {
  readonly id: DeviceTypeId;
  readonly kind: ItemKind;
  readonly uSize: number;
  readonly face: Face;
}

export const DEVICE_TYPES: readonly DeviceType[] = [
  { id: 'server1', kind: 'device', uSize: 1, face: 'full' },
  { id: 'server2', kind: 'device', uSize: 2, face: 'full' },
  { id: 'server4', kind: 'device', uSize: 4, face: 'full' },
  { id: 'switch1', kind: 'device', uSize: 1, face: 'full' },
  { id: 'switch2', kind: 'device', uSize: 2, face: 'full' },
  { id: 'patchPanel1', kind: 'patch_panel', uSize: 1, face: 'full' },
  { id: 'blank1', kind: 'blank', uSize: 1, face: 'full' },
  { id: 'pdu1', kind: 'pdu', uSize: 1, face: 'full' },
  { id: 'storage2', kind: 'device', uSize: 2, face: 'full' },
  { id: 'storage4', kind: 'device', uSize: 4, face: 'full' },
];

export function deviceType(id: string): DeviceType | undefined {
  return DEVICE_TYPES.find((d) => d.id === id);
}

/** The item kind a mounted entity gets (a device). */
export const ENTITY_ITEM_KIND: ItemKind = 'device';
