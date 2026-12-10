// SPDX-License-Identifier: Apache-2.0
//
// The section links of the Network screen (docs/25 §5, ADR-0011 C-322). Since the side menu shows
// the current area's items (docs/26 §1, ADR-0011 C-325), the Network area's screens are menu items
// (overview, devices, interfaces, topology, events, server rooms, performance; docs/26 §3.1) and
// the links under the page header are gone: the component renders nothing and stays for the
// screens that still place it.

export const NETWORK_SECTIONS = ['devices', 'topology', 'facility'] as const;
export type NetworkSection = (typeof NETWORK_SECTIONS)[number];

export const NetworkSections: (props: { readonly current: NetworkSection }) => null = () => null;
