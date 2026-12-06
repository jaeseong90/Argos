// SPDX-License-Identifier: Apache-2.0
//
// SLOs /slos (docs/15 §9.19, ADR-0010 C-285 (9)): every SLO the viewer may see, worst status first,
// with its status, SLI against the target, the error budget left (negative when overspent), the
// one-hour burn rate and the owner team; filtered by application (URL `app`), status (URL `state`)
// and the shell's team filter (ADR-0010 C-284 (3): SLOs owned by the team or of its applications).
// Operators create SLOs here. The values are computed every minute by the server; the list
// refetches every minute. Application and service names are collected strings: SafeText only.
import { useQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { listApps } from '../../api/apps';
import { errorInfo } from '../../api/errors';
import { queryKeys } from '../../api/queryKeys';
import { SLO_STATES, useSlos, type Slo, type SloState } from '../../api/slos';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { Select, type SelectOption } from '../../components/Select';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { useTeamFilter } from '../../state/teamFilter';
import { SlosQ } from '../../state/urlState';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';

import { burnLevel, formatBudget, formatBurn, formatSli, formatTarget, stateRank } from './model';
import { SloFormDialog } from './SloFormDialog';
import { SloStateBadge } from './SloStateBadge';

import './slos.css';

/** The application filter value of every application. */
const EVERY = 0;

export function SlosPage() {
  const { t } = useTranslation(['common', 'slos']);
  const format = useFormat();
  const navigate = useNavigate();
  const { state, set } = useUrlState(SlosQ);
  const canEdit = useCan('slos.edit');
  const [creating, setCreating] = useState(false);
  const teamFilter = useTeamFilter();
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const appFilter = state.app ?? EVERY;
  const stateFilter = state.state === 'all' ? undefined : state.state;
  const list = useSlos(
    {
      app: appFilter === EVERY ? undefined : appFilter,
      // The team filter narrows the list of every application, not one chosen application.
      team: appFilter === EVERY ? teamFilter.param : undefined,
      state: stateFilter,
    },
    teamFilter.ready,
  );
  const rows = useMemo(() => list.data?.data ?? [], [list.data]);
  const appOptions: SelectOption<number>[] = useMemo(
    () => [
      { value: EVERY, label: t('slos:list.allApps') },
      ...[...(apps.data?.data ?? [])]
        .sort((a, b) => a.name.localeCompare(b.name) || a.env.localeCompare(b.env))
        .map((app) => ({
          value: app.app_id,
          label: (
            <span>
              <SafeText value={app.name} peek={false} />{' '}
              <span className="slo-muted">
                <SafeText value={app.env} peek={false} />
              </span>
            </span>
          ),
          search: `${app.name} ${app.env}`.toLowerCase(),
        })),
    ],
    [apps.data, t],
  );
  const href = (slo: Slo): string => `/slos/${String(slo.id)}`;

  const columns: DataTableColumn<Slo>[] = [
    {
      id: 'name',
      header: t('slos:list.columns.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 2,
      render: (row) => (
        <Link to={href(row)} data-testid="slo-list-link">
          <SafeText value={row.name} />
        </Link>
      ),
    },
    {
      id: 'scope',
      header: t('slos:list.columns.scope'),
      value: (row) => `${row.app_name} ${row.service_name ?? ''}`,
      sortable: true,
      grow: 2,
      render: (row) => (
        <span className="slo-scope">
          <SafeText value={row.app_name} />
          <span className="slo-muted">
            {' · '}
            {row.service_name === null ? (
              t('slos:scope.allServices')
            ) : (
              <SafeText value={row.service_name} />
            )}
          </span>
        </span>
      ),
    },
    {
      id: 'status',
      header: t('slos:list.columns.status'),
      value: (row) => stateRank(row.status.state),
      sortable: true,
      width: 140,
      render: (row) => <SloStateBadge state={row.status.state} />,
    },
    {
      id: 'sli',
      header: t('slos:list.columns.sli'),
      value: (row) => row.status.sli ?? null,
      sortable: true,
      align: 'end',
      width: 96,
      render: (row) => formatSli(row.status.sli, format.locale) ?? <Missing />,
    },
    {
      id: 'target',
      header: t('slos:list.columns.target'),
      value: (row) => row.target_percent,
      sortable: true,
      align: 'end',
      width: 88,
      render: (row) => formatTarget(row.target_percent, format.locale),
    },
    {
      id: 'budget',
      header: t('slos:list.columns.budget'),
      value: (row) => row.status.budget_remaining ?? null,
      sortable: true,
      align: 'end',
      width: 112,
      render: (row) => {
        const text = formatBudget(row.status.budget_remaining, format.locale);
        return text === null ? (
          <Missing />
        ) : (
          <span
            className={
              (row.status.budget_remaining ?? 0) <= 0 ? 'slo-value slo-value--bad' : 'slo-value'
            }
            data-testid="slo-list-budget"
          >
            {text}
          </span>
        );
      },
    },
    {
      id: 'burn1h',
      header: t('slos:list.columns.burn1h'),
      value: (row) => row.status.burn_rates['1h'] ?? null,
      sortable: true,
      align: 'end',
      width: 120,
      render: (row) => {
        const rate = row.status.burn_rates['1h'] ?? null;
        const text = formatBurn(rate, format.locale);
        return text === null ? (
          <Missing />
        ) : (
          <span className={`slo-burn slo-burn--${burnLevel(rate) ?? 'ok'}`}>{text}</span>
        );
      },
    },
    {
      id: 'window',
      header: t('slos:list.columns.window'),
      value: (row) => row.window_days,
      sortable: true,
      width: 88,
      render: (row) => t('slos:window', { days: row.window_days }),
    },
    {
      id: 'team',
      header: t('slos:list.columns.team'),
      value: (row) => row.team_name ?? null,
      sortable: true,
      width: 140,
      render: (row) => (row.team_name === null ? <Missing /> : <SafeText value={row.team_name} />),
    },
  ];

  const filtered =
    appFilter !== EVERY || stateFilter !== undefined || teamFilter.param !== undefined;
  return (
    <section className="slos" aria-labelledby="slos-title" data-testid="slos-page">
      <PageHeader
        title={t('slos:list.title')}
        titleId="slos-title"
        description={t('slos:list.subtitle')}
        actions={
          canEdit ? (
            <button
              type="button"
              className="control-button control-button--primary"
              onClick={() => {
                setCreating(true);
              }}
              data-testid="slo-new"
            >
              {t('slos:list.new')}
            </button>
          ) : null
        }
      />
      <Card
        title={t('slos:list.caption')}
        actions={
          <span className="slo-toolbar">
            <Select
              ariaLabel={t('slos:list.filterApp')}
              value={appFilter}
              options={appOptions}
              searchable
              width="lg"
              onChange={(app) => {
                set({ app: app === EVERY ? undefined : app });
              }}
              data-testid="slo-filter-app"
            />
            <Segmented<'all' | SloState>
              ariaLabel={t('slos:list.filterState')}
              value={state.state}
              options={[
                { value: 'all', label: t('slos:list.allStates') },
                ...SLO_STATES.map((s) => ({ value: s, label: t(`slos:state.${s}`) })),
              ]}
              onChange={(value) => {
                set({ state: value });
              }}
              data-testid="slo-filter-state"
            />
          </span>
        }
        flush={rows.length > 0}
        data-testid="slo-list"
      >
        {list.isPending ? (
          <LoadingState variant="table" rows={5} />
        ) : list.isError ? (
          <ErrorState
            error={errorInfo(list.error)}
            onRetry={() => {
              void list.refetch();
            }}
          />
        ) : rows.length === 0 ? (
          <EmptyState
            compact
            title={filtered ? t('slos:list.emptyFiltered.title') : t('slos:list.empty.title')}
            description={
              filtered ? t('slos:list.emptyFiltered.description') : t('slos:list.empty.description')
            }
            data-testid="slo-list-empty"
          />
        ) : (
          <DataTable
            tableId="slos"
            caption={t('slos:list.caption')}
            columns={columns}
            rows={rows}
            rowKey={(row) => String(row.id)}
            dataComplete
            truncated={list.data.meta.truncated === true}
            onRowOpen={(row) => {
              void navigate(href(row));
            }}
          />
        )}
      </Card>
      {creating ? (
        <SloFormDialog
          slo={null}
          defaultAppId={appFilter === EVERY ? null : appFilter}
          onClose={() => {
            setCreating(false);
          }}
          onSaved={(saved) => {
            setCreating(false);
            void navigate(`/slos/${String(saved.id)}`);
          }}
        />
      ) : null}
    </section>
  );
}

/** The missing-value dash with the "No data" tooltip (T-UI-007). */
export function Missing() {
  const { t } = useTranslation(['common']);
  return (
    <span className="slo-muted" title={t('component.missing.noData')}>
      {MISSING_DASH}
    </span>
  );
}
