// SPDX-License-Identifier: Apache-2.0
//
// One Kafka cluster `/kafka/:entityId` (docs/27 §4, ADR-0011 C-335, C-333): the header (state
// with the last poll's reason, sources, environment, cluster id, MSK ARN, controller), the open
// alerts of its rules, the MSK facts and the brokers' CPU and data disk charts of an MSK cluster,
// then the brokers (id, host with a link to the host page when it is a host entity, rack, up,
// CPU and disk of MSK), the topics (messages in per second, partitions, offline, under-replicated,
// under min ISR, watched topics' idle seconds against their allowance and a stopped inflow) and the
// consumer groups (state, members, total lag, estimated lag seconds, stalled or stopped with lag,
// a link to the group). Problems first in every table. Collected names render as text.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  KAFKA_REFRESH_MS,
  useKafkaCluster,
  useMskCluster,
  type KafkaBroker,
  type KafkaClusterDetail,
  type KafkaGroup,
  type KafkaTopic,
} from '../../api/kafka';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { NavIcon } from '../../components/NavIcon';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { hrefWithState, useEntityId } from '../../routes/navigation';
import { KafkaClusterQ } from '../../state/infraUrlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';
import { InfraCharts, type InfraChartSpec } from '../infra/charts';
import {
  Ago,
  alertsOf,
  ClusterStateBadge,
  Fact,
  numberText,
  OpenAlerts,
  percentText,
  Sources,
  useActiveAlerts,
  useKafkaReason,
} from '../infra/parts';
import { hostPath, KAFKA_PATH, kafkaGroupPath } from '../infra/paths';

import '../../components/controls.css';
import '../infra/infra.css';

export function KafkaClusterPage() {
  const { t } = useTranslation(['common', 'infra']);
  const navigate = useNavigate();
  const entityId = useEntityId();
  const { state } = useUrlState(KafkaClusterQ);
  const query = useKafkaCluster(entityId);
  const listHref = hrefWithState(KAFKA_PATH, state);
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
      aria-labelledby="infra-kafka-cluster-title"
      data-testid="infra-kafka-cluster-page"
      data-state={screenState}
      data-entity-id={entityId ?? undefined}
    >
      <Link className="infra-back" to={listHref} data-testid="infra-kafka-cluster-back">
        <span className="infra-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {t('infra:kafka.back')}
      </Link>
      {screenState === 'not_found' ? (
        <>
          <h1 id="infra-kafka-cluster-title" className="visually-hidden">
            {t('infra:kafka.notFound.title')}
          </h1>
          <EmptyState
            title={t('infra:kafka.notFound.title')}
            description={t('infra:kafka.notFound.description')}
            actions={[
              {
                label: t('infra:kafka.back'),
                primary: true,
                onClick: () => {
                  void navigate(listHref);
                },
              },
            ]}
            data-testid="infra-kafka-cluster-not-found"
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
          data-testid="infra-kafka-cluster-error"
        />
      ) : query.data === undefined ? null : (
        <ClusterBody detail={query.data} />
      )}
    </section>
  );
}

function ClusterBody({ detail }: { readonly detail: KafkaClusterDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const reason = useKafkaReason();
  const now = useClock(10_000);
  const cluster = detail.cluster;
  const msk = cluster.sources.includes('cloudwatch');
  const active = useActiveAlerts();
  const openAlerts = alertsOf(active.data, 'kafka_cluster', [String(cluster.name)]);
  return (
    <>
      <PageHeader
        titleId="infra-kafka-cluster-title"
        title={<SafeText value={cluster.name} />}
        meta={
          <span className="infra-facts">
            <ClusterStateBadge state={cluster.state} />
            <Sources sources={cluster.sources} />
          </span>
        }
      />
      {cluster.reason === null ? null : (
        <Notice
          tone={cluster.state === 'down' ? 'error' : 'warn'}
          data-testid="infra-kafka-cluster-reason"
        >
          {reason(cluster.reason)}
          {cluster.hint === null ? null : <span className="infra-muted"> {cluster.hint}</span>}
        </Notice>
      )}
      {detail.limit_exceeded ? (
        <Notice tone="warn" data-testid="infra-kafka-cluster-limit">
          {t('infra:kafka.limitExceeded')}
        </Notice>
      ) : null}
      <Card compact data-testid="infra-kafka-cluster-facts">
        <dl className="infra-facts">
          <Fact label={t('infra:kafka.column.env')}>
            <SafeText value={cluster.env} />
          </Fact>
          <Fact label={t('infra:kafka.column.brokers')} data-testid="infra-kafka-cluster-brokers">
            {cluster.brokers_up === null
              ? MISSING_DASH
              : cluster.brokers_expected === null
                ? format.number(cluster.brokers_up)
                : t('infra:kafka.brokersOf', {
                    up: format.number(cluster.brokers_up),
                    expected: format.number(cluster.brokers_expected),
                  })}
          </Fact>
          <Fact label={t('infra:kafka.fact.controller')} data-testid="infra-kafka-controller">
            {cluster.controller_present === false ? (
              <span className="infra-bad">{t('infra:kafka.noController')}</span>
            ) : detail.controller_id === null ? (
              MISSING_DASH
            ) : (
              t('infra:kafka.brokerId', { id: String(detail.controller_id) })
            )}
          </Fact>
          <Fact label={t('infra:kafka.column.offline')}>
            <span className={(cluster.partitions_offline ?? 0) > 0 ? 'infra-bad' : undefined}>
              {numberText(cluster.partitions_offline, format)}
            </span>
          </Fact>
          <Fact label={t('infra:kafka.column.underReplicated')}>
            <span
              className={(cluster.partitions_under_replicated ?? 0) > 0 ? 'infra-warn' : undefined}
            >
              {numberText(cluster.partitions_under_replicated, format)}
            </span>
          </Fact>
          <Fact label={t('infra:kafka.fact.underMinIsr')}>
            <span className={(cluster.partitions_under_min_isr ?? 0) > 0 ? 'infra-bad' : undefined}>
              {numberText(cluster.partitions_under_min_isr, format)}
            </span>
          </Fact>
          {cluster.kafka_cluster_id === null ? null : (
            <Fact label={t('infra:kafka.fact.clusterId')}>
              <SafeText value={cluster.kafka_cluster_id} mono />
            </Fact>
          )}
          {cluster.msk_cluster_arn === null ? null : (
            <Fact label={t('infra:kafka.fact.arn')}>
              <SafeText value={cluster.msk_cluster_arn} mono />
            </Fact>
          )}
          <Fact label={t('infra:kafka.column.lastPoll')}>
            <Ago iso={detail.snapshot_at ?? cluster.last_poll_at} now={now} />
          </Fact>
        </dl>
      </Card>
      <Card compact title={t('infra:alerts.title')} data-testid="infra-kafka-cluster-alerts">
        <OpenAlerts alerts={openAlerts} now={now} />
      </Card>
      {msk ? <MskSection cluster={cluster} now={now} /> : null}
      <Brokers detail={detail} />
      <Topics detail={detail} />
      <Groups detail={detail} />
    </>
  );
}

function MskSection({
  cluster,
  now,
}: {
  readonly cluster: KafkaClusterDetail['cluster'];
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const entityId = cluster.entity_id;
  const name = String(cluster.name);
  const query = useMskCluster(entityId, true);
  const time = useTimeRange();
  const range = useMemo(
    () => ({ from: time.queryRange.from, to: time.queryRange.to }),
    [time.queryRange.from, time.queryRange.to],
  );
  const filters = useMemo(() => ({ kafka_cluster: [name] }), [name]);
  const specs = useMemo(
    (): InfraChartSpec[] => [
      {
        id: 'msk_cpu',
        title: t('infra:kafka.chart.brokerCpu'),
        metric: 'aws_msk_cpu_user_percent',
        unit: 'percent',
        groupBy: 'kafka_broker',
        time: 'avg',
        space: 'max',
      },
      {
        id: 'msk_disk',
        title: t('infra:kafka.chart.brokerDisk'),
        metric: 'aws_msk_data_logs_disk_used_percent',
        unit: 'percent',
        groupBy: 'kafka_broker',
        time: 'max',
        space: 'max',
      },
      {
        id: 'msk_in',
        title: t('infra:kafka.chart.messagesIn'),
        metric: 'aws_msk_messages_in_per_sec',
        unit: 'rate',
        groupBy: 'kafka_broker',
        time: 'avg',
        space: 'sum',
      },
    ],
    [t],
  );
  const msk = query.data;
  return (
    <>
      <Card compact title={t('infra:kafka.msk.title')} data-testid="infra-kafka-msk">
        {msk === undefined ? (
          query.isError ? (
            <p className="infra-muted">{t('infra:kafka.msk.missing')}</p>
          ) : (
            <LoadingState variant="block" />
          )
        ) : (
          <dl className="infra-facts">
            <Fact label={t('infra:kafka.msk.state')} data-testid="infra-kafka-msk-state">
              <span className={msk.state === 'ACTIVE' ? undefined : 'infra-warn'}>
                <SafeText value={msk.state} />
              </span>
            </Fact>
            <Fact label={t('infra:kafka.msk.version')}>
              <SafeText value={msk.kafka_version} />
            </Fact>
            <Fact label={t('infra:kafka.msk.brokerType')}>
              <SafeText value={msk.broker_instance_type} />
            </Fact>
            <Fact label={t('infra:kafka.msk.brokers')}>{numberText(msk.broker_count, format)}</Fact>
            <Fact label={t('infra:kafka.msk.storage')}>
              {msk.storage_gib === null
                ? MISSING_DASH
                : t('infra:kafka.msk.gib', { value: format.number(msk.storage_gib) })}
            </Fact>
            <Fact label={t('infra:kafka.msk.region')}>
              <SafeText value={msk.region} />
            </Fact>
            <Fact label={t('infra:kafka.msk.flowWatched')}>
              {msk.flow_watched ? t('infra:common.yes') : t('infra:common.no')}
            </Fact>
            <Fact label={t('infra:kafka.msk.seen')}>
              <Ago iso={msk.seen_at} now={now} />
            </Fact>
          </dl>
        )}
      </Card>
      <InfraCharts
        specs={specs}
        filters={filters}
        range={range}
        {...(time.live ? { refetchMs: KAFKA_REFRESH_MS } : {})}
        syncKey={`infra-kafka-${entityId}`}
        data-testid="infra-kafka-msk-charts"
      />
    </>
  );
}

function Brokers({ detail }: { readonly detail: KafkaClusterDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const now = useClock(10_000);
  const { state } = useUrlState(KafkaClusterQ);
  // ADR-0011 C-341 (4): while the cluster does not answer, the server gives no broker state; the
  // brokers are unknown since they were last seen, not up.
  const unreachable = detail.cluster.state === 'down';
  const rows = useMemo(
    () =>
      [...detail.brokers].sort(
        (a, b) =>
          Number(a.up !== false) - Number(b.up !== false) ||
          String(a.broker_id).localeCompare(String(b.broker_id), undefined, { numeric: true }),
      ),
    [detail.brokers],
  );
  const columns = useMemo(
    (): DataTableColumn<KafkaBroker>[] => [
      {
        id: 'id',
        header: t('infra:kafka.broker.id'),
        value: (row) => row.broker_id,
        width: 80,
        render: (row) => (
          <span>
            <SafeText value={row.broker_id} />
            {detail.controller_id !== null && String(detail.controller_id) === String(row.broker_id)
              ? ` ${t('infra:kafka.broker.controller')}`
              : ''}
          </span>
        ),
      },
      {
        id: 'up',
        header: t('infra:kafka.broker.up'),
        value: (row) => (row.up === null ? null : String(row.up)),
        width: 110,
        render: (row) =>
          row.up === null ? (
            unreachable ? (
              <span
                className="infra-warn"
                title={t('infra:kafka.broker.unknownHelp')}
                data-testid="infra-kafka-broker-unknown"
              >
                {t('infra:kafka.broker.unknown')}
              </span>
            ) : (
              <span className="infra-muted">{MISSING_DASH}</span>
            )
          ) : row.up ? (
            <span>{t('infra:kafka.broker.online')}</span>
          ) : (
            <span className="infra-bad" data-testid="infra-kafka-broker-down">
              {t('infra:kafka.broker.offline')}
            </span>
          ),
      },
      {
        id: 'host',
        header: t('infra:kafka.broker.host'),
        value: (row) => row.host,
        grow: 2,
        render: (row) =>
          row.host === null ? (
            <span className="infra-muted">{MISSING_DASH}</span>
          ) : row.host_entity_id === null ? (
            <SafeText
              value={row.port === null ? row.host : `${String(row.host)}:${String(row.port)}`}
              mono
            />
          ) : (
            <Link
              to={hrefWithState(hostPath(row.host_entity_id), state)}
              data-testid="infra-kafka-broker-host"
            >
              <SafeText value={row.host} mono />
            </Link>
          ),
      },
      {
        id: 'rack',
        header: t('infra:kafka.broker.rack'),
        value: (row) => row.rack,
        width: 110,
        render: (row) => <SafeText value={row.rack} />,
      },
      {
        id: 'cpu',
        header: t('infra:kafka.broker.cpu'),
        value: (row) => row.cpu_user_percent,
        width: 80,
        align: 'end',
        render: (row) => percentText(row.cpu_user_percent, format),
      },
      {
        id: 'disk',
        header: t('infra:kafka.broker.disk'),
        value: (row) => row.disk_used_percent,
        width: 90,
        align: 'end',
        render: (row) => (
          <span className={(row.disk_used_percent ?? 0) >= 85 ? 'infra-warn' : undefined}>
            {percentText(row.disk_used_percent, format)}
          </span>
        ),
      },
      {
        id: 'seen',
        header: t('infra:kafka.broker.seen'),
        value: (row) => row.last_seen,
        width: 120,
        timeZone: false,
        render: (row) => <Ago iso={row.last_seen} now={now} />,
      },
    ],
    [t, format, detail.controller_id, now, state, unreachable],
  );
  return (
    <Card compact flush title={t('infra:kafka.broker.title')} data-testid="infra-kafka-brokers">
      {unreachable && rows.length > 0 ? (
        <p className="infra-muted infra-card-note" data-testid="infra-kafka-brokers-unknown">
          {t('infra:kafka.broker.unknownHelp')}
        </p>
      ) : null}
      {rows.length === 0 ? (
        <p className="infra-muted infra-card-note">{t('infra:kafka.broker.none')}</p>
      ) : (
        <DataTable
          tableId="infra-kafka-brokers"
          caption={t('infra:kafka.broker.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => String(row.broker_id)}
          dataComplete
          rowAttributes={(row) => ({
            'data-broker': String(row.broker_id),
            'data-up': row.up === null ? 'unknown' : String(row.up),
          })}
        />
      )}
    </Card>
  );
}

function topicProblem(row: KafkaTopic): number {
  if (row.inflow_stopped || row.partitions_offline > 0) return 0;
  if ((row.partitions_under_min_isr ?? 0) > 0) return 1;
  if (row.partitions_under_replicated > 0) return 2;
  if (row.watched) return 3;
  return 4;
}

function Topics({ detail }: { readonly detail: KafkaClusterDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const rows = useMemo(
    () =>
      [...detail.topics].sort(
        (a, b) =>
          topicProblem(a) - topicProblem(b) ||
          Number(a.internal) - Number(b.internal) ||
          String(a.name).localeCompare(String(b.name)),
      ),
    [detail.topics],
  );
  const columns = useMemo(
    (): DataTableColumn<KafkaTopic>[] => [
      {
        id: 'name',
        header: t('infra:kafka.topic.name'),
        value: (row) => row.name,
        grow: 2,
        render: (row) => (
          <span>
            <SafeText value={row.name} mono />
            {row.internal ? (
              <span className="infra-muted"> {t('infra:kafka.topic.internal')}</span>
            ) : null}
          </span>
        ),
      },
      {
        id: 'in',
        header: t('infra:kafka.topic.messagesIn'),
        value: (row) => row.messages_in_per_sec,
        width: 110,
        align: 'end',
        render: (row) =>
          row.messages_in_per_sec === null
            ? MISSING_DASH
            : t('infra:kafka.perSecond', { value: format.number(row.messages_in_per_sec, 1) }),
      },
      {
        id: 'partitions',
        header: t('infra:kafka.topic.partitions'),
        value: (row) => row.partitions,
        kind: 'count',
        width: 90,
      },
      {
        id: 'offline',
        header: t('infra:kafka.column.offline'),
        value: (row) => row.partitions_offline,
        width: 90,
        align: 'end',
        render: (row) => (
          <span className={row.partitions_offline > 0 ? 'infra-bad' : undefined}>
            {format.number(row.partitions_offline)}
          </span>
        ),
      },
      {
        id: 'urp',
        header: t('infra:kafka.column.underReplicated'),
        value: (row) => row.partitions_under_replicated,
        width: 110,
        align: 'end',
        render: (row) => (
          <span className={row.partitions_under_replicated > 0 ? 'infra-warn' : undefined}>
            {format.number(row.partitions_under_replicated)}
          </span>
        ),
      },
      {
        id: 'idle',
        header: t('infra:kafka.topic.idle'),
        value: (row) => row.idle_seconds,
        width: 170,
        render: (row) =>
          !row.watched ? (
            <span className="infra-muted">{t('infra:kafka.topic.notWatched')}</span>
          ) : (
            <span
              className={row.inflow_stopped ? 'infra-bad' : undefined}
              data-testid="infra-kafka-topic-idle"
            >
              {row.inflow_stopped ? `${t('infra:kafka.topic.stopped')} · ` : ''}
              {t('infra:kafka.topic.idleOf', {
                idle:
                  row.idle_seconds === null
                    ? MISSING_DASH
                    : format.duration(row.idle_seconds * 1000),
                max:
                  row.max_idle_seconds === null
                    ? MISSING_DASH
                    : format.duration(row.max_idle_seconds * 1000),
              })}
            </span>
          ),
      },
    ],
    [t, format],
  );
  return (
    <Card compact flush title={t('infra:kafka.topic.title')} data-testid="infra-kafka-topics">
      {rows.length === 0 ? (
        <p className="infra-muted infra-card-note">
          {detail.cluster.sources.includes('admin_client')
            ? t('infra:kafka.topic.none')
            : t('infra:kafka.topic.needsAdmin')}
        </p>
      ) : (
        <DataTable
          tableId="infra-kafka-topics"
          caption={t('infra:kafka.topic.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => String(row.name)}
          dataComplete={!detail.limit_exceeded}
          rowAttributes={(row) => ({
            'data-topic': String(row.name),
            'data-inflow-stopped': String(row.inflow_stopped),
          })}
        />
      )}
    </Card>
  );
}

/**
 * The progress of a group in one word: no members while lag waits, stalled (members, no progress),
 * consuming, or unknown (no stalled verdict).
 */
function groupProgress(row: KafkaGroup): 'inactive' | 'stalled' | 'consuming' | null {
  if (row.inactive_with_lag === true) return 'inactive';
  if (row.stalled === true) return 'stalled';
  if (row.stalled === false) return 'consuming';
  return null;
}

function groupProblem(row: KafkaGroup): number {
  if (row.stalled === true || row.inactive_with_lag === true) return 0;
  return 1;
}

function Groups({ detail }: { readonly detail: KafkaClusterDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const { state } = useUrlState(KafkaClusterQ);
  const rows = useMemo(
    () =>
      [...detail.groups].sort(
        (a, b) =>
          groupProblem(a) - groupProblem(b) ||
          (b.lag_seconds ?? -1) - (a.lag_seconds ?? -1) ||
          String(a.group_id).localeCompare(String(b.group_id)),
      ),
    [detail.groups],
  );
  const clusterId = detail.cluster.entity_id;
  const columns = useMemo(
    (): DataTableColumn<KafkaGroup>[] => [
      {
        id: 'group',
        header: t('infra:kafka.group.name'),
        value: (row) => row.group_id,
        grow: 2,
        render: (row) =>
          row.entity_id === null ? (
            <SafeText value={row.group_id} mono />
          ) : (
            <Link
              to={hrefWithState(kafkaGroupPath(clusterId, row.entity_id), state)}
              data-testid="infra-kafka-group-link"
            >
              <SafeText value={row.group_id} mono />
            </Link>
          ),
      },
      {
        id: 'state',
        header: t('infra:kafka.group.state'),
        value: (row) => row.state,
        width: 120,
        // One line: the problem has its own column (ADR-0011 C-345 (3)); two lines overflowed the
        // fixed row height.
        render: (row) => <SafeText value={row.state} />,
      },
      {
        id: 'progress',
        header: t('infra:kafka.group.stalledColumn'),
        value: (row) => groupProgress(row),
        width: 180,
        render: (row) => {
          switch (groupProgress(row)) {
            case 'inactive': {
              const text = t('infra:kafka.group.inactiveWithLag');
              return (
                <span className="infra-bad" data-testid="infra-kafka-group-inactive" title={text}>
                  {text}
                </span>
              );
            }
            case 'stalled':
              return (
                <span className="infra-bad" data-testid="infra-kafka-group-stalled">
                  {t('infra:kafka.group.stalled')}
                </span>
              );
            case 'consuming':
              return <span className="infra-muted">{t('infra:kafka.group.consuming')}</span>;
            default:
              return <span className="infra-muted">{MISSING_DASH}</span>;
          }
        },
      },
      {
        id: 'members',
        header: t('infra:kafka.group.members'),
        value: (row) => row.members,
        kind: 'count',
        width: 90,
      },
      {
        id: 'topics',
        header: t('infra:kafka.group.topics'),
        value: (row) => row.topics,
        kind: 'count',
        width: 80,
      },
      {
        id: 'lag',
        header: t('infra:kafka.group.lag'),
        value: (row) => row.lag,
        width: 110,
        align: 'end',
        render: (row) =>
          row.offsets_unavailable ? (
            <span className="infra-muted">{t('infra:kafka.group.offsetsUnavailable')}</span>
          ) : (
            numberText(row.lag, format)
          ),
      },
      {
        id: 'lag_seconds',
        header: t('infra:kafka.group.lagSeconds'),
        value: (row) => row.lag_seconds,
        width: 120,
        align: 'end',
        render: (row) =>
          row.lag_seconds === null ? MISSING_DASH : format.duration(row.lag_seconds * 1000),
      },
    ],
    [t, format, clusterId, state],
  );
  return (
    <Card compact flush title={t('infra:kafka.group.title')} data-testid="infra-kafka-groups">
      {rows.length === 0 ? (
        <p className="infra-muted infra-card-note">{t('infra:kafka.group.none')}</p>
      ) : (
        <DataTable
          tableId="infra-kafka-groups"
          caption={t('infra:kafka.group.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => String(row.group_id)}
          dataComplete={!detail.limit_exceeded}
          rowAttributes={(row) => ({
            'data-group': String(row.group_id),
            'data-stalled': String(row.stalled === true),
          })}
        />
      )}
    </Card>
  );
}
