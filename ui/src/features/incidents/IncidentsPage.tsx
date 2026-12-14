// SPDX-License-Identifier: Apache-2.0
//
// Incidents /incidents (docs/15 §9.20, ADR-0010 C-285 (8)): the header counts incidents per
// severity of the last 30 and 90 days and the mean time to resolve; the list shows the incidents
// the viewer may see (open, resolved or all, one severity), newest start first, paged by the
// server's cursor, narrowed by the team filter of the top bar (C-284 (3)). Operators declare an
// incident here. Titles and names are text only (SafeText), never HTML.
import { useInfiniteQuery, useQuery } from '@tanstack/react-query';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  getIncidentStats,
  incidentKeys,
  INCIDENT_SEVERITIES,
  listIncidents,
  type IncidentFilter,
  type IncidentSeverity,
  type IncidentStats,
  type IncidentSummary,
} from '../../api/incidents';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { Select } from '../../components/Select';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { useTeamFilter } from '../../state/teamFilter';

import { SeverityBadge, StatusBadge } from './badges';
import { DeclareIncidentButton } from './DeclareIncidentButton';
import { incidentDurationMs, useNow } from './model';

import './incidents.css';

/** Rows of a list page. */
const PAGE = 50;

type StatusFilter = 'open' | 'resolved' | 'all';

export function IncidentsPage() {
  const { t } = useTranslation(['common', 'incidents']);
  const teamFilter = useTeamFilter();
  const [status, setStatus] = useState<StatusFilter>('open');
  const [severity, setSeverity] = useState<IncidentSeverity | 'all'>('all');
  const canDeclare = useCan('incidents.manage');
  const stats = useQuery({
    queryKey: incidentKeys.stats(teamFilter.param),
    queryFn: ({ signal }) => getIncidentStats(teamFilter.param, signal),
    enabled: teamFilter.ready,
    staleTime: 30_000,
  });
  return (
    <section className="incidents" aria-labelledby="incidents-title" data-testid="incidents-page">
      <PageHeader
        title={t('incidents:list.title')}
        titleId="incidents-title"
        description={t('incidents:list.subtitle')}
        actions={canDeclare ? <DeclareIncidentButton primary /> : null}
      />
      <StatsStrip stats={stats.data ?? null} />
      <IncidentList
        filter={{
          status: status === 'all' ? undefined : status,
          severity: severity === 'all' ? undefined : severity,
          team: teamFilter.param,
        }}
        ready={teamFilter.ready}
        toolbar={
          <span className="incidents-toolbar">
            <Segmented
              ariaLabel={t('incidents:list.filterStatus')}
              value={status}
              options={[
                {
                  value: 'open',
                  label: t('incidents:list.status.open'),
                  'data-testid': 'incidents-filter-open',
                },
                {
                  value: 'resolved',
                  label: t('incidents:list.status.resolved'),
                  'data-testid': 'incidents-filter-resolved',
                },
                {
                  value: 'all',
                  label: t('incidents:list.status.all'),
                  'data-testid': 'incidents-filter-all',
                },
              ]}
              onChange={setStatus}
              data-testid="incidents-filter-status"
            />
            <Select
              ariaLabel={t('incidents:list.filterSeverity')}
              value={severity}
              options={[
                { value: 'all' as const, label: t('incidents:list.allSeverities') },
                ...INCIDENT_SEVERITIES.map((s) => ({
                  value: s,
                  label: t('incidents:list.severityOption', {
                    severity: s,
                    meaning: t(`incidents:severity.meaning.${s}`),
                  }),
                })),
              ]}
              width="md"
              onChange={setSeverity}
              data-testid="incidents-filter-severity"
            />
          </span>
        }
      />
    </section>
  );
}

/** The header numbers: per severity 30 / 90 days, the mean time to resolve, open now. */
function StatsStrip({ stats }: { readonly stats: IncidentStats | null }) {
  const { t } = useTranslation(['common', 'incidents']);
  const format = useFormat();
  const mttr = (seconds: number | null | undefined): string =>
    seconds === null || seconds === undefined
      ? t('incidents:stats.none')
      : format.duration(seconds * 1000);
  const count = (value: number | undefined): string =>
    value === undefined ? t('incidents:stats.none') : format.number(value);
  return (
    <Card compact data-testid="incidents-stats" aria-label={t('incidents:stats.title')}>
      <dl className="incidents-stats">
        {INCIDENT_SEVERITIES.map((s) => {
          const row = stats?.severities.find((c) => c.severity === s);
          return (
            <div key={s} className="incidents-stats__item" data-testid={`incidents-stats-${s}`}>
              <dt>
                <SeverityBadge severity={s} withMeaning />
              </dt>
              <dd>
                <span className="incidents-stats__value">{count(row?.last_30d)}</span>
                <span className="incidents-muted">
                  {t('incidents:stats.window', { d90: count(row?.last_90d) })}
                </span>
              </dd>
            </div>
          );
        })}
        <div className="incidents-stats__item" data-testid="incidents-stats-mttr">
          <dt>{t('incidents:stats.mttr')}</dt>
          <dd>
            <span className="incidents-stats__value">{mttr(stats?.mttr_30d_s)}</span>
            <span className="incidents-muted">
              {t('incidents:stats.window', { d90: mttr(stats?.mttr_90d_s) })}
            </span>
          </dd>
        </div>
        <div className="incidents-stats__item" data-testid="incidents-stats-open">
          <dt>{t('incidents:stats.openNow')}</dt>
          <dd>
            <span className="incidents-stats__value">
              {stats === null
                ? t('incidents:stats.none')
                : format.number(stats.active + stats.stable)}
            </span>
            <span className="incidents-muted">
              {t('incidents:stats.openDetail', {
                active: stats?.active ?? 0,
                stable: stats?.stable ?? 0,
              })}
            </span>
          </dd>
        </div>
      </dl>
    </Card>
  );
}

function IncidentList({
  filter,
  ready,
  toolbar,
}: {
  readonly filter: IncidentFilter;
  readonly ready: boolean;
  readonly toolbar: ReactNode;
}) {
  const { t } = useTranslation(['common', 'incidents']);
  const format = useFormat();
  const list = useInfiniteQuery({
    queryKey: incidentKeys.list(filter),
    queryFn: ({ pageParam, signal }) => listIncidents(filter, pageParam, PAGE, signal),
    enabled: ready,
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.meta.next_cursor ?? null,
  });
  const rows = useMemo(() => list.data?.pages.flatMap((p) => p.data) ?? [], [list.data]);
  const now = useNow();
  const columns: DataTableColumn<IncidentSummary>[] = [
    {
      id: 'incident',
      header: t('incidents:list.columns.incident'),
      value: (row) => row.number,
      sortable: true,
      width: 360,
      render: (row) => (
        <span className="incidents-title-cell">
          <Link
            to={`/incidents/${encodeURIComponent(row.incident_id)}`}
            data-testid="incident-list-link"
          >
            {row.name}
          </Link>{' '}
          <SafeText value={row.title} />
        </span>
      ),
    },
    {
      id: 'severity',
      header: t('incidents:list.columns.severity'),
      value: (row) => row.severity,
      sortable: true,
      width: 110,
      render: (row) => <SeverityBadge severity={row.severity} />,
    },
    {
      id: 'status',
      header: t('incidents:list.columns.status'),
      value: (row) => row.status,
      sortable: true,
      width: 110,
      render: (row) => <StatusBadge status={row.status} />,
    },
    {
      id: 'commander',
      header: t('incidents:list.columns.commander'),
      value: (row) => row.commander_name ?? '',
      width: 150,
      render: (row) =>
        row.commander_name === null ? (
          <span className="incidents-muted">{t('incidents:detail.unassigned')}</span>
        ) : (
          <SafeText value={row.commander_name} />
        ),
    },
    {
      id: 'apps',
      header: t('incidents:list.columns.apps'),
      value: (row) => row.apps.length + row.restricted_apps,
      width: 220,
      render: (row) => (
        <AppNames
          apps={row.apps}
          restricted={row.restricted_apps}
          infra={row.source !== 'manual'}
        />
      ),
    },
    {
      id: 'started',
      header: t('incidents:list.columns.started'),
      value: (row) => Date.parse(row.started_at),
      sortable: true,
      width: 170,
      timeZone: true,
      render: (row) => (
        <time dateTime={row.started_at}>{format.dateTime(Date.parse(row.started_at))}</time>
      ),
    },
    {
      id: 'duration',
      header: t('incidents:list.columns.duration'),
      value: (row) => incidentDurationMs(row.started_at, row.resolved_at, now),
      sortable: true,
      width: 110,
      render: (row) => format.duration(incidentDurationMs(row.started_at, row.resolved_at, now)),
    },
    {
      id: 'alerts',
      header: t('incidents:list.columns.alerts'),
      value: (row) => row.alert_count,
      sortable: true,
      width: 80,
      render: (row) => format.number(row.alert_count),
    },
  ];
  const error = list.isError ? errorInfo(list.error) : null;
  return (
    <Card
      title={t('incidents:list.caption')}
      actions={toolbar}
      flush={rows.length > 0}
      data-testid="incident-list"
    >
      <DataTable
        tableId="incidents"
        caption={t('incidents:list.caption')}
        columns={columns}
        rows={rows}
        rowKey={(row) => row.incident_id}
        loading={list.isPending && ready}
        error={error}
        onRetry={() => {
          void list.refetch();
        }}
        empty={{
          title:
            filter.status === 'open' ? t('incidents:list.emptyOpen') : t('incidents:list.empty'),
          compact: true,
        }}
      />
      {list.hasNextPage ? (
        <div className="incidents-more">
          <button
            type="button"
            className="control-button"
            disabled={list.isFetchingNextPage}
            onClick={() => {
              void list.fetchNextPage();
            }}
            data-testid="incidents-more"
          >
            {t('incidents:list.more')}
          </button>
        </div>
      ) : null}
    </Card>
  );
}

/** The visible application names and the count of restricted ones (never named). */
export function AppNames({
  apps,
  restricted,
  infra = false,
}: {
  readonly apps: readonly { readonly app_id: number; readonly name: string }[];
  readonly restricted: number;
  /**
   * An incident an alert opened: with no application it is about infrastructure (a host, Kafka,
   * a network device or a database: the incident page names them), not "all of Argos".
   */
  readonly infra?: boolean;
}) {
  const { t } = useTranslation(['common', 'incidents']);
  if (apps.length === 0 && restricted === 0) {
    return infra ? (
      <span className="incidents-muted" data-testid="incident-infra">
        {t('incidents:list.noAppsInfra')}
      </span>
    ) : (
      <span className="incidents-muted">{t('incidents:list.noApps')}</span>
    );
  }
  return (
    <span className="incidents-apps">
      {apps.map((app, i) => (
        <span key={app.app_id}>
          {i > 0 ? ', ' : null}
          <SafeText value={app.name} />
        </span>
      ))}
      {restricted > 0 ? (
        <span className="incidents-muted">
          {apps.length > 0 ? ' ' : null}
          {t('incidents:list.restricted', { count: restricted })}
        </span>
      ) : null}
    </span>
  );
}
