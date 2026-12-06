// SPDX-License-Identifier: Apache-2.0
//
// Maintenance windows `/alerts/maintenance` (ADR-0010 C-285 (2), docs/15 §9.9): the windows active
// now, upcoming one-off windows, recurring weekly windows and the recent past (30 days), each with
// its scope, schedule and the time that matters (ends, starts, next, ended). Operators create,
// change, end now and delete windows (a mute made from an alert row is a window too, marked as
// such). While a window covers an alert, the server keeps evaluating and recording it and holds
// only its notifications; when the window ends, the alerts still firing get one notice. Names,
// reasons, application and team names are operator or collected text (SafeText, SEC-60).
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  deleteMaintenance,
  endMaintenance,
  listMaintenance,
  WEEKDAYS,
  type MaintenanceWindow,
} from '../../../api/alertMaintenance';
import { listAlertRuleOptions } from '../../../api/alerts';
import { listApps } from '../../../api/apps';
import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import { useTeams } from '../../../api/teams';
import type { Untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions, type RowAction } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { useCan } from '../../../state/permissions';
import { MaintenanceQ } from '../../../state/urlState';
import { useUrlState } from '../../../state/useUrlState';
import { AlertDialog } from '../common/AlertDialog';

import { MaintenanceEditor } from './MaintenanceEditor';
import { sections } from './maintenanceModel';

import '../common/alerts.css';

type SectionKey = 'active' | 'upcoming' | 'recurring' | 'past';
const SECTION_KEYS: readonly SectionKey[] = ['active', 'upcoming', 'recurring', 'past'];

export function AlertMaintenancePage({ now = Date.now }: { readonly now?: () => number }) {
  const { t } = useTranslation(['common', 'alerts']);
  const format = useFormat();
  const queryClient = useQueryClient();
  const { state } = useUrlState(MaintenanceQ);
  const canEdit = useCan('alerts.ack');
  const seesAll = useCan('alerts.routing.view');
  const query = useQuery({
    queryKey: queryKeys.alerts.maintenance(),
    queryFn: ({ signal }) => listMaintenance(signal),
    refetchInterval: 30_000,
  });
  const appsQuery = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const rulesQuery = useQuery({
    queryKey: queryKeys.alerts.ruleOptions(null),
    queryFn: ({ signal }) => listAlertRuleOptions(null, signal),
    staleTime: 60_000,
    enabled: canEdit,
  });
  const teams = useTeams();
  const [editing, setEditing] = useState<MaintenanceWindow | 'new' | null>(null);
  const [deleting, setDeleting] = useState<MaintenanceWindow | null>(null);
  const end = useMutation({
    mutationFn: (id: string) => endMaintenance(id),
    onSettled: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.alerts.all() });
    },
  });
  const remove = useMutation({
    mutationFn: (id: string) => deleteMaintenance(id),
    onSuccess: () => {
      setDeleting(null);
      void queryClient.invalidateQueries({ queryKey: queryKeys.alerts.all() });
    },
  });

  const appNames = useMemo(() => {
    const map = new Map<number, Untrusted>();
    for (const app of appsQuery.data?.data ?? []) {
      map.set(app.app_id, app.name);
    }
    return map;
  }, [appsQuery.data]);
  const teamNames = useMemo(() => {
    const map = new Map<string, Untrusted>();
    for (const team of teams.data?.data ?? []) {
      map.set(team.id, team.name);
    }
    return map;
  }, [teams.data]);
  const windows = query.data?.data ?? [];
  const grouped = sections(windows);
  const timeZone =
    windows[0]?.schedule.time_zone ?? Intl.DateTimeFormat().resolvedOptions().timeZone;

  const when = (iso: string | null | undefined): string =>
    iso === null || iso === undefined ? '' : format.dateTimeWithOffset(Date.parse(iso));
  const scopeOf = (w: MaintenanceWindow) => {
    const parts: React.ReactNode[] = [];
    if (w.scope.all_apps) {
      parts.push(<span key="all">{t('alerts:maintenance.scope.allApps')}</span>);
    }
    for (const id of w.scope.app_ids) {
      const name = appNames.get(id);
      parts.push(
        name === undefined ? (
          <span key={`a${String(id)}`}>{String(id)}</span>
        ) : (
          <SafeText key={`a${String(id)}`} value={name} />
        ),
      );
    }
    for (const g of w.scope.app_groups) {
      parts.push(
        <span key={`g${String(g)}`}>
          {t('alerts:maintenance.scope.group')} <SafeText value={g} />
        </span>,
      );
    }
    for (const id of w.scope.team_ids) {
      const name = teamNames.get(id);
      parts.push(
        <span key={`t${id}`}>
          {t('alerts:maintenance.scope.team')}{' '}
          {name === undefined ? id.slice(0, 8) : <SafeText value={name} />}
        </span>,
      );
    }
    const narrow: string[] = [];
    if (w.scope.envs.length > 0) {
      narrow.push(t('alerts:maintenance.scope.envs', { count: w.scope.envs.length }));
    }
    if (w.scope.instance_ids.length > 0) {
      narrow.push(t('alerts:maintenance.scope.instances', { count: w.scope.instance_ids.length }));
    }
    if (w.scope.rule_ids.length > 0) {
      narrow.push(t('alerts:maintenance.scope.rules', { count: w.scope.rule_ids.length }));
    }
    return (
      <span className="maintenance-scope">
        {parts.map((p, i) => (
          <span key={i} className="maintenance-scope__part">
            {p}
          </span>
        ))}
        {narrow.length === 0 ? null : <span className="alerts-muted"> ({narrow.join(', ')})</span>}
      </span>
    );
  };
  const scheduleOf = (w: MaintenanceWindow): string => {
    const s = w.schedule;
    if (s.kind === 'once') {
      return `${when(s.starts_at)} – ${when(s.ends_at)}`;
    }
    const days = WEEKDAYS.filter((d) => s.days.includes(d))
      .map((d) => t(`alerts:maintenance.day.${d}`))
      .join(', ');
    const base = t('alerts:maintenance.schedule.weekly', {
      days,
      time: s.start_time ?? '',
      minutes: s.duration_minutes ?? 0,
      zone: s.time_zone,
    });
    return s.until === null
      ? base
      : `${base} ${t('alerts:maintenance.schedule.until', { date: s.until })}`;
  };
  const statusTime = (w: MaintenanceWindow): string => {
    switch (w.status) {
      case 'active':
        return t('alerts:maintenance.status.endsAt', { time: when(w.current?.end) });
      case 'upcoming':
        return t('alerts:maintenance.status.startsAt', { time: when(w.next?.start) });
      case 'recurring':
        return w.next === null
          ? ''
          : t('alerts:maintenance.status.nextAt', { time: when(w.next.start) });
      default:
        return w.last === null
          ? ''
          : t('alerts:maintenance.status.endedAt', { time: when(w.last.end) });
    }
  };
  const actionsOf = (w: MaintenanceWindow) => {
    const items: RowAction[] = [];
    if (w.status !== 'past') {
      items.push({
        label: t('alerts:maintenance.action.edit'),
        onClick: () => {
          setEditing(w);
        },
        'data-testid': 'maintenance-action-edit',
      });
    }
    if (w.status === 'active') {
      items.push({
        label: t('alerts:maintenance.action.end'),
        onClick: () => {
          end.mutate(w.id);
        },
        'data-testid': 'maintenance-action-end',
      });
    }
    items.push({
      label: t('alerts:maintenance.action.delete'),
      onClick: () => {
        setDeleting(w);
      },
      'data-testid': 'maintenance-action-delete',
    });
    return <RowActions label={t('alerts:maintenance.action.more')} items={items} />;
  };
  const columns: DataTableColumn<MaintenanceWindow>[] = [
    {
      id: 'name',
      header: t('alerts:maintenance.column.name'),
      value: (w) => String(w.name),
      grow: 1,
      minWidth: 180,
      render: (w) => (
        <span className="maintenance-name">
          <SafeText value={w.name} maxLines={1} />
          {w.origin === 'mute' ? (
            <span className="routing-chip">{t('alerts:maintenance.origin.mute')}</span>
          ) : null}
        </span>
      ),
    },
    {
      id: 'scope',
      header: t('alerts:maintenance.column.scope'),
      value: () => null,
      grow: 2,
      minWidth: 220,
      render: scopeOf,
    },
    {
      id: 'schedule',
      header: t('alerts:maintenance.column.schedule'),
      value: (w) => scheduleOf(w),
      grow: 2,
      minWidth: 240,
      maxLines: 2,
    },
    {
      id: 'when',
      header: t('alerts:maintenance.column.when'),
      value: (w) => statusTime(w),
      width: 220,
    },
    {
      id: 'reason',
      header: t('alerts:maintenance.column.reason'),
      value: (w) => (w.reason === null ? null : String(w.reason)),
      grow: 1,
      minWidth: 160,
      defaultHidden: false,
      render: (w) => (w.reason === null ? null : <SafeText value={w.reason} maxLines={1} />),
    },
    ...(canEdit
      ? [
          {
            id: 'actions',
            header: '',
            value: () => null,
            width: 56,
            align: 'end' as const,
            pin: 'end' as const,
            render: actionsOf,
          },
        ]
      : []),
  ];

  const pageState = query.isPending
    ? 'loading'
    : query.isError
      ? 'error'
      : windows.length === 0
        ? 'empty'
        : 'ready';
  return (
    <section
      className="alerts-page"
      aria-labelledby="maintenance-title"
      data-testid="alert-maintenance"
      data-state={pageState}
    >
      <PageHeader
        titleId="maintenance-title"
        title={t('alerts:maintenance.title')}
        description={t('alerts:maintenance.description')}
        actions={
          canEdit ? (
            <button
              type="button"
              className="control-button control-button--primary"
              onClick={() => {
                setEditing('new');
              }}
              data-testid="maintenance-new"
            >
              {t('alerts:maintenance.action.new')}
            </button>
          ) : null
        }
      />
      {pageState === 'loading' ? (
        <LoadingState variant="table" />
      ) : pageState === 'error' ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
          data-testid="maintenance-error"
        />
      ) : pageState === 'empty' ? (
        <EmptyState
          title={t('alerts:maintenance.empty.title')}
          description={t('alerts:maintenance.empty.description')}
          data-testid="maintenance-empty"
        />
      ) : (
        SECTION_KEYS.map((key) =>
          grouped[key].length === 0 && key !== 'active' ? null : (
            <Card
              key={key}
              id={`maintenance-${key}`}
              title={t(`alerts:maintenance.section.${key}`, { count: grouped[key].length })}
              flush
              data-testid={`maintenance-section-${key}`}
            >
              {grouped[key].length === 0 ? (
                <EmptyState compact title={t('alerts:maintenance.section.activeNone')} />
              ) : (
                <DataTable
                  tableId={`maintenance-${key}`}
                  caption={t(`alerts:maintenance.section.${key}`, { count: grouped[key].length })}
                  columns={columns}
                  rows={grouped[key]}
                  rowKey={(w) => w.id}
                  rowAttributes={(w) => ({
                    'data-window-id': w.id,
                    'data-status': w.status,
                    'data-highlighted': w.id === state.window ? 'true' : undefined,
                  })}
                />
              )}
            </Card>
          ),
        )
      )}
      {end.isError ? <ErrorState compact error={errorInfo(end.error)} /> : null}
      {editing === null ? null : (
        <MaintenanceEditor
          window={editing === 'new' ? null : editing}
          apps={(appsQuery.data?.data ?? []).map((a) => ({ value: a.app_id, label: a.name }))}
          teams={(teams.data?.data ?? []).map((team) => ({ value: team.id, label: team.name }))}
          rules={(rulesQuery.data?.data ?? []).map((r) => ({ value: r.rule_id, label: r.name }))}
          seesAll={seesAll}
          timeZone={timeZone}
          now={now}
          onClose={() => {
            setEditing(null);
          }}
        />
      )}
      {deleting === null ? null : (
        <AlertDialog
          open
          title={t('alerts:maintenance.delete.title')}
          onClose={() => {
            setDeleting(null);
          }}
          data-testid="maintenance-delete-modal"
          footer={
            <>
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setDeleting(null);
                }}
              >
                {t('alerts:common.cancel')}
              </button>
              <button
                type="button"
                className="control-button control-button--danger"
                disabled={remove.isPending}
                onClick={() => {
                  remove.mutate(deleting.id);
                }}
                data-testid="maintenance-delete-confirm"
              >
                {t('alerts:maintenance.action.delete')}
              </button>
            </>
          }
        >
          <p className="alerts-dialog__subject">
            <SafeText value={deleting.name} maxLines={2} />
          </p>
          <p>{t('alerts:maintenance.delete.body')}</p>
          {remove.isError ? <ErrorState compact error={errorInfo(remove.error)} /> : null}
        </AlertDialog>
      )}
    </section>
  );
}
