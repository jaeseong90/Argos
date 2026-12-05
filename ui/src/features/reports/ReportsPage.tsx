// SPDX-License-Identifier: Apache-2.0
//
// Reports /reports (docs/15 §9.17, F-S12, ADR-0010 C-275 (6)): the "Reports" tab makes a report now
// (one application or all applications of an environment, daily or weekly, the last complete
// period or the one of a chosen day) and lists the stored reports, newest first, filtered by
// scope and kind and paged by the server's cursor; the "Schedules" tab lists and edits the
// report schedules (SchedulesTab). Every role makes and reads reports; operators and
// administrators edit schedules (docs/16 §7.10). Application names are collected strings:
// SafeText only.
import { useInfiniteQuery, useMutation, useQuery } from '@tanstack/react-query';
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { listApps, type App } from '../../api/apps';
import { errorInfo } from '../../api/errors';
import { queryKeys } from '../../api/queryKeys';
import {
  createReport,
  isPeriodNotComplete,
  isPeriodTooOld,
  listReports,
  reportKeys,
  type ReportFilter,
  type ReportKind,
  type ReportSummary,
} from '../../api/reports';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { Select, type SelectOption } from '../../components/Select';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { useTeamFilter } from '../../state/teamFilter';
import { carriedQuery, ReportsQ } from '../../state/urlState';
import { useUrlState } from '../../state/useUrlState';

import { periodDays } from './model';
import { SchedulesTab } from './SchedulesTab';

import './reports.css';

/** Rows of a list page. */
const PAGE = 50;

/** The scope filter value of every report (0 is "all applications" in the app selects). */
const EVERY = -1;

export function ReportsPage() {
  const { t } = useTranslation(['common', 'reports']);
  const { state, set } = useUrlState(ReportsQ);
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const appRows = useMemo(() => apps.data?.data ?? [], [apps.data]);
  // Reports of all applications are the all-applications scope's (ADR-0010 C-276).
  const allApps = useCan('reports.all-apps');
  const appOptions = useMemo(
    () => scopeOptions(appRows, t('reports:scope.all'), allApps),
    [appRows, t, allApps],
  );
  const envOptions = useMemo(
    () => environmentOptions(appRows, t('reports:scope.everyEnv')),
    [appRows, t],
  );
  return (
    <section className="reports" aria-labelledby="reports-title" data-testid="reports-page">
      <PageHeader
        title={t('reports:list.title')}
        titleId="reports-title"
        description={t('reports:list.subtitle')}
        actions={
          <Segmented
            ariaLabel={t('reports:list.tabs')}
            value={state.tab}
            options={[
              {
                value: 'reports',
                label: t('reports:list.tabReports'),
                'data-testid': 'reports-tab-reports',
              },
              {
                value: 'schedules',
                label: t('reports:list.tabSchedules'),
                'data-testid': 'reports-tab-schedules',
              },
            ]}
            onChange={(tab) => {
              set({ tab });
            }}
            data-testid="reports-tabs"
          />
        }
      />
      {state.tab === 'schedules' ? (
        <SchedulesTab apps={appRows} appOptions={appOptions} envOptions={envOptions} />
      ) : (
        <>
          <CreatePanel appOptions={appOptions} envOptions={envOptions} />
          <ReportList
            apps={appRows}
            filterOptions={[{ value: EVERY, label: t('reports:list.everyReport') }, ...appOptions]}
            app={state.app ?? (state.allApps ? 0 : EVERY)}
            kind={state.rkind}
            onFilter={(app, kind) => {
              set({
                app: app > 0 ? app : undefined,
                allApps: app === 0,
                rkind: kind,
              });
            }}
          />
        </>
      )}
    </section>
  );
}

/**
 * "All applications" (0, unless the user sees only some applications: ADR-0010 C-276) and every
 * application ("name env"), by environment and name.
 */
export function scopeOptions(
  apps: readonly App[],
  allLabel: string,
  withAll = true,
): SelectOption<number>[] {
  const sorted = [...apps].sort(
    (a, b) => a.env.localeCompare(b.env) || a.name.localeCompare(b.name) || a.app_id - b.app_id,
  );
  return [
    ...(withAll ? [{ value: 0, label: allLabel, search: allLabel.toLowerCase() }] : []),
    ...sorted.map((app) => ({
      value: app.app_id,
      label: (
        <span>
          <SafeText value={app.name} />{' '}
          <span className="report-muted">
            <SafeText value={app.env} />
          </span>
        </span>
      ),
      search: `${app.name}\u0000${app.env}`.toLowerCase(),
    })),
  ];
}

/** "Every environment" ('') and the environments of the applications. */
export function environmentOptions(
  apps: readonly App[],
  everyLabel: string,
): SelectOption<string>[] {
  const envs = [...new Set(apps.map((app) => String(app.env)))].sort((a, b) => a.localeCompare(b));
  return [
    { value: '', label: everyLabel },
    ...envs.map((env) => ({ value: env, label: <SafeText value={env} /> })),
  ];
}

function CreatePanel({
  appOptions,
  envOptions,
}: {
  readonly appOptions: readonly SelectOption<number>[];
  readonly envOptions: readonly SelectOption<string>[];
}) {
  const { t } = useTranslation(['common', 'reports']);
  const navigate = useNavigate();
  const { state } = useUrlState(ReportsQ);
  const carried = carriedQuery(state);
  const ids = useId();
  const [chosenApp, setAppId] = useState(0);
  // Without the "all applications" option (a listed user) the first application is the default.
  const appId = appOptions.some((o) => o.value === chosenApp)
    ? chosenApp
    : (appOptions[0]?.value ?? chosenApp);
  const [env, setEnv] = useState('');
  const [kind, setKind] = useState<ReportKind>('daily');
  const [day, setDay] = useState('');
  const create = useMutation({
    mutationFn: () =>
      createReport({
        appId: appId === 0 ? null : appId,
        env: appId === 0 && env !== '' ? env : null,
        kind,
        day: day === '' ? null : day,
      }),
    onSuccess: (report) => {
      void navigate(
        `/reports/${encodeURIComponent(report.summary.report_id)}${carried === '' ? '' : `?${carried}`}`,
      );
    },
  });
  const error = create.isError
    ? isPeriodNotComplete(create.error)
      ? t('reports:create.errors.notComplete')
      : isPeriodTooOld(create.error)
        ? t('reports:create.errors.tooOld')
        : errorInfo(create.error).status === 429
          ? t('reports:create.errors.rateLimited')
          : t('reports:create.errors.failed')
    : null;
  return (
    <Card
      title={t('reports:create.title')}
      description={t('reports:create.hint')}
      data-testid="report-create"
    >
      <form
        className="report-form"
        onSubmit={(event) => {
          event.preventDefault();
          create.mutate();
        }}
      >
        <div className="report-field">
          <span className="report-field__label">{t('reports:create.scope')}</span>
          <Select
            ariaLabel={t('reports:create.scope')}
            value={appId}
            options={appOptions}
            searchable
            width="lg"
            onChange={(value) => {
              setAppId(value);
            }}
            data-testid="report-create-scope"
          />
        </div>
        {appId === 0 ? (
          <div className="report-field">
            <span className="report-field__label">{t('reports:create.env')}</span>
            <Select
              ariaLabel={t('reports:create.env')}
              value={env}
              options={envOptions}
              width="md"
              onChange={(value) => {
                setEnv(value);
              }}
              data-testid="report-create-env"
            />
          </div>
        ) : null}
        <div className="report-field">
          <span className="report-field__label">{t('reports:create.kind')}</span>
          <Segmented
            ariaLabel={t('reports:create.kind')}
            value={kind}
            options={[
              { value: 'daily', label: t('reports:kind.daily') },
              { value: 'weekly', label: t('reports:kind.weekly') },
            ]}
            onChange={(value) => {
              setKind(value);
            }}
            data-testid="report-create-kind"
          />
        </div>
        <label className="report-field" htmlFor={`${ids}-day`}>
          <span className="report-field__label">
            {kind === 'weekly' ? t('reports:create.dayWeekly') : t('reports:create.day')}
          </span>
          <input
            id={`${ids}-day`}
            type="date"
            className="report-input"
            value={day}
            data-testid="report-create-day"
            onChange={(event) => {
              setDay(event.target.value);
            }}
          />
        </label>
        <button
          type="submit"
          className="control-button control-button--primary"
          disabled={create.isPending}
          data-testid="report-create-submit"
        >
          {create.isPending ? t('reports:create.busy') : t('reports:create.submit')}
        </button>
      </form>
      <p className="report-muted">
        {day === '' ? t('reports:create.lastComplete') : t('reports:create.chosenDay')}
      </p>
      {error === null ? null : (
        <Notice tone="error" live="assertive" data-testid="report-create-error">
          {error}
        </Notice>
      )}
    </Card>
  );
}

function ReportList({
  apps,
  filterOptions,
  app,
  kind,
  onFilter,
}: {
  readonly apps: readonly App[];
  readonly filterOptions: readonly SelectOption<number>[];
  readonly app: number;
  readonly kind: 'all' | ReportKind;
  readonly onFilter: (app: number, kind: 'all' | ReportKind) => void;
}) {
  const { t } = useTranslation(['common', 'reports']);
  const format = useFormat();
  const { state } = useUrlState(ReportsQ);
  const carried = carriedQuery(state);
  // The viewer's team filter narrows the list of every application (ADR-0010 C-284 (3)).
  const teamFilter = useTeamFilter();
  const filter: ReportFilter = {
    app: app > 0 ? app : undefined,
    allApps: app === 0,
    kind: kind === 'all' ? undefined : kind,
    team: app === EVERY ? teamFilter.param : undefined,
  };
  const list = useInfiniteQuery({
    queryKey: reportKeys.list(filter),
    queryFn: ({ pageParam, signal }) => listReports(filter, pageParam, PAGE, signal),
    enabled: teamFilter.ready,
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.meta.next_cursor ?? null,
  });
  const rows = useMemo(() => list.data?.pages.flatMap((p) => p.data) ?? [], [list.data]);
  const appById = useMemo(() => new Map(apps.map((a) => [a.app_id, a])), [apps]);
  const href = (row: ReportSummary): string =>
    `/reports/${encodeURIComponent(row.report_id)}${carried === '' ? '' : `?${carried}`}`;

  const columns: DataTableColumn<ReportSummary>[] = [
    {
      id: 'period',
      header: t('reports:list.columns.period'),
      value: (row) => Date.parse(row.period_from),
      sortable: true,
      width: 220,
      render: (row) => (
        <Link to={href(row)} data-testid="report-list-link">
          {periodDays(row)}
        </Link>
      ),
    },
    {
      id: 'kind',
      header: t('reports:list.columns.kind'),
      value: (row) => row.kind,
      sortable: true,
      width: 100,
      render: (row) => t(`reports:kind.${row.kind}`),
    },
    {
      id: 'scope',
      header: t('reports:list.columns.scope'),
      value: (row) => row.app_id ?? 0,
      width: 220,
      render: (row) =>
        row.app_id === null ? (
          <span>
            {t('reports:scope.all')}
            {row.env === null ? null : (
              <span className="report-muted">
                {' '}
                <SafeText value={row.env} />
              </span>
            )}
          </span>
        ) : (
          <span>
            <SafeText value={row.app_name ?? appById.get(row.app_id)?.name ?? null} />{' '}
            <span className="report-muted">
              <SafeText value={row.env ?? null} />
            </span>
          </span>
        ),
    },
    {
      id: 'source',
      header: t('reports:list.columns.source'),
      value: (row) => (row.schedule_id === null ? 0 : 1),
      width: 200,
      render: (row) =>
        row.schedule_name === null ? (
          row.created_by_name === null ? (
            <span className="report-muted">{t('reports:list.scheduled')}</span>
          ) : (
            <span>
              {t('reports:list.onDemand')}{' '}
              <span className="report-muted">
                <SafeText value={row.created_by_name} />
              </span>
            </span>
          )
        ) : (
          <span>
            {t('reports:list.scheduled')}{' '}
            <span className="report-muted">
              <SafeText value={row.schedule_name} />
            </span>
          </span>
        ),
    },
    {
      id: 'created_at',
      header: t('reports:list.columns.created'),
      value: (row) => Date.parse(row.created_at),
      sortable: true,
      width: 170,
      // Local times: the header names the zone (audit X-06).
      timeZone: true,
      render: (row) => (
        <time dateTime={row.created_at}>{format.dateTime(Date.parse(row.created_at))}</time>
      ),
    },
  ];

  return (
    <Card
      title={t('reports:list.reports')}
      actions={
        <span className="report-toolbar">
          <Select
            ariaLabel={t('reports:list.filterScope')}
            value={app}
            options={filterOptions}
            searchable
            width="lg"
            onChange={(value) => {
              onFilter(value, kind);
            }}
            data-testid="report-filter-scope"
          />
          <Segmented
            ariaLabel={t('reports:list.filterKind')}
            value={kind}
            options={[
              { value: 'all', label: t('reports:list.allKinds') },
              { value: 'daily', label: t('reports:kind.daily') },
              { value: 'weekly', label: t('reports:kind.weekly') },
            ]}
            onChange={(value) => {
              onFilter(app, value);
            }}
            data-testid="report-filter-kind"
          />
        </span>
      }
      flush={rows.length > 0}
      data-testid="report-list"
    >
      {list.isPending ? (
        <LoadingState variant="table" rows={5} slowHint="wait" />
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
          title={t('reports:list.empty.title')}
          description={t('reports:list.empty.description')}
          data-testid="report-list-empty"
        />
      ) : (
        <>
          <DataTable
            tableId="reports"
            caption={t('reports:list.reports')}
            columns={columns}
            rows={rows}
            rowKey={(row) => row.report_id}
            dataComplete={!list.hasNextPage}
            maxHeight={560}
          />
          {list.hasNextPage ? (
            <div className="report-more">
              <button
                type="button"
                className="control-button"
                disabled={list.isFetchingNextPage}
                data-testid="report-list-more"
                onClick={() => {
                  void list.fetchNextPage();
                }}
              >
                {t('reports:list.more')}
              </button>
            </div>
          ) : null}
        </>
      )}
      {list.isFetchNextPageError ? (
        <Notice tone="error">{t('reports:list.moreFailed')}</Notice>
      ) : null}
    </Card>
  );
}
