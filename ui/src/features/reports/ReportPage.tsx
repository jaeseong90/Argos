// SPDX-License-Identifier: Apache-2.0
//
// One report /reports/:reportId (docs/15 §9.17, F-S12, ADR-0010 C-275): the stored snapshot as it
// was made and sent (never recomputed). Header with the scope, the period in the report's time
// zone and "Save as PDF" (the browser's print dialog; the A4 print stylesheet hides the shell,
// keeps the blocks whole and prints light colours in every theme). Key figures with the change
// against the previous period of equal length (DeltaValue: the docs/15 §13.1 rules), the trend by
// local hour or day, then for one application the top services, SQL, error groups (new and
// regressed flagged) and outgoing call hosts, or for all applications one row per application,
// then alerts, deploys and the deliveries of a scheduled report. Every collected string (service
// names, SQL, exception classes, hosts, versions, names) renders through SafeText.
import { useQuery } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useParams } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  getReport,
  reportKeys,
  type Report,
  type ReportBody,
  type ReportDelivery,
} from '../../api/reports';
import { Card } from '../../components/Card';
import { DeltaValue } from '../../components/DeltaValue';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { KpiValue, splitFigure } from '../../components/KpiValue';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { ValueText } from '../../components/ValueText';
import { useFormat } from '../../i18n/format';
import { carriedQuery } from '../../state/urlState';
import { useUrlState } from '../../state/useUrlState';
import { formatSignedPoints, roundPointsChange } from '../../utils/format';
import { renderClassName, renderHostName } from '../stats/common/names';

import {
  bucketLabel,
  kpiItems,
  localDateTime,
  outageFigure,
  periodDays,
  periodQuery,
  trendSeries,
  type KpiItem,
} from './model';
import { TrendBars } from './TrendBars';

import '../stats/common/stats.css';
import './reports.css';

export function ReportPage() {
  const { t } = useTranslation(['common', 'reports']);
  const { reportId = '' } = useParams();
  const { state } = useUrlState();
  const carried = carriedQuery(state);
  const listHref = `/reports${carried === '' ? '' : `?${carried}`}`;
  const report = useQuery({
    queryKey: reportKeys.detail(reportId),
    queryFn: ({ signal }) => getReport(reportId, signal),
    staleTime: Infinity,
  });

  if (report.isPending) {
    return (
      <section className="report-view" data-testid="report-view" data-state="loading">
        <Card aria-label={t('reports:view.loading')}>
          <LoadingState variant="table" rows={6} slowHint="wait" />
        </Card>
      </section>
    );
  }
  if (report.isError) {
    const info = errorInfo(report.error);
    return (
      <section className="report-view" data-testid="report-view" data-state="error">
        <Card>
          {info.status === 404 ? (
            <EmptyState
              title={t('reports:view.notFound.title')}
              description={t('reports:view.notFound.description')}
              data-testid="report-not-found"
            />
          ) : (
            <ErrorState
              error={info}
              onRetry={() => {
                void report.refetch();
              }}
            />
          )}
        </Card>
        <p>
          <Link to={listHref}>{t('reports:view.back')}</Link>
        </p>
      </section>
    );
  }
  return <ReportView report={report.data} listHref={listHref} />;
}

function ReportView({ report, listHref }: { readonly report: Report; readonly listHref: string }) {
  const { t } = useTranslation(['common', 'reports']);
  const format = useFormat();
  const body = report.body;
  const summary = report.summary;
  const all = body.scope.app_id === null;
  const notes = body.notes;
  const kindLabel = t(`reports:kind.${body.kind}`);
  return (
    <section
      className="report-view"
      aria-labelledby="report-title"
      data-testid="report-view"
      data-state="ready"
      data-kind={body.kind}
    >
      <PageHeader
        titleId="report-title"
        title={
          <span data-testid="report-title">
            {t('reports:view.title', { kind: kindLabel })}
            {' · '}
            {all ? t('reports:scope.all') : <SafeText value={body.scope.app_name ?? null} />}
            {body.scope.env === null ? null : (
              <>
                {' ('}
                <SafeText value={body.scope.env} />
                {')'}
              </>
            )}
          </span>
        }
        description={
          <span className="report-meta" data-testid="report-period">
            <span>{periodDays(body.period)}</span>
            <span>{body.period.timezone}</span>
            <span>
              {body.kind === 'weekly'
                ? t('reports:view.comparedWeek')
                : t('reports:view.comparedDay')}
            </span>
            <span>{t('reports:view.transactions', { kind: body.transaction_kind })}</span>
          </span>
        }
        actions={
          <span className="report-toolbar report-no-print">
            <Link to={listHref} className="control-button" data-testid="report-back">
              {t('reports:view.back')}
            </Link>
            <button
              type="button"
              className="control-button control-button--primary"
              data-testid="report-print"
              onClick={() => {
                window.print();
              }}
            >
              {t('reports:view.print')}
            </button>
          </span>
        }
      />

      {notes.retention_exceeded ? (
        <Notice tone="warn" data-testid="report-note-retention">
          {t('reports:notes.retention')}
        </Notice>
      ) : null}
      {notes.apps_truncated ? (
        <Notice tone="muted" data-testid="report-note-apps">
          {t('reports:notes.apps')}
        </Notice>
      ) : null}
      {notes.services_truncated ? (
        <Notice tone="muted">{t('reports:notes.services')}</Notice>
      ) : null}

      <Card title={t('reports:view.kpis')} data-testid="report-kpis-card">
        <Kpis body={body} />
      </Card>

      <Card
        title={t('reports:view.trend')}
        description={
          body.trend.bucket === '1d' ? t('reports:view.trendDaily') : t('reports:view.trendHourly')
        }
        data-testid="report-trend-card"
      >
        <Trend body={body} />
      </Card>

      {all ? (
        <AppsTable body={body} />
      ) : (
        <div className="report-grid">
          <ServicesTable body={body} />
          <SqlTable body={body} />
          <ErrorsTable body={body} />
          <HostsTable body={body} />
        </div>
      )}

      {body.network === null ? null : <NetworkSection network={body.network} />}

      <div className="report-grid">
        <AlertsCard body={body} />
        <DeploysCard body={body} />
      </div>

      {report.deliveries.length === 0 ? null : <Deliveries rows={report.deliveries} />}

      <p className="report-footer" data-testid="report-footer">
        {t('reports:view.made', { at: format.dateTime(Date.parse(summary.created_at)) })}{' '}
        {summary.schedule_name === null ? (
          summary.created_by_name === null ? null : (
            <>
              {t('reports:view.madeBy')} <SafeText value={summary.created_by_name} />
            </>
          )
        ) : (
          <>
            {t('reports:view.schedule')} <SafeText value={summary.schedule_name} />
          </>
        )}
      </p>
    </section>
  );
}

function Kpis({ body }: { readonly body: ReportBody }) {
  const { t, i18n } = useTranslation(['common', 'reports']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const items = kpiItems(body);
  // Outages are minutes, not a response time: "14m" and "0m", never "0ms" (audit S-08).
  const outage = (ms: number | null) => {
    const text = outageFigure(ms, locale);
    return text === null ? null : splitFigure(text);
  };
  return (
    <dl className={items.length === 3 ? 'report-kpis report-kpis--3' : 'report-kpis'}>
      {items.map((kpi) => (
        <div
          key={kpi.key}
          className="report-kpi"
          data-testid={`report-kpi-${kpi.key}`}
          data-value={kpi.value ?? ''}
          data-previous={kpi.previous ?? ''}
          data-change={kpi.change ?? ''}
        >
          <dt className="report-kpi__label">{t(`reports:kpi.${kpi.key}`)}</dt>
          <dd>
            {kpi.key === 'outage_minutes' && kpi.value !== null ? (
              <KpiValue text={outage(kpi.value)?.number} suffix={outage(kpi.value)?.unit} />
            ) : (
              <KpiValue value={kpi.value} unit={kpi.unit} />
            )}
          </dd>
          <dd className="report-kpi__change">
            <KpiChange kpi={kpi} />
          </dd>
          <dd className="report-kpi__previous">
            {t('reports:kpi.previous')}{' '}
            {kpi.key === 'outage_minutes' && kpi.previous !== null ? (
              <span className="report-num-text">{outageFigure(kpi.previous, locale)}</span>
            ) : (
              <ValueText value={kpi.previous} unit={kpi.unit} />
            )}
          </dd>
        </div>
      ))}
    </dl>
  );
}

function KpiChange({ kpi }: { readonly kpi: KpiItem }) {
  const { t, i18n } = useTranslation(['common', 'reports']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const testId = `report-kpi-change-${kpi.key}`;
  const sample = kpi.sample ?? undefined;
  if (kpi.mode === 'absolute') {
    if (kpi.change === null) {
      return <DeltaValue value={null} goodWhen={kpi.goodWhen} noBasisText data-testid={testId} />;
    }
    return (
      <DeltaValue
        value={roundPointsChange(kpi.change)}
        text={t('reports:points', { value: formatSignedPoints(kpi.change, locale) })}
        goodWhen={kpi.goodWhen}
        mode="absolute"
        unit="ratio"
        {...(sample === undefined ? {} : { sample })}
        data-testid={testId}
      />
    );
  }
  return (
    <DeltaValue
      value={kpi.change}
      goodWhen={kpi.goodWhen}
      noBasisText
      {...(sample === undefined ? {} : { sample })}
      data-testid={testId}
    />
  );
}

function Trend({ body }: { readonly body: ReportBody }) {
  const { t, i18n } = useTranslation(['common', 'reports']);
  const locale = i18n.resolvedLanguage ?? 'en';
  if (body.trend.buckets.length === 0) {
    return (
      <Notice tone="muted" data-testid="report-trend-empty">
        {t('reports:notes.trend')}
      </Notice>
    );
  }
  const labels = body.trend.buckets.map((b) =>
    bucketLabel(b, body.kind, body.period.timezone, locale),
  );
  const series = trendSeries(body);
  return (
    <div
      className={series.length === 2 ? 'report-trends report-trends--2' : 'report-trends'}
      data-testid="report-trend"
    >
      {series.map((s) => (
        <TrendBars
          key={s.key}
          title={t(`reports:trend.${s.key}`)}
          labels={labels}
          values={s.values}
          unit={s.unit}
          tone={s.key === 'requests' ? 'count' : s.key === 'error_rate' ? 'error' : 'time'}
          data-testid={`report-trend-${s.key}`}
        />
      ))}
    </div>
  );
}

/** A link to a statistics screen of the report's application for its period. */
function statsHref(body: ReportBody, path: string): string {
  const appId = body.scope.app_id ?? 0;
  return `/apps/${String(appId)}/stats/${path}?${periodQuery(body.period)}`;
}

function ServicesTable({ body }: { readonly body: ReportBody }) {
  const { t } = useTranslation(['common', 'reports']);
  return (
    <Card title={t('reports:top.services')} description={t('reports:top.servicesHint')} flush>
      {body.top_services.length === 0 ? (
        <Notice tone="muted">{t('reports:top.none')}</Notice>
      ) : (
        <table className="report-table" data-testid="report-top-services">
          <thead>
            <tr>
              <th>{t('reports:col.service')}</th>
              <th className="report-num">{t('reports:col.total')}</th>
              <th className="report-num">{t('reports:col.requests')}</th>
              <th className="report-num">{t('reports:col.p95')}</th>
              <th className="report-num">{t('reports:col.errorRate')}</th>
            </tr>
          </thead>
          <tbody>
            {body.top_services.map((s) => (
              <tr key={s.service_id}>
                <td className="report-name">
                  <Link to={statsHref(body, `services/${encodeURIComponent(s.service_id)}`)}>
                    <SafeText value={s.service ?? null} mono />
                  </Link>
                </td>
                <td className="report-num">
                  <ValueText value={s.sum_ms} unit="ms" />
                </td>
                <td className="report-num">
                  <ValueText value={s.requests} unit="count" />
                </td>
                <td className="report-num">
                  <ValueText value={s.p95_ms ?? null} unit="ms" />
                </td>
                <td className="report-num">
                  <ValueText value={s.error_rate ?? null} unit="ratio" />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}

function SqlTable({ body }: { readonly body: ReportBody }) {
  const { t } = useTranslation(['common', 'reports']);
  return (
    <Card title={t('reports:top.sql')} description={t('reports:top.sqlHint')} flush>
      {body.top_sql.length === 0 ? (
        <Notice tone="muted">{t('reports:top.none')}</Notice>
      ) : (
        <table className="report-table" data-testid="report-top-sql">
          <thead>
            <tr>
              <th>{t('reports:col.sql')}</th>
              <th className="report-num">{t('reports:col.total')}</th>
              <th className="report-num">{t('reports:col.executions')}</th>
              <th className="report-num">{t('reports:col.avg')}</th>
            </tr>
          </thead>
          <tbody>
            {body.top_sql.map((q) => (
              <tr key={q.sql_id}>
                <td className="report-name">
                  <Link to={statsHref(body, `sql/${encodeURIComponent(q.sql_id)}`)}>
                    <SafeText value={q.sql_normalized ?? null} mono maxLines={2} />
                  </Link>
                </td>
                <td className="report-num">
                  <ValueText value={q.sum_ms} unit="ms" />
                </td>
                <td className="report-num">
                  <ValueText value={q.count} unit="count" />
                </td>
                <td className="report-num">
                  <ValueText value={q.avg_ms ?? null} unit="ms" />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}

function ErrorsTable({ body }: { readonly body: ReportBody }) {
  const { t } = useTranslation(['common', 'reports']);
  return (
    <Card title={t('reports:top.errors')} description={t('reports:top.errorsHint')} flush>
      {body.top_errors.length === 0 ? (
        <Notice tone="muted">{t('reports:top.noErrors')}</Notice>
      ) : (
        <table className="report-table" data-testid="report-top-errors">
          <thead>
            <tr>
              <th>{t('reports:col.error')}</th>
              <th className="report-num">{t('reports:col.count')}</th>
            </tr>
          </thead>
          <tbody>
            {body.top_errors.map((e) => (
              <tr key={e.group_id} data-testid="report-error-row">
                <td className="report-name">
                  {errorName(e, body, t)}
                  {e.message_pattern === null ? null : (
                    <span className="report-muted">
                      <SafeText value={e.message_pattern} />
                    </span>
                  )}
                </td>
                <td className="report-num">
                  <ValueText value={e.count} unit="count" />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}

/**
 * An error group's exception class (simple name linked, package muted) with its new and regressed
 * badges: a render function, so that the collected class only ever reaches SafeText.
 */
function errorName(
  e: ReportBody['top_errors'][number],
  body: ReportBody,
  t: TFunction<['common', 'reports']>,
): ReactNode {
  const href = statsHref(body, `errors/${encodeURIComponent(e.group_id)}`);
  return renderClassName(e.error_class ?? null, {
    link: (name) => <Link to={href}>{name}</Link>,
    after: (
      <>
        {e.is_new ? (
          <span className="report-flag report-flag--new" data-testid="report-flag-new">
            {t('reports:flag.new')}
          </span>
        ) : null}
        {e.regressed ? (
          <span className="report-flag report-flag--regressed" data-testid="report-flag-regressed">
            {t('reports:flag.regressed')}
          </span>
        ) : null}
      </>
    ),
  });
}

/** A host with its scheme muted and the host linked (render function, SafeText only). */
function hostName(h: ReportBody['top_hosts'][number], body: ReportBody): ReactNode {
  const href = statsHref(body, `external/${encodeURIComponent(h.host_id)}`);
  return renderHostName(h.host ?? null, { link: (name) => <Link to={href}>{name}</Link> });
}

function HostsTable({ body }: { readonly body: ReportBody }) {
  const { t } = useTranslation(['common', 'reports']);
  return (
    <Card title={t('reports:top.hosts')} description={t('reports:top.hostsHint')} flush>
      {body.top_hosts.length === 0 ? (
        <Notice tone="muted">{t('reports:top.none')}</Notice>
      ) : (
        <table className="report-table" data-testid="report-top-hosts">
          <thead>
            <tr>
              <th>{t('reports:col.host')}</th>
              <th className="report-num">{t('reports:col.errors')}</th>
              <th className="report-num">{t('reports:col.calls')}</th>
              <th className="report-num">{t('reports:col.total')}</th>
            </tr>
          </thead>
          <tbody>
            {body.top_hosts.map((h) => (
              <tr key={h.host_id}>
                <td className="report-name">{hostName(h, body)}</td>
                <td className="report-num">
                  <ValueText value={h.errors} unit="count" />
                </td>
                <td className="report-num">
                  <ValueText value={h.count} unit="count" />
                </td>
                <td className="report-num">
                  <ValueText value={h.sum_ms} unit="ms" />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}

function AppsTable({ body }: { readonly body: ReportBody }) {
  const { t, i18n } = useTranslation(['common', 'reports']);
  const locale = i18n.resolvedLanguage ?? 'en';
  return (
    <Card title={t('reports:apps.title')} description={t('reports:apps.hint')} flush>
      {body.apps.length === 0 ? (
        <Notice tone="muted">{t('reports:apps.none')}</Notice>
      ) : (
        <table className="report-table" data-testid="report-apps">
          <thead>
            <tr>
              <th>{t('reports:col.app')}</th>
              <th className="report-num">{t('reports:col.requests')}</th>
              <th className="report-num">{t('reports:col.change')}</th>
              <th className="report-num">{t('reports:col.errorRate')}</th>
              <th className="report-num">{t('reports:col.p95')}</th>
              <th className="report-num">{t('reports:col.outages')}</th>
              <th className="report-num">{t('reports:col.alerts')}</th>
            </tr>
          </thead>
          <tbody>
            {body.apps.map((a) => (
              <tr key={a.app_id} data-testid="report-app-row">
                <td className="report-name">
                  <Link to={`/apps/${String(a.app_id)}/dashboard?${periodQuery(body.period)}`}>
                    <SafeText value={a.app_name} />
                  </Link>{' '}
                  <span className="report-muted">
                    <SafeText value={a.env} />
                  </span>
                </td>
                <td className="report-num">
                  <ValueText value={a.requests.current} unit="count" />
                </td>
                <td className="report-num">
                  <DeltaValue
                    value={
                      a.requests.previous === 0
                        ? null
                        : (a.requests.current - a.requests.previous) / a.requests.previous
                    }
                    goodWhen="neutral"
                    hideMissing
                  />
                </td>
                <td className="report-num">
                  <ValueText value={a.error_rate.current ?? null} unit="ratio" />
                </td>
                <td className="report-num">
                  <ValueText value={a.p95_ms.current ?? null} unit="ms" />
                </td>
                <td className="report-num">
                  <span className="report-num-text">
                    {outageFigure(a.outage_minutes * 60_000, locale)}
                  </span>
                </td>
                <td className="report-num">
                  <ValueText value={a.alerts} unit="count" />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}

function AlertsCard({ body }: { readonly body: ReportBody }) {
  const { t } = useTranslation(['common', 'reports']);
  const a = body.alerts;
  return (
    <Card title={t('reports:alerts.title')} data-testid="report-alerts">
      <dl className="report-alerts">
        <div>
          <dt>{t('reports:alerts.critical')}</dt>
          <dd data-testid="report-alerts-critical">
            <ValueText value={a.critical} unit="count" />
          </dd>
        </div>
        <div>
          <dt>{t('reports:alerts.warn')}</dt>
          <dd data-testid="report-alerts-warn">
            <ValueText value={a.warn} unit="count" />
          </dd>
        </div>
        <div>
          <dt>{t('reports:alerts.ack')}</dt>
          <dd>
            <ValueText value={a.avg_time_to_ack_s ?? null} unit="seconds" />
          </dd>
        </div>
        <div>
          <dt>{t('reports:alerts.resolve')}</dt>
          <dd>
            <ValueText value={a.avg_time_to_resolve_s ?? null} unit="seconds" />
          </dd>
        </div>
      </dl>
      <p className="report-muted" data-testid="report-alerts-summary">
        {t('reports:alerts.summary', { previous: a.previous_total, open: a.open })}
      </p>
      {a.top_rules.length === 0 ? null : (
        <table className="report-table" data-testid="report-alert-rules">
          <thead>
            <tr>
              <th>{t('reports:alerts.rule')}</th>
              <th className="report-num">{t('reports:alerts.firings')}</th>
            </tr>
          </thead>
          <tbody>
            {a.top_rules.map((r) => (
              <tr key={r.rule_id}>
                <td className="report-name">
                  <SafeText value={r.name} />
                </td>
                <td className="report-num">
                  <ValueText value={r.firings} unit="count" />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}

/**
 * Network availability and link utilisation (docs/26 §3.1.7, ADR-0011 C-327): in the reports of
 * all applications only; device and interface names are collected strings (SafeText).
 */
function NetworkSection({ network }: { readonly network: NonNullable<ReportBody['network']> }) {
  const { t } = useTranslation(['common', 'reports']);
  return (
    <Card
      title={t('reports:network.title')}
      description={t('reports:network.hint')}
      data-testid="report-network"
    >
      <dl className="report-network-figures">
        <div>
          <dt>{t('reports:network.devices')}</dt>
          <dd data-testid="report-network-devices">
            <ValueText value={network.devices} unit="count" />
          </dd>
        </div>
        <div>
          <dt>{t('reports:network.deviceAvailability')}</dt>
          <dd data-testid="report-network-availability">
            <ValueText value={network.device_availability ?? null} unit="ratio" />
          </dd>
        </div>
        <div>
          <dt>{t('reports:network.criticalLinks')}</dt>
          <dd>
            <ValueText value={network.critical_links} unit="count" />
          </dd>
        </div>
        <div>
          <dt>{t('reports:network.linkAvailability')}</dt>
          <dd data-testid="report-network-link-availability">
            <ValueText value={network.critical_link_availability ?? null} unit="ratio" />
          </dd>
        </div>
        <div>
          <dt>{t('reports:network.downs')}</dt>
          <dd data-testid="report-network-downs">
            <ValueText value={network.device_downs} unit="count" />
          </dd>
        </div>
      </dl>
      <div className="report-grid">
        <table className="report-table" data-testid="report-network-lowest">
          <caption>{t('reports:network.lowest')}</caption>
          <thead>
            <tr>
              <th>{t('reports:network.device')}</th>
              <th className="report-num">{t('reports:network.availability')}</th>
              <th className="report-num">{t('reports:network.downCount')}</th>
            </tr>
          </thead>
          <tbody>
            {network.lowest_availability.length === 0 ? (
              <tr>
                <td colSpan={3} className="report-muted">
                  {t('reports:top.none')}
                </td>
              </tr>
            ) : (
              network.lowest_availability.map((d) => (
                <tr key={d.entity_id}>
                  <td className="report-name">
                    <Link to={`/network/devices/${encodeURIComponent(d.entity_id)}`}>
                      <SafeText value={d.name} />
                    </Link>
                  </td>
                  <td className="report-num">
                    <ValueText value={d.availability ?? null} unit="ratio" />
                  </td>
                  <td className="report-num">
                    <ValueText value={d.downs} unit="count" />
                  </td>
                </tr>
              ))
            )}
          </tbody>
        </table>
        <table className="report-table" data-testid="report-network-links">
          <caption>{t('reports:network.busiest')}</caption>
          <thead>
            <tr>
              <th>{t('reports:network.link')}</th>
              <th className="report-num">{t('reports:network.peak')}</th>
              <th className="report-num">{t('reports:network.average')}</th>
            </tr>
          </thead>
          <tbody>
            {network.top_utilization.length === 0 ? (
              <tr>
                <td colSpan={3} className="report-muted">
                  {t('reports:top.none')}
                </td>
              </tr>
            ) : (
              network.top_utilization.map((l) => (
                <tr key={l.entity_id}>
                  <td className="report-name">
                    <Link to={`/network/interfaces/${encodeURIComponent(l.entity_id)}`}>
                      <SafeText value={l.device} /> <SafeText value={l.name} />
                    </Link>
                  </td>
                  <td className="report-num">
                    <ValueText value={l.max_utilization ?? null} unit="percent" />
                  </td>
                  <td className="report-num">
                    <ValueText value={l.avg_utilization ?? null} unit="percent" />
                  </td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>
    </Card>
  );
}

function DeploysCard({ body }: { readonly body: ReportBody }) {
  const { t } = useTranslation(['common', 'reports']);
  return (
    <Card
      title={t('reports:deploys.title')}
      description={t('reports:deploys.count', { count: body.deploys.length })}
      data-testid="report-deploys"
    >
      {body.deploys.length === 0 ? (
        <Notice tone="muted">{t('reports:deploys.none')}</Notice>
      ) : (
        <table className="report-table">
          <thead>
            <tr>
              <th>{t('reports:col.time')}</th>
              <th>{t('reports:col.app')}</th>
              <th>{t('reports:col.version')}</th>
            </tr>
          </thead>
          <tbody>
            {body.deploys.map((d, i) => (
              <tr key={`${d.ts}-${String(d.app_id)}-${String(i)}`}>
                <td>{localDateTime(d.ts, body.period.timezone)}</td>
                <td className="report-name">
                  <SafeText value={d.app_name} />
                </td>
                <td className="report-name">
                  <SafeText value={d.version ?? null} mono />
                  {d.title === null ? null : (
                    <span className="report-muted">
                      {' '}
                      <SafeText value={d.title} />
                    </span>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}

function Deliveries({ rows }: { readonly rows: readonly ReportDelivery[] }) {
  const { t } = useTranslation(['common', 'reports']);
  return (
    <Card title={t('reports:deliveries.title')} flush data-testid="report-deliveries">
      <table className="report-table">
        <thead>
          <tr>
            <th>{t('reports:deliveries.channel')}</th>
            <th>{t('reports:deliveries.status')}</th>
            <th className="report-num">{t('reports:deliveries.attempts')}</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((d) => (
            <tr key={d.delivery_id}>
              <td className="report-name">
                <SafeText value={d.channel_name ?? null} />
              </td>
              <td>
                <span
                  className={`report-pill report-pill--${d.status === 'sent' ? 'sent' : d.status === 'pending' ? 'pending' : 'failed'}`}
                >
                  {t(`reports:deliveries.state.${d.status}`)}
                </span>
                {d.error === null ? null : <span className="report-muted"> {d.error}</span>}
              </td>
              <td className="report-num">{d.attempt}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </Card>
  );
}
