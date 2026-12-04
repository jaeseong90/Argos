// SPDX-License-Identifier: Apache-2.0
//
// Notification routing `/alerts/routing` (docs/15 §9.9, ADR-0010 C-274): two tabs, the ordered
// notification policies and the inhibition rules. Every signed-in user reads them; operators and
// administrators change them (16 §7.10, the same as rules), and the server enforces it anyway. The
// chosen tab is the page's own state (no URL parameter: there is one list per tab).
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { listInhibitions, listPolicies, routingKeys } from '../../../api/alertRouting';
import { PageHeader } from '../../../components/PageHeader';
import { Segmented } from '../../../components/Segmented';
import { useCan } from '../../../state/permissions';
import { useChannelsQuery } from '../history/data';

import { InhibitionsPanel } from './InhibitionsPanel';
import { PoliciesPanel } from './PoliciesPanel';

import '../common/alerts.css';
import './routing.css';

type Tab = 'policies' | 'inhibitions';

export function AlertRoutingPage() {
  const { t } = useTranslation(['common', 'alerts']);
  const canEdit = useCan('alerts.rules.edit');
  const [tab, setTab] = useState<Tab>('policies');
  const [newPolicy, setNewPolicy] = useState(0);
  const [newInhibition, setNewInhibition] = useState(0);
  const policies = useQuery({
    queryKey: routingKeys.policies(),
    queryFn: ({ signal }) => listPolicies(signal),
    staleTime: 15_000,
  });
  const inhibitions = useQuery({
    queryKey: routingKeys.inhibitions(),
    queryFn: ({ signal }) => listInhibitions(signal),
    staleTime: 15_000,
  });
  const channels = useChannelsQuery();

  return (
    <section
      className="alerts-page routing-page"
      aria-labelledby="alert-routing-title"
      data-testid="alert-routing"
      data-tab={tab}
      data-editable={canEdit ? 'true' : 'false'}
    >
      <PageHeader
        titleId="alert-routing-title"
        title={t('alerts:routing.title')}
        description={t('alerts:routing.description')}
        actions={
          canEdit ? (
            <button
              type="button"
              className="control-button control-button--primary"
              onClick={() => {
                if (tab === 'policies') {
                  setNewPolicy((n) => n + 1);
                } else {
                  setNewInhibition((n) => n + 1);
                }
              }}
              data-testid="routing-new"
            >
              {tab === 'policies'
                ? t('alerts:routing.policies.action.new')
                : t('alerts:routing.inhibitions.action.new')}
            </button>
          ) : (
            <span className="alerts-muted" data-testid="routing-read-only">
              {t('alerts:routing.readOnly')}
            </span>
          )
        }
      />
      <Segmented<Tab>
        ariaLabel={t('alerts:routing.tabs')}
        value={tab}
        onChange={setTab}
        options={[
          {
            value: 'policies',
            label: t('alerts:routing.tab.policies'),
            'data-testid': 'routing-tab-policies',
          },
          {
            value: 'inhibitions',
            label: t('alerts:routing.tab.inhibitions'),
            'data-testid': 'routing-tab-inhibitions',
          },
        ]}
        data-testid="routing-tabs"
      />
      {tab === 'policies' ? (
        <PoliciesPanel
          policies={policies.data}
          loading={policies.isPending}
          error={policies.isError ? policies.error : null}
          onRetry={() => {
            void policies.refetch();
          }}
          channels={channels.data?.data ?? []}
          canEdit={canEdit}
          editorRequest={newPolicy}
        />
      ) : (
        <InhibitionsPanel
          rules={inhibitions.data}
          loading={inhibitions.isPending}
          error={inhibitions.isError ? inhibitions.error : null}
          onRetry={() => {
            void inhibitions.refetch();
          }}
          canEdit={canEdit}
          editorRequest={newInhibition}
        />
      )}
    </section>
  );
}
