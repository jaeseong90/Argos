// SPDX-License-Identifier: Apache-2.0
//
// Instance administration `/admin/instances` (docs/15 §9.10, 05 §2.11-2 and §2.11-8, WO-39): for
// the chosen application, the instance table with its nine columns (state, name, agent version
// with the old/unsupported warning, configuration hash with the application-majority mismatch
// highlighted, last heartbeat, drops, clock offset, auto-disabled modules, IP capture mode), the
// archived list, archive (operators, instances not connected) and delete (administrators, archived
// instances only), the 7-day automatic archive note, and the collection health ranking tab. The
// state is the REST state of the instance list (the same basis as the overview, ADR-0010
// C-218 (3)). Instance names, hosts, versions and hashes are agent-sent text (SafeText).
//
// Look (docs/15 §13.1, ADR-0010 C-271): the shared page header with the view switch (Instances /
// Collection health) as a segmented control, the table in a card whose toolbar holds the
// application select, the archived switch and the automatic archive rule as an info tip. An agent
// older than the server (GET /about version; the server serves its own agent version, C-273) gets
// an "Update" mark next to its version, unless the server already calls it outdated or
// unsupported (`compat`).
import { useQueryClient } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { useAbout } from '../../../api/admin/about';
import { useAdminApps } from '../../../api/admin/apps';
import {
  adminInstanceKeys,
  archiveInstance,
  deleteInstance,
  hasConfigDrift,
  majorityConfigHash,
  useAdminInstances,
  type Instance,
} from '../../../api/admin/instances';
import { errorInfo } from '../../../api/errors';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { Hint } from '../../../components/Hint';
import { InfoTip } from '../../../components/InfoTip';
import { InstanceName } from '../../../components/InstanceName';
import { LoadingState } from '../../../components/LoadingState';
import { NavIcon } from '../../../components/NavIcon';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions, type RowAction } from '../../../components/RowActions';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { StatusBadge } from '../../../components/StatusBadge';
import { Switch } from '../../../components/Switch';
import { useCan } from '../../../state/permissions';
import { AdminInstancesQ } from '../../../state/urlState';
import { useClock, useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { MISSING_DASH } from '../../../utils/missing';
import { compatOf, ipModeOf, warnReasons } from '../../instances/header/model';
import { instanceUrl } from '../../instances/links';
import { STATE_COLUMN_WIDTH } from '../../instances/listModel';
import { CollectionRanking } from '../collection/CollectionRanking';
import { AdminAppPicker } from '../common/AdminAppPicker';
import { RelativeTimeCell, ROW_ACTIONS_WIDTH } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';
import { SummaryStrip, type SummaryItem } from '../common/SummaryStrip';

import { olderThanServer } from './agentVersion';

import '../../../components/controls.css';
import '../common/admin.css';

/** Days without a connection after which the server archives an instance (05 §2.11-2). */
export const AUTO_ARCHIVE_DAYS = 7;

type ScreenState = 'loading' | 'empty' | 'error' | 'ready' | 'noApp';
type Confirm =
  | { readonly kind: 'archive'; readonly instance: Instance }
  | { readonly kind: 'delete'; readonly instance: Instance };

/** True when an instance may be deleted: only from the archived list (docs/14 §4.3). */
export function deletable(instance: Instance): boolean {
  return instance.archived_at !== null;
}

/** True when an instance may be archived: not archived and not connected (UP/WARN/STALE). */
export function archivable(instance: Instance): boolean {
  return instance.archived_at === null && instance.state.toUpperCase() === 'DOWN';
}

/**
 * The summary strip of the instance list: how many are up, warning, busy, suspected down and down
 * (BUSY: ADR-0011 C-321).
 */
export function instancesSummary(
  instances: readonly Instance[],
  t: TFunction<['common', 'admin']>,
): SummaryItem[] {
  const count = (state: string): number => instances.filter((i) => i.state === state).length;
  const outdated = instances.filter((i) => {
    const compat = compatOf(i);
    return compat === 'old' || compat === 'unsupported';
  }).length;
  const up = count('UP');
  const warn = count('WARN');
  const stale = count('STALE');
  const busy = count('BUSY');
  const down = count('DOWN');
  return [
    { key: 'total', label: t('admin:instances.summary.total'), value: instances.length },
    {
      key: 'up',
      label: t('admin:instances.summary.up'),
      value: up,
      tone: up > 0 ? 'up' : 'default',
    },
    {
      key: 'warn',
      label: t('admin:instances.summary.warn'),
      value: warn,
      tone: warn > 0 ? 'warn' : 'default',
    },
    {
      key: 'busy',
      label: t('admin:instances.summary.busy'),
      value: busy,
      tone: busy > 0 ? 'warn' : 'default',
    },
    {
      key: 'stale',
      label: t('admin:instances.summary.stale'),
      value: stale,
      tone: stale > 0 ? 'warn' : 'default',
    },
    {
      key: 'down',
      label: t('admin:instances.summary.down'),
      value: down,
      tone: down > 0 ? 'down' : 'default',
    },
    {
      key: 'outdated',
      label: t('admin:instances.summary.outdated'),
      value: outdated,
      tone: outdated > 0 ? 'warn' : 'default',
    },
  ];
}

export function AdminInstancesPage() {
  const { t } = useTranslation(['common', 'admin']);
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const canArchive = useCan('instances.archive');
  const canDelete = useCan('apps.manage');
  const { state, set } = useUrlState(AdminInstancesQ);
  const time = useTimeRange(AdminInstancesQ);
  const now = useClock();
  const apps = useAdminApps();
  // The server version: agents older than it can be upgraded from this server (C-273).
  const about = useAbout();
  const serverVersion = about.data === undefined ? null : String(about.data.data.version);
  const appList = apps.data?.data ?? [];
  const appId = state.app ?? appList[0]?.app_id ?? null;
  const query = useAdminInstances(state.tab === 'list' ? appId : null, state.archived);
  const [confirm, setConfirm] = useState<Confirm | null>(null);
  const [confirmError, setConfirmError] = useState<unknown>(null);
  const [confirmPending, setConfirmPending] = useState(false);
  // The table's row count and Columns sit at the end of the filter row (round 4 review).
  const [tableTools, setTableTools] = useState<HTMLElement | null>(null);

  const instances = query.data?.data ?? [];
  const majority = majorityConfigHash(instances);
  const carried = {
    time: state.time,
    live: false,
    kind: state.kind,
    env: state.env,
    kiosk: false,
  };

  const runConfirm = async (): Promise<void> => {
    if (confirm === null) {
      return;
    }
    setConfirmPending(true);
    setConfirmError(null);
    try {
      if (confirm.kind === 'archive') {
        await archiveInstance(confirm.instance.instance_id);
      } else {
        await deleteInstance(confirm.instance.instance_id);
      }
      setConfirm(null);
      void queryClient.invalidateQueries({ queryKey: adminInstanceKeys.all() });
    } catch (failure) {
      setConfirmError(failure);
    } finally {
      setConfirmPending(false);
    }
  };

  // The ten columns fit 1366×768 without a sideways scroll (readability audit X-09, C-283 (4)):
  // the state badge has room for "Suspected down", the instance name keeps its distinguishing tail
  // (InstanceName, X-01) and opens the instance, a version or hash mark is a short badge or icon
  // with its explanation in a hint, and the cut values are read through the truncation peek.
  const columns: DataTableColumn<Instance>[] = [
    {
      id: 'state',
      header: t('admin:instances.column.state'),
      value: (row) => row.state,
      width: STATE_COLUMN_WIDTH,
      render: (row) => (
        <StatusBadge
          status={row.state}
          warnReasons={warnReasons(row)}
          cause={row.state_cause ?? null}
          since={row.state_since ?? null}
          liveness={row.liveness ?? null}
          data-testid="admin-instance-state"
        />
      ),
    },
    {
      id: 'name',
      header: t('admin:instances.column.name'),
      value: (row) => row.name,
      width: 120,
      grow: 2,
      render: (row) => (
        <SafeLink
          href={instanceUrl(row.app.app_id, row.instance_id, carried)}
          onNavigate={(path) => {
            void navigate(path);
          }}
        >
          <InstanceName name={row.name} data-testid="admin-instance-name" />
        </SafeLink>
      ),
    },
    {
      id: 'agent_version',
      header: t('admin:instances.column.agent_version'),
      value: (row) => row.agent_version,
      width: 136,
      render: (row) => {
        const compat = compatOf(row);
        const agentVersion = row.agent_version === null ? null : String(row.agent_version);
        const older =
          compat !== 'old' &&
          compat !== 'unsupported' &&
          olderThanServer(agentVersion, serverVersion);
        return (
          <span
            className="admin-cell-split"
            data-compat={compat ?? undefined}
            data-older={older ? 'true' : 'false'}
          >
            <SafeText value={row.agent_version} mono />
            {compat === 'old' ? (
              <span
                className="admin-badge admin-badge--sm admin-badge--warn"
                data-testid="admin-instance-compat"
              >
                {t('admin:instances.compatOld')}
              </span>
            ) : compat === 'unsupported' ? (
              <span
                className="admin-badge admin-badge--sm admin-badge--error"
                data-testid="admin-instance-compat"
              >
                {t('admin:instances.compatUnsupported')}
              </span>
            ) : older && serverVersion !== null ? (
              <Hint title={t('admin:instances.updateTooltip', { version: serverVersion })}>
                <span
                  className="admin-badge admin-badge--sm admin-badge--info"
                  data-testid="admin-instance-update"
                >
                  {t('admin:instances.updateAvailable')}
                </span>
              </Hint>
            ) : null}
          </span>
        );
      },
    },
    {
      id: 'config_hash',
      header: t('admin:instances.column.config_hash'),
      value: (row) => row.config_hash,
      width: 104,
      render: (row) => {
        const drift = hasConfigDrift(row, majority);
        return (
          <span
            className={drift ? 'admin-cell-split admin-drift' : 'admin-cell-split'}
            data-drift={drift ? 'true' : 'false'}
            data-testid="admin-instance-config-hash"
          >
            <SafeText value={row.config_hash} mono />
            {drift ? (
              <Hint title={t('admin:instances.driftHint')}>
                <span className="admin-drift__mark" data-testid="admin-instance-drift">
                  <span aria-hidden="true">
                    <NavIcon name="notice-warn" />
                  </span>
                  <span className="visually-hidden">{t('admin:instances.drift')}</span>
                </span>
              </Hint>
            ) : null}
          </span>
        );
      },
    },
    {
      id: 'last_heartbeat',
      header: t('admin:instances.column.last_heartbeat'),
      value: (row) => row.last_heartbeat_at,
      kind: 'datetime',
      // "12 s ago" with the exact time and its UTC offset in the hint: no zone in the header.
      timeZone: false,
      width: 104,
      render: (row) => <RelativeTimeCell iso={row.last_heartbeat_at} now={now} />,
    },
    {
      id: 'drops',
      header: t('admin:instances.column.drops'),
      value: (row) => row.drops_24h,
      kind: 'count',
      width: 64,
    },
    {
      id: 'clock_skew',
      header: t('admin:instances.column.clock_skew'),
      value: (row) => row.clock_skew_ms,
      kind: 'ms',
      width: 72,
    },
    {
      id: 'modules_disabled',
      header: t('admin:instances.column.modules_disabled'),
      value: (row) => (row.modules_disabled === null ? null : row.modules_disabled.length),
      width: 112,
      grow: 1,
      render: (row) =>
        row.modules_disabled === null ? (
          <span className="admin-muted">{MISSING_DASH}</span>
        ) : row.modules_disabled.length === 0 ? (
          <span className="admin-muted">{t('admin:instances.noModulesDisabled')}</span>
        ) : (
          <SafeText value={row.modules_disabled.join(', ')} />
        ),
    },
    {
      id: 'ip_mode',
      header: t('admin:instances.column.ip_mode'),
      value: (row) => row.ip_mode,
      width: 88,
      render: (row) => {
        const mode = ipModeOf(row);
        return mode === null ? (
          <span className="admin-muted">{MISSING_DASH}</span>
        ) : (
          <span data-mode={mode}>{t(`admin:instances.ipMode.${mode}`)}</span>
        );
      },
    },
  ];
  if (canArchive) {
    // One "⋯" per row, always visible (round 4 review: buttons shown only under the pointer left
    // an empty column): archive a disconnected instance, delete an archived one; a connected
    // instance says in the menu why it cannot be archived.
    columns.push({
      id: 'actions',
      pin: 'end',
      header: t('admin:common.actions'),
      value: () => null,
      width: ROW_ACTIONS_WIDTH,
      hideable: false,
      sortable: false,
      render: (row) => {
        const items: RowAction[] = [];
        if (deletable(row)) {
          if (canDelete) {
            items.push({
              label: t('admin:instances.delete'),
              danger: true,
              onClick: () => {
                setConfirmError(null);
                setConfirm({ kind: 'delete', instance: row });
              },
              'data-testid': 'admin-instance-delete',
            });
          }
        } else if (archivable(row)) {
          items.push({
            label: t('admin:instances.archive'),
            onClick: () => {
              setConfirmError(null);
              setConfirm({ kind: 'archive', instance: row });
            },
            'data-testid': 'admin-instance-archive',
          });
        } else {
          items.push({
            label: t('admin:instances.archiveWhenDisconnected'),
            disabled: true,
            onClick: () => undefined,
            'data-testid': 'admin-instance-archive',
          });
        }
        return items.length === 0 ? null : (
          <RowActions label={t('admin:instances.more')} items={items} />
        );
      },
    });
  }

  let screenState: ScreenState;
  if (apps.isPending || (appId !== null && query.isPending && state.tab === 'list')) {
    screenState = 'loading';
  } else if (apps.isError || query.isError) {
    screenState = 'error';
  } else if (appId === null) {
    screenState = 'noApp';
  } else if (state.tab === 'list' && instances.length === 0) {
    screenState = 'empty';
  } else {
    screenState = 'ready';
  }

  const picker = (
    <AdminAppPicker
      apps={appList}
      value={appId}
      onChange={(next) => {
        set({ app: next });
      }}
    />
  );

  return (
    <section
      className="admin-page"
      aria-labelledby="admin-instances-title"
      aria-busy={screenState === 'loading' || undefined}
      data-testid="admin-instances"
      data-state={screenState === 'noApp' ? 'empty' : screenState}
      data-tab={state.tab}
      data-app-id={appId === null ? undefined : String(appId)}
    >
      <PageHeader
        titleId="admin-instances-title"
        title={t('admin:instances.title')}
        description={t('admin:instances.description')}
        actions={
          <Segmented<'list' | 'collection'>
            ariaLabel={t('admin:instances.viewLabel')}
            value={state.tab}
            onChange={(tab) => {
              set({ tab });
            }}
            options={[
              {
                value: 'list',
                label: t('admin:instances.tabList'),
                'data-testid': 'admin-instances-tab-list',
              },
              {
                value: 'collection',
                label: t('admin:instances.tabCollection'),
                'data-testid': 'admin-instances-tab-collection',
              },
            ]}
          />
        }
      />
      {screenState === 'ready' && state.tab === 'list' ? (
        <SummaryStrip
          label={t('admin:instances.summary.label')}
          items={instancesSummary(instances, t)}
          data-testid="admin-instances-summary"
        />
      ) : null}
      {screenState === 'loading' ? (
        <Card className="admin-table-card" flush aria-label={t('admin:instances.title')}>
          <div className="admin-table-card__state">
            <LoadingState variant="table" data-testid="admin-instances-loading" />
          </div>
        </Card>
      ) : screenState === 'error' ? (
        <Card className="admin-table-card" flush aria-label={t('admin:instances.title')}>
          <div className="admin-table-card__state">
            <ErrorState
              error={errorInfo(apps.isError ? apps.error : query.error)}
              onRetry={() => {
                void apps.refetch();
                void query.refetch();
              }}
              data-testid="admin-instances-error"
            />
          </div>
        </Card>
      ) : screenState === 'noApp' || appId === null ? (
        <Card className="admin-table-card" flush aria-label={t('admin:instances.title')}>
          <div className="admin-table-card__state">
            <EmptyState
              title={t('admin:instances.noApp.title')}
              description={t('admin:instances.noApp.description')}
              actions={[
                {
                  label: t('admin:instances.noApp.action'),
                  primary: true,
                  onClick: () => {
                    void navigate('/admin/apps');
                  },
                },
              ]}
              data-testid="admin-instances-no-app"
            />
          </div>
        </Card>
      ) : state.tab === 'collection' ? (
        <CollectionRanking
          appId={appId}
          from={new Date(time.resolved.from).toISOString()}
          to={new Date(time.resolved.to).toISOString()}
          sort={state.sort}
          onSortChange={(key) => {
            set({ sort: `${key}:desc` });
          }}
          carried={carried}
          picker={picker}
        />
      ) : (
        <Card
          className="admin-table-card"
          flush
          aria-label={t('admin:instances.title')}
          toolbar={
            <div className="admin-filters">
              {picker}
              <Switch
                checked={state.archived}
                onChange={(next) => {
                  set({ archived: next });
                }}
                label={t('admin:instances.showArchived')}
                data-testid="admin-instances-archived"
              />
              <InfoTip
                label={t('admin:instances.autoArchiveLabel')}
                data-testid="admin-instances-auto-archive"
              >
                {t('admin:instances.autoArchive', { days: AUTO_ARCHIVE_DAYS })}
              </InfoTip>
              <span ref={setTableTools} className="admin-filters__end" />
            </div>
          }
        >
          {screenState === 'empty' ? (
            <div className="admin-table-card__state">
              <EmptyState
                title={
                  state.archived
                    ? t('admin:instances.emptyArchived.title')
                    : t('admin:instances.empty.title')
                }
                description={
                  state.archived
                    ? t('admin:instances.emptyArchived.description')
                    : t('admin:instances.empty.description')
                }
                data-testid="admin-instances-empty"
              />
            </div>
          ) : (
            <DataTable
              tableId="admin-instances"
              caption={t('admin:instances.title')}
              columns={columns}
              rows={instances}
              rowKey={(row) => String(row.instance_id)}
              dataComplete
              toolbarTarget={tableTools}
              onRowOpen={(row) => {
                void navigate(instanceUrl(appId, row.instance_id, carried));
              }}
              rowAttributes={(row) => ({
                'data-instance-id': String(row.instance_id),
                'data-state': row.state,
                'data-archived': row.archived_at === null ? 'false' : 'true',
              })}
            />
          )}
        </Card>
      )}
      <ConfirmDialog
        open={confirm !== null}
        title={
          confirm?.kind === 'delete'
            ? t('admin:instances.deleteTitle')
            : t('admin:instances.archiveTitle')
        }
        impact={
          confirm?.kind === 'delete'
            ? t('admin:instances.deleteImpact')
            : t('admin:instances.archiveImpact')
        }
        okLabel={
          confirm?.kind === 'delete' ? t('admin:instances.delete') : t('admin:instances.archive')
        }
        pending={confirmPending}
        error={confirmError}
        onCancel={() => {
          setConfirm(null);
        }}
        onOk={() => {
          void runConfirm();
        }}
      >
        {confirm === null ? null : (
          <p className="admin-note">
            <SafeText value={confirm.instance.name} mono />
          </p>
        )}
      </ConfirmDialog>
    </section>
  );
}
