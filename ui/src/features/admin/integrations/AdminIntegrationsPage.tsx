// SPDX-License-Identifier: Apache-2.0
//
// Administration > Integrations `/admin/integrations` (ADR-0011 C-295 (4), C-333~C-336, docs/15):
// one screen with a tab per kind of connection, the tab in the URL (`tab`). Databases (the
// default): the monitored databases with the runner's status (state, worst item, reason, last
// check, retry), the add and edit form with the connection test, the per-item health, deletion
// with the name typed again, and the JDBC drivers (shipped ones and the jars of the driver
// directory with their versions, SHA-256 and supported server versions); the list and the drivers
// load separately: a failure of one leaves the other usable. AWS accounts, Kafka clusters and
// host agents are their own tabs (AwsAccountsTab, KafkaClustersTab, HostAgentsTab). Administrators
// only (`integrations.manage`).
import { useQueryClient } from '@tanstack/react-query';
import { Fragment, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  TARGETS_MAX,
  deleteTarget,
  integrationKeys,
  useCollectionItems,
  useDrivers,
  useTargetHealth,
  useTargets,
  type Target,
} from '../../../api/admin/integrations';
import { errorInfo } from '../../../api/errors';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { AdminIntegrationsQ, INTEGRATION_TABS } from '../../../state/infraUrlState';
import { useClock } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { InstallSqlFix } from '../../databases/dbm/InstallSqlSection';
import { InfraTabs } from '../../infra/InfraTabs';
import { RelativeTimeCell, TimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

import { AwsAccountsTab } from './AwsAccountsTab';
import { HostAgentsTab } from './HostAgentsTab';
import { KafkaClustersTab } from './KafkaClustersTab';
import { DriversBody, Drawer, StatusPill, useReasonText } from './parts';
import { TargetForm } from './TargetForm';

import '../../../components/controls.css';
import '../common/admin.css';
import './integrations.css';

type Editing = { readonly target: Target | null } | null;

type IntegrationTab = (typeof INTEGRATION_TABS)[number];

export function AdminIntegrationsPage() {
  const { t } = useTranslation(['integrations', 'admin', 'infra']);
  const { state, set } = useUrlState(AdminIntegrationsQ);
  const tab: IntegrationTab = state.tab;
  const tabs = (
    <InfraTabs<IntegrationTab>
      tabs={INTEGRATION_TABS.map((id) => ({ id, label: t(`infra:integrationTabs.${id}`) }))}
      value={tab}
      onChange={(next) => {
        set({ tab: next }, { replace: false });
      }}
      label={t('infra:integrationTabs.label')}
      idPrefix="integrations"
    />
  );
  const panel =
    tab === 'aws' ? (
      <AwsAccountsTab tabs={tabs} />
    ) : tab === 'kafka' ? (
      <KafkaClustersTab tabs={tabs} />
    ) : tab === 'hosts' ? (
      <HostAgentsTab tabs={tabs} />
    ) : (
      <DatabasesTab tabs={tabs} />
    );
  return (
    <div role="tabpanel" id="integrations-panel" aria-labelledby={`integrations-tab-${tab}`}>
      {panel}
    </div>
  );
}

function DatabasesTab({ tabs }: { readonly tabs: ReactNode }) {
  const { t } = useTranslation(['integrations', 'admin']);
  const queryClient = useQueryClient();
  const targets = useTargets();
  const drivers = useDrivers();
  const items = useCollectionItems();
  const now = useClock();
  const reasonText = useReasonText();
  const [editing, setEditing] = useState<Editing>(null);
  const [healthOf, setHealthOf] = useState<Target | null>(null);
  const [deleting, setDeleting] = useState<Target | null>(null);
  const [confirmName, setConfirmName] = useState('');
  const [deletePending, setDeletePending] = useState(false);
  const [deleteError, setDeleteError] = useState<unknown>(null);

  const list = targets.data?.targets ?? [];
  const atLimit = list.length >= TARGETS_MAX;

  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: integrationKeys.all() });
  };

  const runDelete = async (): Promise<void> => {
    if (deleting === null) {
      return;
    }
    setDeletePending(true);
    setDeleteError(null);
    try {
      await deleteTarget(deleting.id);
      setDeleting(null);
      refresh();
    } catch (failure) {
      setDeleteError(failure);
    } finally {
      setDeletePending(false);
    }
  };

  const columns: DataTableColumn<Target>[] = [
    {
      id: 'name',
      header: t('integrations:column.name'),
      value: (row) => row.name,
      grow: 1,
      render: (row) => (
        <button
          type="button"
          className="admin-disclosure control-button--link"
          onClick={() => {
            setHealthOf(row);
          }}
          data-testid="integrations-row-name"
        >
          <SafeText value={row.name} />
        </button>
      ),
    },
    {
      id: 'vendor',
      header: t('integrations:column.vendor'),
      value: (row) => row.vendor,
      width: 140,
      render: (row) => (
        <span className="admin-cell-split">
          <span>{t(`integrations:vendor.${row.vendor}`)}</span>
          {row.variant === 'self_hosted' ? null : (
            <span className="admin-badge admin-badge--sm admin-badge--info">
              {t(`integrations:variant.${row.variant}`)}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'address',
      header: t('integrations:column.address'),
      value: (row) => row.identityKey,
      grow: 1,
      render: (row) => (
        <span className="admin-cell-split">
          <SafeText value={row.host} mono />
          <span className="admin-muted">
            :{row.port}
            {row.oracleService === null ? '' : '/'}
          </span>
          {row.oracleService === null ? null : <SafeText value={row.oracleService} mono />}
          {row.warnings.length === 0 ? null : (
            <span
              className="admin-badge admin-badge--sm admin-badge--warn"
              title={undefined}
              data-testid="integrations-row-warning"
            >
              !
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'username',
      header: t('integrations:column.username'),
      value: (row) => row.username,
      width: 120,
      render: (row) => <SafeText value={row.username} mono />,
    },
    {
      id: 'tls',
      header: t('integrations:column.tls'),
      value: (row) => row.tlsMode,
      width: 150,
      render: (row) => (
        <span
          className={row.tlsMode === 'verify_full' ? undefined : 'admin-warn-text'}
          data-tls={row.tlsMode}
        >
          {t(`integrations:tls.${row.tlsMode}`)}
        </span>
      ),
    },
    {
      id: 'status',
      header: t('integrations:column.status'),
      value: (row) => row.status.overall,
      width: 220,
      render: (row) => {
        const why = reasonText(row.status.reason);
        const label =
          row.status.state === 'connected' || row.status.state === 'backoff'
            ? t(`integrations:status.${row.status.overall}`)
            : t(`integrations:state.${row.status.state}`);
        return (
          <span
            className="admin-cell-split"
            data-testid="integrations-row-status"
            data-state={row.status.state}
          >
            <StatusPill status={row.status.overall} label={label} />
            {why === null || row.status.overall === 'ok' ? null : (
              <span className="admin-muted admin-cell-line">{why}</span>
            )}
          </span>
        );
      },
    },
    {
      id: 'last_check',
      header: t('integrations:column.lastCheck'),
      value: (row) => row.status.last_check_at,
      width: 120,
      render: (row) => <RelativeTimeCell iso={row.status.last_check_at} now={now} />,
    },
    {
      id: 'actions',
      pin: 'end',
      header: t('integrations:column.actions'),
      value: () => null,
      width: 120,
      hideable: false,
      sortable: false,
      render: (row) => (
        <RowActions
          label={t('integrations:action.more')}
          primary={{
            label: t('integrations:action.edit'),
            onClick: () => {
              setEditing({ target: row });
            },
            'data-testid': 'integrations-edit',
          }}
          items={[
            {
              label: t('integrations:action.health'),
              onClick: () => {
                setHealthOf(row);
              },
              'data-testid': 'integrations-health',
            },
            {
              label: t('integrations:action.delete'),
              danger: true,
              onClick: () => {
                setDeleteError(null);
                setConfirmName('');
                setDeleting(row);
              },
              'data-testid': 'integrations-delete',
            },
          ]}
        />
      ),
    },
  ];

  const screenState = targets.isPending
    ? 'loading'
    : targets.isError
      ? 'error'
      : list.length === 0
        ? 'empty'
        : 'ready';

  return (
    <section
      className="admin-page"
      aria-labelledby="admin-integrations-title"
      aria-busy={screenState === 'loading' || undefined}
      data-testid="admin-integrations"
      data-state={screenState}
    >
      <PageHeader
        titleId="admin-integrations-title"
        title={t('integrations:title')}
        description={t('integrations:description')}
        meta={
          screenState === 'ready' ? (
            <span className="admin-muted" data-testid="integrations-count">
              {t('integrations:limit', { count: list.length, max: TARGETS_MAX })}
            </span>
          ) : undefined
        }
        actions={
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={atLimit || targets.isPending}
            onClick={() => {
              setEditing({ target: null });
            }}
            data-testid="integrations-add"
          >
            {t('integrations:add')}
          </button>
        }
      />
      {tabs}
      {atLimit ? (
        <Notice tone="warn" data-testid="integrations-limit">
          {t('integrations:limitReached', { max: TARGETS_MAX })}
        </Notice>
      ) : null}
      {targets.data?.truncated ? (
        <Notice tone="warn">{t('integrations:truncated', { max: TARGETS_MAX })}</Notice>
      ) : null}
      <Card className="admin-table-card" flush aria-label={t('integrations:title')}>
        {screenState === 'loading' ? (
          <div className="admin-table-card__state">
            <LoadingState variant="table" data-testid="integrations-loading" />
          </div>
        ) : screenState === 'error' ? (
          <div className="admin-table-card__state">
            <ErrorState
              error={errorInfo(targets.error)}
              onRetry={() => {
                void targets.refetch();
              }}
              data-testid="integrations-error"
            />
          </div>
        ) : screenState === 'empty' ? (
          <div className="admin-table-card__state">
            <EmptyState
              title={t('integrations:empty.title')}
              description={t('integrations:empty.description')}
              data-testid="integrations-empty"
            />
          </div>
        ) : (
          <DataTable
            tableId="admin-integrations"
            caption={t('integrations:title')}
            columns={columns}
            rows={list}
            rowKey={(row) => row.id}
            dataComplete
            rowAttributes={(row) => ({
              'data-target-id': row.id,
              'data-status': row.status.overall,
            })}
          />
        )}
      </Card>
      <Card
        title={t('integrations:drivers.title')}
        description={t('integrations:drivers.description')}
        actions={
          <button
            type="button"
            className="control-button"
            onClick={() => {
              void drivers.refetch();
            }}
            data-testid="integrations-drivers-refresh"
          >
            {t('integrations:drivers.refresh')}
          </button>
        }
      >
        {drivers.isPending ? (
          <LoadingState variant="block" data-testid="integrations-drivers-loading" />
        ) : drivers.isError ? (
          <ErrorState
            error={errorInfo(drivers.error)}
            onRetry={() => {
              void drivers.refetch();
            }}
            data-testid="integrations-drivers-error"
          />
        ) : (
          <DriversBody drivers={drivers.data} />
        )}
      </Card>
      {editing === null ? null : (
        <TargetForm
          target={editing.target}
          drivers={drivers.data}
          catalog={items.data ?? []}
          onClose={() => {
            setEditing(null);
          }}
          onSaved={() => {
            setEditing(null);
            refresh();
          }}
        />
      )}
      {healthOf === null ? null : (
        <HealthDrawer
          target={healthOf}
          onClose={() => {
            setHealthOf(null);
          }}
        />
      )}
      <ConfirmDialog
        open={deleting !== null}
        title={t('integrations:delete.title')}
        impact={t('integrations:delete.impact')}
        okLabel={t('integrations:delete.ok')}
        okDisabled={deleting === null || confirmName !== String(deleting.name)}
        pending={deletePending}
        error={deleteError}
        onCancel={() => {
          setDeleting(null);
        }}
        onOk={() => {
          void runDelete();
        }}
      >
        {deleting === null ? null : (
          <p className="admin-note" data-testid="integrations-delete-target">
            <SafeText value={deleting.name} />
          </p>
        )}
        <label className="admin-field">
          <span className="admin-field__label">{t('integrations:delete.confirm')}</span>
          <input
            className="admin-input"
            autoComplete="off"
            value={confirmName}
            onChange={(e) => {
              setConfirmName(e.target.value);
            }}
            data-testid="integrations-delete-name"
          />
        </label>
      </ConfirmDialog>
    </section>
  );
}

function HealthDrawer({
  target,
  onClose,
}: {
  readonly target: Target;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['integrations']);
  const health = useTargetHealth(target.id);
  const reasonText = useReasonText();
  const format = useFormat();
  const now = useClock();
  const h = health.data;
  // The reported version picks the setup script version (a lookup key, never rendered by it).
  const serverVersion: string | null = h?.serverVersion ?? null;
  return (
    <Drawer
      title={
        <>
          <SafeText value={target.name} /> · {t('integrations:health.title')}
        </>
      }
      onClose={onClose}
      data-testid="integrations-health-drawer"
    >
      {health.isPending ? (
        <LoadingState variant="block" />
      ) : health.isError ? (
        <ErrorState
          error={errorInfo(health.error)}
          onRetry={() => {
            void health.refetch();
          }}
        />
      ) : h === undefined ? null : (
        <>
          <dl className="integrations-facts" data-testid="integrations-health-summary">
            <dt>{t('integrations:column.status')}</dt>
            <dd>
              <StatusPill
                status={h.status.overall}
                label={t(`integrations:state.${h.status.state}`)}
                data-testid="integrations-health-state"
              />
              {h.status.consecutive_failures > 0 ? (
                <span className="admin-muted">
                  {' '}
                  · {t('integrations:failures', { count: h.status.consecutive_failures })}
                </span>
              ) : null}
              {h.status.next_check_at === null ? null : (
                <span className="admin-muted">
                  {' · '}
                  {t('integrations:retryIn', {
                    time: format.relative(Date.parse(h.status.next_check_at), now),
                  })}
                </span>
              )}
            </dd>
            {h.status.connected_since === null ? null : (
              <>
                <dt>{t('integrations:health.connectedSince')}</dt>
                <dd>
                  <TimeCell iso={h.status.connected_since} />
                </dd>
              </>
            )}
            {h.serverVersionText === null ? null : (
              <>
                <dt>{t('integrations:health.server')}</dt>
                <dd>
                  <SafeText value={h.serverVersionText} maxLines={2} />
                </dd>
              </>
            )}
            {h.driverInUse === null ? null : (
              <>
                <dt>{t('integrations:column.driver')}</dt>
                <dd>
                  <SafeText value={h.driverInUse} mono />{' '}
                  {h.driverVersion === null ? null : <SafeText value={h.driverVersion} mono />}{' '}
                  <span className="admin-muted">
                    {t(`integrations:support.${h.driverSupport}`)}
                  </span>
                </dd>
              </>
            )}
          </dl>
          {h.items.length === 0 ? (
            <p className="admin-muted">{t('integrations:health.noItems')}</p>
          ) : (
            h.items.map((item) => (
              <section
                key={item.item}
                className="admin-panel"
                data-testid="integrations-health-item"
                data-status={item.status}
              >
                <h3 className="admin-panel__title">
                  <span className="admin-code-word">{item.item}</span>{' '}
                  <StatusPill
                    status={item.status}
                    label={t(`integrations:status.${item.status}`)}
                  />
                </h3>
                {item.reason === null ? null : (
                  <p className="admin-note">
                    <strong>{reasonText(item.reason)}</strong>
                    {item.hint === null ? null : (
                      <>
                        {' — '}
                        <SafeText value={item.hint} maxLines={4} />
                      </>
                    )}
                  </p>
                )}
                {/* The setup statements this item needs (ADR-0011 C-306). */}
                {item.status === 'ok' || item.reason === null ? null : (
                  <InstallSqlFix
                    vendor={target.vendor}
                    variant={target.variant}
                    serverVersion={serverVersion}
                    item={item.item}
                  />
                )}
                <dl className="integrations-facts">
                  <dt>{t('integrations:health.lastRun')}</dt>
                  <dd>
                    <RelativeTimeCell iso={item.lastRunAt} now={now} />
                  </dd>
                  <dt>{t('integrations:health.lastOk')}</dt>
                  <dd>
                    <RelativeTimeCell iso={item.lastOkAt} now={now} />
                  </dd>
                  <dt>{t('integrations:health.duration')}</dt>
                  <dd>{format.duration(item.durationMs)}</dd>
                  {item.detail === null ? null : (
                    <>
                      <dt>{t('integrations:health.detail')}</dt>
                      <dd>
                        <SafeText value={item.detail} maxLines={4} />
                      </dd>
                    </>
                  )}
                  {item.facts.map(([key, value]) => (
                    <Fragment key={key}>
                      <dt>
                        <span className="admin-code-word">{key}</span>
                      </dt>
                      <dd>
                        <SafeText value={value} maxLines={2} />
                      </dd>
                    </Fragment>
                  ))}
                </dl>
              </section>
            ))
          )}
        </>
      )}
    </Drawer>
  );
}
