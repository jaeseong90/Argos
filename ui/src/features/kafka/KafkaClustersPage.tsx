// SPDX-License-Identifier: Apache-2.0
//
// Kafka `/kafka` (docs/27 §4, ADR-0011 C-335, C-333): every visible Kafka and MSK cluster with its
// state (the Admin API poll's `kafka_cluster_up`, the MSK state; a cluster that never answered
// shows "Unreachable" with the reason), name, sources (Admin API, CloudWatch or both), environment,
// brokers online of expected, offline and under-replicated partitions, watched topics whose
// inflow stopped, the worst consumer lag in seconds with the stalled groups, the open alerts of
// its rules and the last poll. Search and the state filter live in the URL; the environment is the
// top bar's. Worst state first. Refreshes every 30 seconds. Without clusters the empty state points
// administrators to the Kafka and AWS tabs of the integrations. Collected names: SafeText only.
import { useMemo, useState, useEffect } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import { useKafkaClusters, type KafkaClusterRow } from '../../api/kafka';
import { untrusted } from '../../api/untrusted';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { hrefWithState } from '../../routes/navigation';
import { KAFKA_STATE_FILTERS, KafkaListQ } from '../../state/infraUrlState';
import { useCan } from '../../state/permissions';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';
import {
  AlertCount,
  alertCounts,
  Ago,
  ClusterStateBadge,
  numberText,
  Sources,
  useActiveAlerts,
  useKafkaReason,
} from '../infra/parts';
import { integrationsTabPath, kafkaClusterPath } from '../infra/paths';

import '../../components/controls.css';
import '../infra/infra.css';

const SEARCH_DEBOUNCE_MS = 300;

/** Worst first: unreachable, waiting, unknown, up, disabled. */
const STATE_RANK: Readonly<Record<string, number>> = {
  down: 0,
  pending: 1,
  unknown: 2,
  up: 3,
  disabled: 4,
};

/** Whether a cluster has a problem the operator should look at first. */
export function clusterHasProblem(row: KafkaClusterRow): boolean {
  return (
    row.state === 'down' ||
    (row.partitions_offline ?? 0) > 0 ||
    (row.partitions_under_min_isr ?? 0) > 0 ||
    (row.brokers_expected !== null &&
      row.brokers_up !== null &&
      row.brokers_up < row.brokers_expected) ||
    row.controller_present === false ||
    (row.groups_stalled ?? 0) > 0 ||
    (row.groups_inactive_with_lag ?? 0) > 0 ||
    (row.topics_inflow_stopped ?? 0) > 0
  );
}

export function KafkaClustersPage() {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const navigate = useNavigate();
  const reason = useKafkaReason();
  const { state, set } = useUrlState(KafkaListQ);
  const canManage = useCan('integrations.manage');
  const now = useClock(10_000);
  const clusters = useKafkaClusters();
  const active = useActiveAlerts();
  const q = state.q === undefined ? undefined : String(state.q);

  const [typed, setTyped] = useState(q ?? '');
  useEffect(() => {
    const next = typed.trim();
    if (next === (q ?? '')) {
      return undefined;
    }
    const timer = window.setTimeout(() => {
      set({ q: next === '' ? undefined : untrusted(next) }, { replace: true });
    }, SEARCH_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
    };
  }, [typed, q, set]);

  const all = clusters.data?.data.clusters;
  const rows = useMemo(() => {
    const needle = q?.toLowerCase();
    const env = state.env === undefined || state.env === '' ? null : String(state.env);
    const out = (all ?? []).filter((row) => {
      if (needle !== undefined && !String(row.name).toLowerCase().includes(needle)) return false;
      if (env !== null && (row.env === null || String(row.env) !== env)) return false;
      switch (state.state) {
        case 'problem':
          return row.state !== 'up' && row.state !== 'disabled' ? true : clusterHasProblem(row);
        case 'up':
          return row.state === 'up';
        case 'disabled':
          return row.state === 'disabled';
        default:
          return true;
      }
    });
    return out.sort(
      (a, b) =>
        (STATE_RANK[a.state] ?? 2) - (STATE_RANK[b.state] ?? 2) ||
        Number(clusterHasProblem(b)) - Number(clusterHasProblem(a)) ||
        String(a.name).localeCompare(String(b.name)),
    );
  }, [all, q, state.env, state.state]);
  const alerts = useMemo(() => alertCounts(active.data, 'kafka_cluster'), [active.data]);

  const columns = useMemo(
    (): DataTableColumn<KafkaClusterRow>[] => [
      {
        id: 'state',
        header: t('infra:kafka.column.state'),
        value: (row) => row.state,
        width: 200,
        render: (row) => (
          <span className="infra-list-rows">
            <ClusterStateBadge
              state={row.state}
              {...(row.hint === null ? {} : { title: row.hint })}
            />
            {row.reason === null ? null : (
              <span className="infra-muted" data-testid="infra-kafka-reason">
                {reason(row.reason)}
              </span>
            )}
          </span>
        ),
      },
      {
        id: 'name',
        header: t('infra:kafka.column.name'),
        value: (row) => row.name,
        grow: 2,
        render: (row) => (
          <Link
            to={hrefWithState(kafkaClusterPath(row.entity_id), state)}
            data-testid="infra-kafka-link"
          >
            <SafeText value={row.name} />
          </Link>
        ),
      },
      {
        id: 'sources',
        header: t('infra:kafka.column.sources'),
        value: (row) => row.sources.join(','),
        width: 170,
        render: (row) => <Sources sources={row.sources} />,
      },
      {
        id: 'env',
        header: t('infra:kafka.column.env'),
        value: (row) => row.env,
        width: 100,
        render: (row) => <SafeText value={row.env} />,
      },
      {
        id: 'brokers',
        header: t('infra:kafka.column.brokers'),
        value: (row) => row.brokers_up,
        width: 100,
        align: 'end',
        render: (row) =>
          row.brokers_up === null ? (
            <span className="infra-muted">{MISSING_DASH}</span>
          ) : (
            <span
              className={
                row.brokers_expected !== null && row.brokers_up < row.brokers_expected
                  ? 'infra-bad'
                  : undefined
              }
              data-testid="infra-kafka-brokers"
            >
              {row.brokers_expected === null
                ? format.number(row.brokers_up)
                : t('infra:kafka.brokersOf', {
                    up: format.number(row.brokers_up),
                    expected: format.number(row.brokers_expected),
                  })}
            </span>
          ),
      },
      {
        id: 'offline',
        header: t('infra:kafka.column.offline'),
        value: (row) => row.partitions_offline,
        width: 96,
        align: 'end',
        render: (row) => (
          <span className={(row.partitions_offline ?? 0) > 0 ? 'infra-bad' : undefined}>
            {numberText(row.partitions_offline, format)}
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
          <span className={(row.partitions_under_replicated ?? 0) > 0 ? 'infra-warn' : undefined}>
            {numberText(row.partitions_under_replicated, format)}
          </span>
        ),
      },
      {
        id: 'inflow',
        header: t('infra:kafka.column.inflowStopped'),
        value: (row) => row.topics_inflow_stopped,
        width: 110,
        align: 'end',
        render: (row) => (
          <span className={(row.topics_inflow_stopped ?? 0) > 0 ? 'infra-bad' : undefined}>
            {numberText(row.topics_inflow_stopped, format)}
          </span>
        ),
      },
      {
        id: 'lag',
        header: t('infra:kafka.column.lag'),
        value: (row) => row.max_lag_seconds,
        width: 130,
        align: 'end',
        render: (row) => (
          <span className="infra-list-rows">
            <span>
              {row.max_lag_seconds === null
                ? MISSING_DASH
                : format.duration(row.max_lag_seconds * 1000)}
            </span>
            {(row.groups_stalled ?? 0) > 0 ? (
              <span className="infra-bad" data-testid="infra-kafka-stalled">
                {t('infra:kafka.groupsStalled', { count: row.groups_stalled ?? 0 })}
              </span>
            ) : null}
          </span>
        ),
      },
      {
        id: 'alerts',
        header: t('infra:kafka.column.alerts'),
        value: (row) => alerts.get(String(row.name))?.count ?? 0,
        width: 80,
        align: 'end',
        render: (row) => <AlertCount count={alerts.get(String(row.name))} />,
      },
      {
        id: 'poll',
        header: t('infra:kafka.column.lastPoll'),
        value: (row) => row.last_poll_at,
        width: 120,
        timeZone: false,
        render: (row) => <Ago iso={row.last_poll_at} now={now} />,
      },
    ],
    [t, format, reason, alerts, now, state],
  );

  const filtered =
    q !== undefined || state.state !== 'all' || (state.env !== undefined && state.env !== '');
  const screenState: 'loading' | 'error' | 'empty' | 'none' | 'ready' =
    all === undefined
      ? clusters.isError
        ? 'error'
        : 'loading'
      : rows.length > 0
        ? 'ready'
        : all.length > 0 || filtered
          ? 'none'
          : 'empty';

  return (
    <section
      className="infra"
      aria-labelledby="infra-kafka-title"
      data-testid="infra-kafka-page"
      data-state={screenState}
    >
      <PageHeader
        titleId="infra-kafka-title"
        title={t('infra:kafka.title')}
        description={t('infra:kafka.description')}
        meta={
          screenState === 'ready' ? (
            <span className="infra-muted" data-testid="infra-kafka-count">
              {t('infra:kafka.count', { count: rows.length })}
            </span>
          ) : undefined
        }
        actions={
          canManage ? (
            <Link
              to={integrationsTabPath('kafka')}
              className="control-button"
              data-testid="infra-kafka-register-link"
            >
              {t('infra:kafka.register')}
            </Link>
          ) : undefined
        }
      />
      <div className="infra-toolbar" role="search">
        <label className="infra-field">
          <span className="infra-field__label">{t('infra:kafka.search')}</span>
          <input
            className="infra-input"
            type="search"
            maxLength={256}
            value={typed}
            onChange={(event) => {
              setTyped(event.target.value);
            }}
            data-testid="infra-kafka-search"
          />
        </label>
        <label className="infra-field">
          <span className="infra-field__label">{t('infra:kafka.filter.state')}</span>
          <select
            className="infra-input"
            value={state.state}
            onChange={(event) => {
              set(
                { state: event.target.value as (typeof KAFKA_STATE_FILTERS)[number] },
                { replace: false },
              );
            }}
            data-testid="infra-kafka-state-filter"
          >
            {KAFKA_STATE_FILTERS.map((value) => (
              <option key={value} value={value}>
                {t(`infra:kafka.filter.${value}`)}
              </option>
            ))}
          </select>
        </label>
      </div>
      {clusters.data?.data.truncated ? (
        <Notice tone="warn">{t('infra:kafka.truncated')}</Notice>
      ) : null}
      {screenState === 'loading' ? (
        <LoadingState variant="table" />
      ) : screenState === 'error' ? (
        <ErrorState
          error={errorInfo(clusters.error)}
          onRetry={() => {
            void clusters.refetch();
          }}
          data-testid="infra-kafka-error"
        />
      ) : screenState === 'empty' ? (
        <EmptyState
          title={t('infra:kafka.empty.title')}
          description={t(
            canManage ? 'infra:kafka.empty.description' : 'infra:kafka.empty.descriptionViewer',
          )}
          actions={
            canManage
              ? [
                  {
                    label: t('infra:kafka.register'),
                    primary: true,
                    onClick: () => {
                      void navigate(integrationsTabPath('kafka'));
                    },
                    'data-testid': 'infra-kafka-empty-register',
                  },
                  {
                    label: t('infra:kafka.connectAws'),
                    onClick: () => {
                      void navigate(integrationsTabPath('aws'));
                    },
                    'data-testid': 'infra-kafka-empty-aws',
                  },
                ]
              : []
          }
          data-testid="infra-kafka-empty"
        />
      ) : screenState === 'none' ? (
        <EmptyState title={t('infra:kafka.none.title')} data-testid="infra-kafka-none" />
      ) : (
        <DataTable
          tableId="infra-kafka"
          caption={t('infra:kafka.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.entity_id}
          dataComplete={clusters.data?.data.truncated !== true}
          rowAttributes={(row) => ({
            'data-entity-id': row.entity_id,
            'data-state': row.state,
            'data-problem': String(clusterHasProblem(row)),
          })}
        />
      )}
    </section>
  );
}
