// SPDX-License-Identifier: Apache-2.0
//
// One AWS resource `/aws/resources/:entityId` (docs/27 §3.1.8 item 10, ADR-0011 C-347): the
// header (name, status), the facts (namespace, resource dimension, AWS account with the link to
// the connection settings for administrators, region, identity, last seen), its tags, its open
// alerts, the newest value of each of its series of the last 3 hours, and charts of its metrics
// over the global range: one chart per metric name (aws_cw_* of the extra metrics, or
// aws_collection_ok of a connection's collection), one line per value of the labels that differ
// between its series, filtered by the resource's entity tag (`aws_resource`), at most ten charts
// per metrics request. A hidden or unknown resource (404) says so. Names, labels, tag and alert
// group values are collected strings (SafeText only, SEC-60).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import {
  AWS_RESOURCES_REFRESH_MS,
  useAwsResource,
  type AwsResourceAlert,
  type AwsResourceDetail,
  type AwsResourceMetric,
} from '../../api/awsResources';
import { errorInfo, isApiError } from '../../api/errors';
import { MAX_GROUP_BY, MAX_QUERIES_PER_REQUEST } from '../../api/metrics';
import { untrusted } from '../../api/untrusted';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { NavIcon } from '../../components/NavIcon';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { hrefWithState, useEntityId } from '../../routes/navigation';
import { AwsResourceQ } from '../../state/infraUrlState';
import { useCan } from '../../state/permissions';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';
import { InfraCharts, type InfraChartSpec } from '../infra/charts';
import { Ago, Fact } from '../infra/parts';
import { AWS_RESOURCES_PATH, integrationsTabPath } from '../infra/paths';

import { AwsResourceStatusBadge, resourceDimension, ResourceTags } from './AwsResourcesPage';

import '../../components/controls.css';
import '../infra/infra.css';

/** Most charts of one resource (four metrics requests). */
export const AWS_RESOURCE_CHARTS_MAX = 4 * MAX_QUERIES_PER_REQUEST;

/**
 * The charts of a resource's series: one per metric name in name order, grouped by the label keys
 * whose values differ between that name's series (at most four), capped at
 * AWS_RESOURCE_CHARTS_MAX.
 */
export function resourceChartSpecs(metrics: readonly AwsResourceMetric[]): {
  readonly specs: InfraChartSpec[];
  readonly capped: boolean;
} {
  const byName = new Map<string, AwsResourceMetric[]>();
  for (const m of metrics) {
    const list = byName.get(m.name) ?? [];
    list.push(m);
    byName.set(m.name, list);
  }
  const names = [...byName.keys()].sort();
  const specs = names.slice(0, AWS_RESOURCE_CHARTS_MAX).map((name, index): InfraChartSpec => {
    const series = byName.get(name) ?? [];
    const keys = [...new Set(series.flatMap((m) => Object.keys(m.labels)))]
      .filter((key) => new Set(series.map((m) => String(m.labels[key] ?? ''))).size > 1)
      .sort()
      .slice(0, MAX_GROUP_BY);
    return {
      id: `m${String(index)}`,
      title: name,
      metric: name,
      unit: 'none',
      ...(keys.length === 0 ? {} : { groupByKeys: keys }),
      time: 'avg',
      space: 'max',
    };
  });
  return { specs, capped: names.length > AWS_RESOURCE_CHARTS_MAX };
}

function chunks<T>(items: readonly T[], size: number): T[][] {
  const out: T[][] = [];
  for (let i = 0; i < items.length; i += size) {
    out.push(items.slice(i, i + size));
  }
  return out;
}

export function AwsResourcePage() {
  const { t } = useTranslation(['common', 'infra']);
  const navigate = useNavigate();
  const entityId = useEntityId();
  const { state } = useUrlState(AwsResourceQ);
  const query = useAwsResource(entityId);
  const listHref = hrefWithState(AWS_RESOURCES_PATH, state);
  const notFound =
    entityId === null || (query.isError && isApiError(query.error) && query.error.status === 404);
  const screenState: 'loading' | 'not_found' | 'error' | 'ready' = notFound
    ? 'not_found'
    : query.data !== undefined
      ? 'ready'
      : query.isPending
        ? 'loading'
        : 'error';
  return (
    <section
      className="infra"
      aria-labelledby="infra-aws-resource-title"
      data-testid="infra-aws-resource-page"
      data-state={screenState}
      data-entity-id={entityId ?? undefined}
    >
      <Link className="infra-back" to={listHref} data-testid="infra-aws-resource-back">
        <span className="infra-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {t('infra:awsResource.back')}
      </Link>
      {screenState === 'not_found' ? (
        <>
          <h1 id="infra-aws-resource-title" className="visually-hidden">
            {t('infra:awsResource.notFound.title')}
          </h1>
          <EmptyState
            title={t('infra:awsResource.notFound.title')}
            description={t('infra:awsResource.notFound.description')}
            actions={[
              {
                label: t('infra:awsResource.back'),
                primary: true,
                onClick: () => {
                  void navigate(listHref);
                },
              },
            ]}
            data-testid="infra-aws-resource-not-found"
          />
        </>
      ) : screenState === 'loading' ? (
        <LoadingState variant="block" slowHint="wait" />
      ) : screenState === 'error' ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
          data-testid="infra-aws-resource-error"
        />
      ) : query.data === undefined ? null : (
        <ResourceBody detail={query.data} />
      )}
    </section>
  );
}

function ResourceBody({ detail }: { readonly detail: AwsResourceDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const canManage = useCan('integrations.manage');
  const now = useClock(10_000);
  const resource = detail.resource;
  const dimension = resourceDimension(resource);
  return (
    <>
      <PageHeader
        titleId="infra-aws-resource-title"
        title={<SafeText value={resource.name} />}
        meta={<AwsResourceStatusBadge resource={resource} now={now} />}
      />
      <Card compact data-testid="infra-aws-resource-facts">
        <dl className="infra-facts">
          <Fact
            label={t('infra:awsResource.fact.namespace')}
            data-testid="infra-aws-resource-namespace"
          >
            {resource.namespace === null ? (
              <span className="infra-muted">{t('infra:awsResources.collection')}</span>
            ) : (
              <SafeText value={resource.namespace} mono />
            )}
          </Fact>
          <Fact
            label={t('infra:awsResource.fact.dimension')}
            data-testid="infra-aws-resource-dimension"
          >
            {dimension === null ? MISSING_DASH : <SafeText value={untrusted(dimension)} mono />}
          </Fact>
          <Fact
            label={t('infra:awsResource.fact.account')}
            data-testid="infra-aws-resource-account"
          >
            {resource.aws_account === null ? (
              MISSING_DASH
            ) : (
              <span className="infra-list-row">
                <span className="admin-code-word">{resource.aws_account}</span>
                {canManage ? (
                  <Link
                    to={integrationsTabPath('aws')}
                    data-testid="infra-aws-resource-account-link"
                  >
                    {t('infra:awsResource.openAccount')}
                  </Link>
                ) : null}
              </span>
            )}
          </Fact>
          <Fact label={t('infra:awsResource.fact.region')}>{resource.region ?? MISSING_DASH}</Fact>
          <Fact label={t('infra:awsResource.fact.identity')}>
            <SafeText value={resource.identity_key} mono />
          </Fact>
          <Fact label={t('infra:awsResource.fact.seen')}>
            <Ago iso={resource.last_seen} now={now} />
          </Fact>
        </dl>
      </Card>
      <Card compact title={t('infra:awsResource.tags')} data-testid="infra-aws-resource-tag-card">
        {Object.keys(resource.tags).length === 0 ? (
          <p className="infra-muted">{t('infra:awsResource.noTags')}</p>
        ) : (
          <ResourceTags tags={resource.tags} limit={Number.POSITIVE_INFINITY} />
        )}
      </Card>
      <Card
        compact
        title={t('infra:awsResource.alerts.title')}
        data-testid="infra-aws-resource-alerts"
      >
        <ResourceAlerts alerts={detail.alerts} now={now} />
      </Card>
      <ResourceCharts detail={detail} />
      <LatestValues metrics={detail.metrics} now={now} />
    </>
  );
}

function ResourceAlerts({
  alerts,
  now,
}: {
  readonly alerts: readonly AwsResourceAlert[];
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  if (alerts.length === 0) {
    return (
      <p className="infra-muted" data-testid="infra-aws-resource-alerts-none">
        {t('infra:awsResource.alerts.none')}
      </p>
    );
  }
  return (
    <ul className="infra-alert-list" data-testid="infra-aws-resource-alert-list">
      {alerts.map((alert) => (
        <li
          key={alert.event_id}
          className="infra-alert-list__item"
          data-severity={alert.severity}
          data-testid="infra-aws-resource-alert"
        >
          <span
            className={`infra-severity infra-severity--${alert.severity === 'critical' ? 'critical' : 'warn'}`}
          >
            {t(
              alert.severity === 'critical'
                ? 'infra:alerts.severity.critical'
                : 'infra:alerts.severity.warn',
            )}
          </span>
          <Link
            to={`/alerts?alert=${encodeURIComponent(alert.event_id)}`}
            data-testid="infra-aws-resource-alert-link"
          >
            <SafeText value={alert.rule_name} />
          </Link>
          {Object.keys(alert.group).length === 0 ? null : (
            <span className="infra-muted infra-alert-list__group">
              {Object.entries(alert.group).map(([key, value]) => (
                <span key={key} className="infra-alert-list__pair">
                  <SafeText value={key} />=<SafeText value={value} />
                </span>
              ))}
            </span>
          )}
          {alert.value === null ? null : (
            <span>
              {t('infra:awsResource.alerts.value', { value: format.number(alert.value, 2) })}
            </span>
          )}
          <span className="infra-muted">
            {alert.state === 'ACKED' ? t('infra:alerts.acked') : t('infra:alerts.firing')}{' '}
            <Ago iso={alert.since} now={now} />
          </span>
        </li>
      ))}
    </ul>
  );
}

function ResourceCharts({ detail }: { readonly detail: AwsResourceDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const time = useTimeRange();
  const range = useMemo(
    () => ({ from: time.queryRange.from, to: time.queryRange.to }),
    [time.queryRange.from, time.queryRange.to],
  );
  const name = String(detail.resource.name);
  const filters = useMemo(() => ({ aws_resource: [name] }), [name]);
  const { specs, capped } = useMemo(() => resourceChartSpecs(detail.metrics), [detail.metrics]);
  const groups = useMemo(() => chunks(specs, MAX_QUERIES_PER_REQUEST), [specs]);
  return (
    <section
      className="infra-cw"
      aria-labelledby="infra-aws-resource-charts-title"
      data-testid="infra-aws-resource-charts"
    >
      <div className="infra-cw__head">
        <h2 id="infra-aws-resource-charts-title" className="infra-cw__title">
          {t('infra:awsResource.charts.title')}
        </h2>
        <span className="infra-source" data-testid="infra-aws-resource-source">
          {t('infra:awsResource.charts.source')}
        </span>
      </div>
      {specs.length === 0 ? (
        <p className="infra-muted" data-testid="infra-aws-resource-charts-none">
          {t('infra:awsResource.latest.none')}
        </p>
      ) : (
        groups.map((group, index) => (
          <InfraCharts
            key={group[0]?.id ?? String(index)}
            specs={group}
            filters={filters}
            range={range}
            {...(time.live ? { refetchMs: AWS_RESOURCES_REFRESH_MS } : {})}
            syncKey={`infra-aws-resource-${detail.resource.entity_id}`}
            data-testid={`infra-aws-resource-charts-${String(index)}`}
          />
        ))
      )}
      {capped ? (
        <p className="infra-muted" data-testid="infra-aws-resource-charts-capped">
          {t('infra:awsResource.charts.capped', { count: AWS_RESOURCE_CHARTS_MAX })}
        </p>
      ) : null}
    </section>
  );
}

function LatestValues({
  metrics,
  now,
}: {
  readonly metrics: readonly AwsResourceMetric[];
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const rows = useMemo(
    () =>
      [...metrics]
        .map((m, index) => ({ ...m, key: `${m.name}#${String(index)}` }))
        .sort((a, b) => a.name.localeCompare(b.name)),
    [metrics],
  );
  type Row = (typeof rows)[number];
  const columns = useMemo(
    (): DataTableColumn<Row>[] => [
      {
        id: 'metric',
        header: t('infra:awsResource.latest.metric'),
        value: (row) => row.name,
        grow: 1,
        mono: true,
        render: (row) => <span className="admin-code-word">{row.name}</span>,
      },
      {
        id: 'labels',
        header: t('infra:awsResource.latest.labels'),
        value: (row) => Object.keys(row.labels).length,
        grow: 2,
        render: (row) =>
          Object.keys(row.labels).length === 0 ? (
            <span className="infra-muted">{MISSING_DASH}</span>
          ) : (
            <span className="infra-tags">
              {Object.entries(row.labels).map(([key, value]) => (
                <span key={key} className="infra-source">
                  <SafeText value={key} />=<SafeText value={value} />
                </span>
              ))}
            </span>
          ),
      },
      {
        id: 'value',
        header: t('infra:awsResource.latest.value'),
        value: (row) => row.value,
        width: 120,
        align: 'end',
        render: (row) => (row.value === null ? MISSING_DASH : format.number(row.value, 2)),
      },
      {
        id: 'time',
        header: t('infra:awsResource.latest.time'),
        value: (row) => row.ts,
        width: 120,
        timeZone: false,
        render: (row) => <Ago iso={row.ts} now={now} />,
      },
    ],
    [t, format, now],
  );
  return (
    <Card
      compact
      title={t('infra:awsResource.latest.title')}
      data-testid="infra-aws-resource-latest"
    >
      {rows.length === 0 ? (
        <p className="infra-muted">{t('infra:awsResource.latest.none')}</p>
      ) : (
        <DataTable
          tableId="infra-aws-resource-latest"
          caption={t('infra:awsResource.latest.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.key}
          dataComplete
          rowAttributes={() => ({ 'data-testid': 'infra-aws-resource-series' })}
        />
      )}
    </Card>
  );
}
