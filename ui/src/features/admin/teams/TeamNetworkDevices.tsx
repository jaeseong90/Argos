// SPDX-License-Identifier: Apache-2.0
//
// The network devices of a team, read only (docs/24 §13 PD-5, ADR-0011 C-307): how many devices
// are assigned to the team and a link to the device list filtered by the team's name. Devices are
// assigned on each device (its form and settings tab), not here: the team's database set never
// touches them. Data: `GET /api/v1/network/devices?team=<name>&limit=1` (the count is the list's
// `meta.total`). The team name is an operator-typed string: it goes to the URL encoded (SafeLink)
// and to the page through SafeText only.
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { listNetworkDevices, networkKeys } from '../../../api/network';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';

/** The device list filtered by one team (the list's `team` URL key). */
export function teamDevicesPath(teamName: string): string {
  return `/network/devices?team=${encodeURIComponent(teamName)}`;
}

export interface TeamNetworkDevicesProps {
  /** The team (its name is the device list's filter). */
  readonly team: { readonly id: string; readonly name: string };
}

export function TeamNetworkDevices({ team }: TeamNetworkDevicesProps) {
  const { t } = useTranslation(['common', 'admin']);
  const navigate = useNavigate();
  const devices = useQuery({
    queryKey: networkKeys.devices({ team: team.name, count: 'team' }),
    queryFn: ({ signal }) => listNetworkDevices({ team: team.name, limit: 1 }, signal),
    staleTime: 15_000,
    retry: false,
  });
  const count =
    devices.data === undefined ? null : (devices.data.meta.total ?? devices.data.data.length);
  let text: string;
  if (devices.isPending) {
    text = t('common:component.loading.label');
  } else if (count === null) {
    text = t('admin:teams.devices.unknown');
  } else {
    text = t('admin:teams.devices.count', { count });
  }
  return (
    <section className="admin-team-devices" data-testid="team-network-devices">
      <h3 className="admin-field__label">{t('admin:teams.devices.title')}</h3>
      <p className="admin-muted" data-testid="team-network-devices-count" data-count={count ?? ''}>
        {text}
      </p>
      <p className="admin-field__help">{t('admin:teams.devices.hint')}</p>
      {count !== null && count > 0 ? (
        <SafeLink
          href={teamDevicesPath(team.name)}
          onNavigate={(path) => {
            void navigate(path);
          }}
          data-testid="team-network-devices-link"
        >
          {t('admin:teams.devices.open')} (<SafeText value={team.name} peek={false} />)
        </SafeLink>
      ) : null}
    </section>
  );
}
