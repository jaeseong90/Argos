// SPDX-License-Identifier: Apache-2.0
//
// One SLO /slos/:sloId (docs/15 §9.19, ADR-0010 C-285 (9)): status, SLI against the target, the
// error budget left, the one-hour burn rate and the requests of the window as tiles; the
// definition (SLI, scope, window, the Apdex T in force for a latency SLI, the budget as minutes of
// total failure, the highest possible burn rate); the hourly SLI with the target line and the
// budget burn-down over the window with the application's deploy markers (the shared time-series
// chart); the burn rates of 5 min to 24 h against the fast (14.4) and slow (6) alert thresholds;
// the alert rules that watch the SLO. Operators edit and delete the SLO and create the two
// burn-rate alert rules. Collected strings (application, service, deploy titles) go through
// SafeText or the chart's text rendering.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  createSloAlertRules,
  deleteSlo,
  getSlo,
  getSloSeries,
  listSloDeploys,
  sloKeys,
  type SloAlertRule,
  type SloDetail,
  type SloRuleCreation,
} from '../../api/slos';
import { TimeSeriesChart } from '../../charts/TimeSeriesChart';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { AlertDialog } from '../alerts/common/AlertDialog';

import {
  budgetMinutes,
  burnLevel,
  burnRates,
  chartData,
  deployMarkers,
  formatBudget,
  formatBurn,
  formatSli,
  formatTarget,
} from './model';
import { SloFormDialog } from './SloFormDialog';
import { Missing } from './SlosPage';
import { SloStateBadge } from './SloStateBadge';

import './slos.css';

/** The SLO id of the route, or null when it is not a positive decimal. */
export function routeSloId(text: string | undefined): number | null {
  if (text === undefined || !/^[1-9][0-9]{0,15}$/.test(text)) {
    return null;
  }
  return Number(text);
}

export function SloPage() {
  const { t } = useTranslation(['common', 'slos']);
  const params = useParams();
  const id = routeSloId(params.sloId);
  const detail = useQuery({
    queryKey: sloKeys.detail(id ?? 0),
    queryFn: ({ signal }) => getSlo(id ?? 0, signal),
    enabled: id !== null,
    refetchInterval: 60_000,
  });
  if (id === null || (detail.isError && isApiError(detail.error) && detail.error.status === 404)) {
    return (
      <section className="slos" data-testid="slo-page">
        <EmptyState title={t('slos:detail.notFound')} actions={[]} data-testid="slo-not-found" />
        <p>
          <Link to="/slos">{t('slos:detail.back')}</Link>
        </p>
      </section>
    );
  }
  if (detail.isPending) {
    return <LoadingState variant="block" />;
  }
  if (detail.isError) {
    return (
      <ErrorState
        error={errorInfo(detail.error)}
        onRetry={() => {
          void detail.refetch();
        }}
      />
    );
  }
  return <SloView detail={detail.data} />;
}

function SloView({ detail }: { readonly detail: SloDetail }) {
  const { t } = useTranslation(['common', 'slos']);
  const format = useFormat();
  const navigate = useNavigate();
  const client = useQueryClient();
  const canEdit = useCan('slos.edit');
  const slo = detail.slo;
  const status = slo.status;
  const [editing, setEditing] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [created, setCreated] = useState<SloRuleCreation | null>(null);

  const series = useQuery({
    queryKey: sloKeys.series(slo.id),
    queryFn: ({ signal }) => getSloSeries(slo.id, signal),
    refetchInterval: 300_000,
  });
  const deploys = useQuery({
    queryKey: ['slos', 'deploys', slo.app_id, status.window_from],
    queryFn: ({ signal }) =>
      listSloDeploys(slo.app_id, status.window_from, status.window_to, signal),
    staleTime: 300_000,
  });
  const chart = useMemo(
    () => (series.data === undefined ? null : chartData(series.data, slo.target_percent)),
    [series.data, slo.target_percent],
  );
  const markers = useMemo(() => deployMarkers(deploys.data?.data ?? []), [deploys.data]);
  const range = useMemo(
    () => ({ from: Date.parse(status.window_from), to: Date.parse(status.window_to) }),
    [status.window_from, status.window_to],
  );

  const makeRules = useMutation({
    mutationFn: () => createSloAlertRules(slo.id),
    onSuccess: (result) => {
      setCreated(result);
      void client.invalidateQueries({ queryKey: sloKeys.detail(slo.id) });
    },
  });
  const remove = useMutation({
    mutationFn: () => deleteSlo(slo.id),
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: sloKeys.all() });
      void navigate('/slos');
    },
  });

  const scope =
    slo.service_name === null ? (
      <>
        <SafeText value={slo.app_name} peek={false} /> · {t('slos:scope.allServices')}
      </>
    ) : (
      <>
        <SafeText value={slo.app_name} peek={false} /> ·{' '}
        <SafeText value={slo.service_name} peek={false} />
      </>
    );
  const sliLabel =
    slo.sli_type === 'latency'
      ? `${t('slos:sli.latency')} (${t(`slos:sli.${slo.latency_threshold ?? 'apdex_t'}`)})`
      : t('slos:sli.availability');

  const ruleColumns: DataTableColumn<SloAlertRule>[] = [
    {
      id: 'name',
      header: t('slos:detail.rules.name'),
      value: (row) => row.name,
      grow: 2,
      render: (row) => (
        <Link to={`/alerts/rules/${encodeURIComponent(row.id)}`} data-testid="slo-rule-link">
          <SafeText value={row.name} />
        </Link>
      ),
    },
    {
      id: 'metric',
      header: t('slos:detail.rules.metric'),
      value: (row) => row.metric,
      width: 120,
      render: (row) => t(`slos:detail.rules.metrics.${row.metric}`),
    },
    {
      id: 'window',
      header: t('slos:detail.rules.window'),
      value: (row) => row.window,
      width: 80,
    },
    {
      id: 'threshold',
      header: t('slos:detail.rules.threshold'),
      value: (row) => row.critical ?? row.warn ?? null,
      width: 160,
      render: (row) => (
        <span>
          {row.critical !== null ? (
            <span className="slo-burn slo-burn--fast">
              {row.operator} {ruleThreshold(row.metric, row.critical, format.locale)}
            </span>
          ) : null}
          {row.warn !== null ? (
            <span className="slo-burn slo-burn--slow">
              {' '}
              {row.operator} {ruleThreshold(row.metric, row.warn, format.locale)}
            </span>
          ) : null}
        </span>
      ),
    },
    {
      id: 'enabled',
      header: t('slos:detail.rules.enabled'),
      value: (row) => (row.enabled ? 1 : 0),
      width: 96,
      render: (row) =>
        row.enabled ? t('slos:detail.rules.enabled') : t('slos:detail.rules.disabled'),
    },
  ];

  return (
    <section className="slos slo-detail" aria-labelledby="slo-title" data-testid="slo-page">
      <PageHeader
        title={<SafeText value={slo.name} peek={false} />}
        titleId="slo-title"
        meta={<SloStateBadge state={status.state} data-testid="slo-detail-state" />}
        description={
          <span>
            <Link to="/slos">{t('slos:detail.back')}</Link> · {scope}
          </span>
        }
        actions={
          canEdit ? (
            <span className="slo-toolbar">
              <button
                type="button"
                className="control-button"
                disabled={makeRules.isPending}
                onClick={() => {
                  makeRules.mutate();
                }}
                data-testid="slo-create-alerts"
              >
                {makeRules.isPending
                  ? t('slos:detail.creatingAlerts')
                  : t('slos:detail.createAlerts')}
              </button>
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setEditing(true);
                }}
                data-testid="slo-edit"
              >
                {t('slos:detail.edit')}
              </button>
              <button
                type="button"
                className="control-button control-button--danger"
                onClick={() => {
                  setDeleting(true);
                }}
                data-testid="slo-delete"
              >
                {t('slos:detail.delete')}
              </button>
            </span>
          ) : null
        }
      />
      {created !== null ? (
        <Notice
          tone={created.created.length > 0 ? 'success' : 'info'}
          onDismiss={() => {
            setCreated(null);
          }}
          data-testid="slo-alerts-result"
        >
          <span>
            {created.created.length > 0
              ? t('slos:detail.alertsResult.created', { count: created.created.length })
              : t('slos:detail.alertsResult.none')}
            {created.skipped.map((s) => (
              <span key={s.kind}>
                {' '}
                {t(`slos:detail.alertsResult.skipped.${s.reason}`, {
                  kind: t(`slos:detail.alertsResult.kind.${s.kind}`),
                })}
              </span>
            ))}
            {created.created.length > 0 ? ` ${t('slos:detail.alertsResult.routing')}` : null}
          </span>
        </Notice>
      ) : null}
      {makeRules.isError ? <ErrorState error={errorInfo(makeRules.error)} /> : null}
      <div className="slo-tiles" data-testid="slo-tiles">
        <Tile label={t('slos:detail.tiles.sli')} testId="slo-tile-sli">
          {formatSli(status.sli, format.locale) ?? <Missing />}
        </Tile>
        <Tile label={t('slos:detail.tiles.target')} testId="slo-tile-target">
          {formatTarget(slo.target_percent, format.locale)}
        </Tile>
        <Tile label={t('slos:detail.tiles.budget')} testId="slo-tile-budget">
          {formatBudget(status.budget_remaining, format.locale) ?? <Missing />}
        </Tile>
        <Tile label={t('slos:detail.tiles.burn1h')} testId="slo-tile-burn">
          {formatBurn(status.burn_rates['1h'], format.locale) ?? <Missing />}
        </Tile>
        <Tile label={t('slos:detail.tiles.requests')} testId="slo-tile-requests">
          {format.number(status.total)}
        </Tile>
        <Tile
          label={t('slos:detail.tiles.bad', {
            allowed: format.number(Math.floor(status.allowed_bad)),
          })}
          testId="slo-tile-bad"
        >
          {format.number(status.bad)}
        </Tile>
      </div>
      <Card title={t('slos:detail.definition')} data-testid="slo-definition">
        <p>
          {t('slos:detail.definitionText', { sli: sliLabel, days: slo.window_days })}{' '}
          <span className="slo-muted">{scope}</span>
        </p>
        {detail.apdex_t_ms !== null ? (
          <p data-testid="slo-apdex">{t('slos:detail.apdexNow', { ms: detail.apdex_t_ms })}</p>
        ) : null}
        <p>
          {t('slos:detail.budgetMinutes', {
            minutes: format.number(budgetMinutes(slo.target_percent, slo.window_days)),
            days: slo.window_days,
          })}{' '}
          {t('slos:detail.maxBurn', { rate: formatBurn(slo.max_burn_rate, format.locale) ?? '' })}
        </p>
        {slo.description === null ? null : (
          <p className="slo-description" data-testid="slo-description">
            <SafeText value={slo.description} maxLines={0} peek={false} />
          </p>
        )}
        <p className="slo-muted" data-testid="slo-evaluated">
          {status.evaluated_at === null
            ? t('slos:detail.notEvaluated')
            : t('slos:detail.evaluated', {
                time: format.dateTime(Date.parse(status.evaluated_at)),
              })}
        </p>
      </Card>
      <div className="slo-charts">
        <Card title={t('slos:detail.charts.sli')} data-testid="slo-chart-sli">
          {chart === null ? (
            series.isError ? (
              <ErrorState
                error={errorInfo(series.error)}
                onRetry={() => {
                  void series.refetch();
                }}
              />
            ) : (
              <LoadingState variant="chart" />
            )
          ) : (
            <TimeSeriesChart
              title={t('slos:detail.charts.sli')}
              ts={chart.ts}
              series={[
                {
                  key: 'sli',
                  label: t('slos:detail.charts.sliSeries'),
                  unit: 'ratio',
                  values: chart.sli,
                  colorToken: 'color-primary',
                },
                {
                  key: 'target',
                  label: t('slos:detail.charts.targetSeries'),
                  unit: 'ratio',
                  values: chart.target,
                  dash: true,
                  colorToken: 'sev-critical',
                },
              ]}
              range={range}
              markers={markers}
              source="1h"
              syncKey={`slo-${String(slo.id)}`}
              partialLastBucket={false}
              data-testid="slo-chart-sli-plot"
            />
          )}
        </Card>
        <Card title={t('slos:detail.charts.budget')} data-testid="slo-chart-budget">
          {chart === null ? (
            series.isError ? null : (
              <LoadingState variant="chart" />
            )
          ) : (
            <TimeSeriesChart
              title={t('slos:detail.charts.budget')}
              ts={chart.ts}
              series={[
                {
                  key: 'budget',
                  label: t('slos:detail.charts.budgetSeries'),
                  unit: 'ratio',
                  values: chart.budget,
                  colorToken: 'sev-warn',
                },
              ]}
              range={range}
              markers={markers}
              source="1h"
              syncKey={`slo-${String(slo.id)}`}
              partialLastBucket={false}
              data-testid="slo-chart-budget-plot"
            />
          )}
        </Card>
      </div>
      <Card
        title={t('slos:detail.burn.title')}
        description={t('slos:detail.burn.description')}
        data-testid="slo-burn"
      >
        <table className="slo-burn-table">
          <thead>
            <tr>
              <th scope="col">{t('slos:detail.burn.window')}</th>
              <th scope="col" className="slo-num">
                {t('slos:detail.burn.rate')}
              </th>
              <th scope="col">{t('slos:detail.burn.level')}</th>
            </tr>
          </thead>
          <tbody>
            {burnRates(slo).map(({ window, rate }) => {
              const level = burnLevel(rate);
              return (
                <tr key={window} data-testid={`slo-burn-${window}`}>
                  <th scope="row">{window}</th>
                  <td className="slo-num">{formatBurn(rate, format.locale) ?? <Missing />}</td>
                  <td>
                    {level === null ? (
                      <Missing />
                    ) : (
                      <span className={`slo-burn slo-burn--${level}`}>
                        {t(`slos:detail.burn.levels.${level}`)}
                      </span>
                    )}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </Card>
      <Card
        title={t('slos:detail.rules.title')}
        flush={detail.rules.length > 0}
        data-testid="slo-rules"
      >
        {detail.rules.length === 0 ? (
          <EmptyState
            compact
            description={t('slos:detail.rules.empty')}
            data-testid="slo-rules-empty"
          />
        ) : (
          <DataTable
            tableId="slo-rules"
            caption={t('slos:detail.rules.title')}
            columns={ruleColumns}
            rows={detail.rules}
            rowKey={(row) => row.id}
            dataComplete
          />
        )}
      </Card>
      {editing ? (
        <SloFormDialog
          slo={slo}
          onClose={() => {
            setEditing(false);
          }}
          onSaved={() => {
            setEditing(false);
            void client.invalidateQueries({ queryKey: sloKeys.detail(slo.id) });
            void client.invalidateQueries({ queryKey: sloKeys.series(slo.id) });
          }}
        />
      ) : null}
      <AlertDialog
        open={deleting}
        size="narrow"
        title={t('slos:detail.deleteTitle')}
        onClose={() => {
          setDeleting(false);
        }}
        data-testid="slo-delete-dialog"
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setDeleting(false);
              }}
              data-testid="slo-delete-cancel"
            >
              {t('slos:detail.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--danger"
              disabled={remove.isPending}
              onClick={() => {
                remove.mutate();
              }}
              data-testid="slo-delete-confirm"
            >
              {t('slos:detail.deleteConfirm')}
            </button>
          </>
        }
      >
        <p>{t('slos:detail.deleteImpact', { count: detail.rules.length })}</p>
        {remove.isError ? <ErrorState error={errorInfo(remove.error)} /> : null}
      </AlertDialog>
    </section>
  );
}

function ruleThreshold(metric: SloAlertRule['metric'], value: number, locale: string): string {
  return metric === 'slo_budget_remaining'
    ? (formatBudget(value, locale) ?? '')
    : (formatBurn(value, locale) ?? '');
}

function Tile({
  label,
  testId,
  children,
}: {
  readonly label: string;
  readonly testId: string;
  readonly children: ReactNode;
}) {
  return (
    <div className="slo-tile" data-testid={testId}>
      <span className="slo-tile__label">{label}</span>
      <span className="slo-tile__value">{children}</span>
    </div>
  );
}
