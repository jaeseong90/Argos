// SPDX-License-Identifier: Apache-2.0
//
// The sections of the Network screen (docs/25 §5, ADR-0011 C-322): Devices (the list), Topology
// (the map) and Facilities (sites, rooms and racks), shown as links under the page header. The
// side menu keeps one "Network" line (the 1366 × 768 menu rule of C-307 NDM-UI (1)); the current
// section carries aria-current="page", and every section is a plain address (a link can be opened
// in a new tab or shared).
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { FACILITY_PATH, NETWORK_PATH, TOPOLOGY_PATH } from './paths';
import './network.css';

export const NETWORK_SECTIONS = ['devices', 'topology', 'facility'] as const;
export type NetworkSection = (typeof NETWORK_SECTIONS)[number];

const SECTION_PATHS: Readonly<Record<NetworkSection, string>> = {
  devices: NETWORK_PATH,
  topology: TOPOLOGY_PATH,
  facility: FACILITY_PATH,
};

export function NetworkSections({ current }: { readonly current: NetworkSection }) {
  const { t } = useTranslation(['common', 'network']);
  return (
    <nav aria-label={t('network:sections.label')} data-testid="network-sections">
      <ul className="network-sections">
        {NETWORK_SECTIONS.map((section) => (
          <li key={section}>
            <Link
              to={SECTION_PATHS[section]}
              className="network-sections__link"
              aria-current={section === current ? 'page' : undefined}
              data-testid={`network-section-${section}`}
            >
              {t(`network:sections.${section}`)}
            </Link>
          </li>
        ))}
      </ul>
    </nav>
  );
}
