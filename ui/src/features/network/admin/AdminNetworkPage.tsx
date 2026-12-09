// SPDX-License-Identifier: Apache-2.0
//
// Administration › Network devices (docs/24 §12.7, ADR-0011 C-307): one page with five tabs (devices,
// credentials, discovery, traps, alert rules), the tab and the device being edited kept in the URL so
// a link from a device's settings tab opens its form. Administrators only (network.manage); the
// route guard sends everyone else away before this renders.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { PageHeader } from '../../../components/PageHeader';
import { ADMIN_NETWORK_TABS, AdminNetworkQ } from '../../../state/networkUrlState';
import { useUrlState } from '../../../state/useUrlState';
import { NetworkTabs } from '../parts';
import { NETWORK_PATH } from '../paths';

import { CredentialsAdmin } from './CredentialsAdmin';
import { DevicesAdmin } from './DevicesAdmin';
import { DiscoveryAdmin } from './DiscoveryAdmin';
import { RulesAdmin } from './RulesAdmin';
import { TrapSettingsAdmin } from './TrapSettingsAdmin';

import '../../../components/controls.css';
import '../network.css';

type AdminNetworkTab = (typeof ADMIN_NETWORK_TABS)[number];

export function AdminNetworkPage() {
  const { t } = useTranslation(['common', 'admin', 'network']);
  const { state, set } = useUrlState(AdminNetworkQ);
  const tab: AdminNetworkTab = state.tab;
  const tabs = useMemo(
    () => ADMIN_NETWORK_TABS.map((id) => ({ id, label: t(`network:admin.tab.${id}`) })),
    [t],
  );
  return (
    <div className="ndm" data-testid="ndm-admin-page">
      <PageHeader
        title={t('network:admin.title')}
        titleId="ndm-admin-title"
        description={t('network:admin.description')}
        actions={<Link to={NETWORK_PATH}>{t('network:admin.openNetwork')}</Link>}
      />
      <NetworkTabs
        tabs={tabs}
        value={tab}
        onChange={(next) => {
          set({ tab: next, edit: undefined, register: undefined }, { replace: false });
        }}
        label={t('network:admin.tabs')}
        idPrefix="ndm-admin"
      />
      <div
        className="ndm-panel"
        role="tabpanel"
        id="ndm-admin-panel"
        aria-labelledby={`ndm-admin-tab-${tab}`}
        data-testid={`ndm-admin-panel-${tab}`}
      >
        {tab === 'devices' && (
          <DevicesAdmin
            editId={state.edit}
            onEdit={(id) => {
              set({ tab: 'devices', edit: id, register: undefined }, { replace: false });
            }}
            register={state.register}
            onRegisterClosed={() => {
              set({ register: undefined }, { replace: true });
            }}
          />
        )}
        {tab === 'credentials' && <CredentialsAdmin />}
        {tab === 'discovery' && <DiscoveryAdmin />}
        {tab === 'traps' && <TrapSettingsAdmin />}
        {tab === 'rules' && <RulesAdmin />}
      </div>
    </div>
  );
}
