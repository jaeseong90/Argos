// SPDX-License-Identifier: Apache-2.0
//
// One consumer group `/kafka/:entityId/groups/:groupEntityId` (docs/27 §4, ADR-0011 C-335): the
// group's state, members, total lag and estimated lag seconds with the stalled and stopped-with-lag
// flags, the lag per topic (messages, largest partition, estimated seconds, stalled) and the charts
// of the global range per topic: lag, estimated lag seconds and messages consumed (the Admin API
// series; an MSK-only group draws the CloudWatch offset and time lag). Collected names: SafeText.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  KAFKA_REFRESH_MS,
  useKafkaGroup,
  type KafkaGroupDetail,
  type KafkaGroupTopic,
} from '../../api/kafka';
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
import { KafkaGroupQ } from '../../state/infraUrlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';
import { InfraCharts, type InfraChartSpec } from '../infra/charts';
import { Ago, Fact, numberText, Sources } from '../infra/parts';
import { kafkaClusterPath } from '../infra/paths';

import '../../components/controls.css';
import '../infra/infra.css';

const ENTITY_ID = /^(0|[1-9]\d{0,19})$/;

export function KafkaGroupPage() {
  const { t } = useTranslation(['common', 'infra']);
  const navigate = useNavigate();
  const entityId = useEntityId();
  const params = useParams();
  const raw = params.groupEntityId;
  const groupEntityId = raw !== undefined && ENTITY_ID.test(raw) ? raw : null;
  const { state } = useUrlState(KafkaGroupQ);
  const query = useKafkaGroup(entityId, groupEntityId);
  const clusterHref = hrefWithState(kafkaClusterPath(entityId ?? ''), state);
  const notFound =
    entityId === null ||
    groupEntityId === null ||
    (query.isError && isApiError(query.error) && query.error.status === 404);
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
      aria-labelledby="infra-kafka-group-title"
      data-testid="infra-kafka-group-page"
      data-state={screenState}
    >
      <Link className="infra-back" to={clusterHref} data-testid="infra-kafka-group-back">
        <span className="infra-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {query.data === undefined ? (
          t('infra:kafka.group.back')
        ) : (
          <SafeText value={query.data.cluster_name} />
        )}
      </Link>
      {screenState === 'not_found' ? (
        <>
          <h1 id="infra-kafka-group-title" className="visually-hidden">
            {t('infra:kafka.group.notFound.title')}
          </h1>
          <EmptyState
            title={t('infra:kafka.group.notFound.title')}
            description={t('infra:kafka.group.notFound.description')}
            actions={[
              {
                label: t('infra:kafka.group.back'),
                primary: true,
                onClick: () => {
                  void navigate(clusterHref);
                },
              },
            ]}
            data-testid="infra-kafka-group-not-found"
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
          data-testid="infra-kafka-group-error"
        />
      ) : query.data === undefined ? null : (
        <GroupBody detail={query.data} />
      )}
    </section>
  );
}

function GroupBody({ detail }: { readonly detail: KafkaGroupDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const now = useClock(10_000);
  const group = detail.group;
  const time = useTimeRange();
  const range = useMemo(
    () => ({ from: time.queryRange.from, to: time.queryRange.to }),
    [time.queryRange.from, time.queryRange.to],
  );
  const filters = useMemo(
    () => ({
      kafka_cluster: [String(detail.cluster_name)],
      consumer_group: [String(group.group_id)],
    }),
    [detail.cluster_name, group.group_id],
  );
  const adminApi =
    detail.sources.includes('admin_client') || !detail.sources.includes('cloudwatch');
  const specs = useMemo(
    (): InfraChartSpec[] =>
      adminApi
        ? [
            {
              id: 'lag',
              title: t('infra:kafka.group.chart.lag'),
              metric: 'kafka_consumer_lag',
              unit: 'count',
              groupBy: 'topic',
              time: 'max',
              space: 'sum',
            },
            {
              id: 'lag_seconds',
              title: t('infra:kafka.group.chart.lagSeconds'),
              metric: 'kafka_consumer_lag_seconds',
              unit: 'seconds',
              groupBy: 'topic',
              time: 'max',
              space: 'max',
            },
            {
              id: 'consumed',
              title: t('infra:kafka.group.chart.consumed'),
              metric: 'kafka_consumer_messages_consumed',
              unit: 'count',
              groupBy: 'topic',
              time: 'sum',
              space: 'sum',
            },
            {
              id: 'members',
              title: t('infra:kafka.group.chart.members'),
              metric: 'kafka_consumer_group_members',
              unit: 'count',
              time: 'min',
              space: 'sum',
            },
          ]
        : [
            {
              id: 'msk_lag',
              title: t('infra:kafka.group.chart.lag'),
              metric: 'aws_msk_consumer_sum_offset_lag',
              unit: 'count',
              groupBy: 'topic',
              time: 'max',
              space: 'sum',
            },
            {
              id: 'msk_lag_seconds',
              title: t('infra:kafka.group.chart.lagSeconds'),
              metric: 'aws_msk_consumer_estimated_max_time_lag_seconds',
              unit: 'seconds',
              groupBy: 'topic',
              time: 'max',
              space: 'max',
            },
          ],
    [adminApi, t],
  );
  const columns = useMemo(
    (): DataTableColumn<KafkaGroupTopic>[] => [
      {
        id: 'topic',
        header: t('infra:kafka.topic.name'),
        value: (row) => row.topic,
        grow: 2,
        render: (row) => <SafeText value={row.topic} mono />,
      },
      {
        id: 'partitions',
        header: t('infra:kafka.topic.partitions'),
        value: (row) => row.partitions,
        kind: 'count',
        width: 90,
      },
      {
        id: 'lag',
        header: t('infra:kafka.group.lag'),
        value: (row) => row.lag,
        width: 110,
        align: 'end',
        render: (row) => numberText(row.lag, format),
      },
      {
        id: 'lag_max',
        header: t('infra:kafka.group.lagMax'),
        value: (row) => row.lag_max,
        width: 120,
        align: 'end',
        render: (row) => numberText(row.lag_max, format),
      },
      {
        id: 'lag_seconds',
        header: t('infra:kafka.group.lagSeconds'),
        value: (row) => row.lag_seconds,
        width: 130,
        align: 'end',
        render: (row) =>
          row.lag_seconds === null
            ? MISSING_DASH
            : `${row.lag_seconds_lower_bound ? '≥ ' : ''}${format.duration(row.lag_seconds * 1000)}`,
      },
      {
        id: 'stalled',
        header: t('infra:kafka.group.stalledColumn'),
        value: (row) => (row.stalled === null ? null : String(row.stalled)),
        width: 110,
        render: (row) =>
          row.stalled === true ? (
            <span className="infra-bad" data-testid="infra-kafka-topic-stalled">
              {t('infra:kafka.group.stalled')}
            </span>
          ) : row.stalled === false ? (
            <span className="infra-muted">{t('infra:kafka.group.consuming')}</span>
          ) : (
            <span className="infra-muted">{MISSING_DASH}</span>
          ),
      },
    ],
    [t, format],
  );
  const rows = useMemo(
    () =>
      [...detail.topics].sort(
        (a, b) =>
          Number(b.stalled === true) - Number(a.stalled === true) ||
          (b.lag_seconds ?? -1) - (a.lag_seconds ?? -1) ||
          String(a.topic).localeCompare(String(b.topic)),
      ),
    [detail.topics],
  );
  return (
    <>
      <PageHeader
        titleId="infra-kafka-group-title"
        title={<SafeText value={group.group_id} />}
        meta={
          <span className="infra-facts">
            {group.stalled === true ? (
              <span className="infra-bad" data-testid="infra-kafka-group-stalled-flag">
                {t('infra:kafka.group.stalled')}
              </span>
            ) : null}
            {group.inactive_with_lag === true ? (
              <span className="infra-bad">{t('infra:kafka.group.inactiveWithLag')}</span>
            ) : null}
            <Sources sources={detail.sources} />
          </span>
        }
      />
      <Card compact data-testid="infra-kafka-group-facts">
        <dl className="infra-facts">
          <Fact label={t('infra:kafka.group.state')}>
            <SafeText value={group.state} />
          </Fact>
          <Fact label={t('infra:kafka.group.members')} data-testid="infra-kafka-group-members">
            {numberText(group.members, format)}
          </Fact>
          <Fact label={t('infra:kafka.group.lag')} data-testid="infra-kafka-group-lag">
            {group.offsets_unavailable
              ? t('infra:kafka.group.offsetsUnavailable')
              : numberText(group.lag, format)}
          </Fact>
          <Fact label={t('infra:kafka.group.lagSeconds')}>
            {group.lag_seconds === null ? MISSING_DASH : format.duration(group.lag_seconds * 1000)}
          </Fact>
          <Fact label={t('infra:kafka.column.lastPoll')}>
            <Ago iso={detail.snapshot_at} now={now} />
          </Fact>
        </dl>
      </Card>
      <InfraCharts
        specs={specs}
        filters={filters}
        range={range}
        {...(time.live ? { refetchMs: KAFKA_REFRESH_MS } : {})}
        syncKey={`infra-kafka-group-${String(group.entity_id)}`}
        data-testid="infra-kafka-group-charts"
      />
      <Card
        compact
        flush
        title={t('infra:kafka.group.perTopic')}
        data-testid="infra-kafka-group-topics"
      >
        {rows.length === 0 ? (
          <p className="infra-muted infra-card-note">{t('infra:kafka.group.noTopics')}</p>
        ) : (
          <DataTable
            tableId="infra-kafka-group-topics"
            caption={t('infra:kafka.group.perTopic')}
            columns={columns}
            rows={rows}
            rowKey={(row) => String(row.topic)}
            dataComplete
            rowAttributes={(row) => ({
              'data-topic': String(row.topic),
              'data-stalled': String(row.stalled === true),
            })}
          />
        )}
      </Card>
    </>
  );
}
