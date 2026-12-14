// SPDX-License-Identifier: Apache-2.0
//
// Small parts shared by the host and Kafka screens (docs/27 §4, ADR-0011 C-335~C-337): the state
// badges of a host (host agent, EC2 state and status checks together) and of a Kafka cluster (one
// vocabulary with a coloured dot and a word, never colour alone, docs/15 §6.4), the sources of an
// entity in words, relative times with the exact time as a hint, the open alerts of the entities
// (the active alerts of `GET /overview/alerts` matched by the alert's group: `host` for host rules,
// `kafka_cluster` for Kafka and MSK rules, docs/27 §2.3) and a read's loading / error / data
// states. Collected names render through SafeText only.
import { useQuery, type UseQueryResult } from '@tanstack/react-query';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { listActiveAlerts, type AlertEventItem } from '../../api/alerts';
import { errorInfo } from '../../api/errors';
import type { Ec2Instance, HostRow } from '../../api/hosts';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { MISSING_DASH } from '../../utils/missing';

import '../../components/badges.css';

export type InfraTone = 'up' | 'stale' | 'down' | 'warn' | 'unknown';

export function InfraBadge({
  tone,
  label,
  state,
  title,
  'data-testid': testId,
}: {
  readonly tone: InfraTone;
  readonly label: string;
  readonly state: string;
  readonly title?: string;
  readonly 'data-testid'?: string;
}) {
  return (
    <span
      className={`status-badge status-badge--${tone}`}
      data-state={state}
      data-testid={testId}
      title={title}
    >
      <span className="status-badge__dot" aria-hidden="true" />
      {label}
    </span>
  );
}

/** A host's state as one word: the host agent first, else the EC2 instance. */
export type HostHealth =
  | 'up'
  | 'down'
  | 'impaired'
  | 'retired'
  | 'running'
  | 'stopped'
  | 'starting'
  | 'terminated'
  | 'unknown';

const HOST_HEALTH_TONE: Readonly<Record<HostHealth, InfraTone>> = {
  up: 'up',
  down: 'down',
  impaired: 'down',
  retired: 'unknown',
  running: 'up',
  stopped: 'unknown',
  starting: 'stale',
  terminated: 'unknown',
  unknown: 'unknown',
};

/** Worst first: the list's status sort and the summary counts follow it. */
export const HOST_HEALTH_ORDER: readonly HostHealth[] = [
  'down',
  'impaired',
  'starting',
  'unknown',
  'stopped',
  'up',
  'running',
  'retired',
  'terminated',
];

function impaired(ec2: Ec2Instance | null | undefined): boolean {
  if (ec2 === null || ec2 === undefined) {
    return false;
  }
  const checks = ec2.status_checks;
  return [checks.system, checks.instance, checks.ebs].some(
    (value) => value !== null && String(value) === 'impaired',
  );
}

/**
 * A host's health from the host agent (`host_agent_up`) and the EC2 facts: a host agent that
 * stopped reporting is down; a failed EC2 status check is "status check failed" even while the
 * agent reports; without a host agent the EC2 state speaks (running, stopped, starting or
 * stopping, terminated).
 */
export function hostHealth(
  row: Pick<HostRow, 'status'>,
  ec2: Ec2Instance | null | undefined,
): HostHealth {
  if (row.status === 'down') {
    return 'down';
  }
  if (impaired(ec2) && ec2?.state === 'running') {
    return 'impaired';
  }
  if (row.status === 'up') {
    return 'up';
  }
  if (ec2 !== null && ec2 !== undefined) {
    switch (ec2.state) {
      case 'running':
        return 'running';
      case 'stopped':
        return 'stopped';
      case 'pending':
      case 'stopping':
      case 'shutting-down':
        return 'starting';
      case 'terminated':
      case 'archived':
        return 'terminated';
      default:
        return 'unknown';
    }
  }
  return row.status === 'retired' ? 'retired' : 'unknown';
}

export function HostHealthBadge({
  health,
  'data-testid': testId = 'infra-host-health',
}: {
  readonly health: HostHealth;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'infra']);
  return (
    <InfraBadge
      tone={HOST_HEALTH_TONE[health]}
      label={t(`infra:host.health.${health}`)}
      state={health}
      data-testid={testId}
    />
  );
}

const CLUSTER_TONE: Readonly<Record<string, InfraTone>> = {
  up: 'up',
  down: 'down',
  pending: 'stale',
  unknown: 'unknown',
  disabled: 'unknown',
};

const CLUSTER_STATES = ['up', 'down', 'pending', 'unknown', 'disabled'] as const;

/** A Kafka cluster's state: Up, Unreachable, Waiting for the first poll, Unknown, Disabled. */
export function ClusterStateBadge({
  state,
  title,
  'data-testid': testId = 'infra-kafka-state',
}: {
  readonly state: string;
  readonly title?: string;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const known = (CLUSTER_STATES as readonly string[]).includes(state) ? state : 'unknown';
  return (
    <InfraBadge
      tone={CLUSTER_TONE[known] ?? 'unknown'}
      label={t(`infra:kafka.state.${known as (typeof CLUSTER_STATES)[number]}`)}
      state={state}
      data-testid={testId}
      {...(title === undefined ? {} : { title })}
    />
  );
}

const SOURCE_KEYS = {
  host_agent: 'infra:source.host_agent',
  ec2: 'infra:source.ec2',
  java_agent: 'infra:source.java_agent',
  admin_client: 'infra:source.admin_client',
  cloudwatch: 'infra:source.cloudwatch',
} as const;

/** The sources of an entity in words (an unknown source shown as its code). */
export function Sources({
  sources,
  'data-testid': testId = 'infra-sources',
}: {
  readonly sources: readonly string[];
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'infra']);
  if (sources.length === 0) {
    return <span className="infra-muted">{MISSING_DASH}</span>;
  }
  return (
    <span className="infra-sources" data-testid={testId}>
      {sources.map((source) => (
        <span key={source} className="infra-source" data-source={source}>
          {source in SOURCE_KEYS ? t(SOURCE_KEYS[source as keyof typeof SOURCE_KEYS]) : source}
        </span>
      ))}
    </span>
  );
}

/** A time as "3 minutes ago" with the exact time as a hint, or a dash. */
export function Ago({
  iso,
  now,
  'data-testid': testId,
}: {
  readonly iso: string | null | undefined;
  readonly now: number;
  readonly 'data-testid'?: string;
}) {
  const format = useFormat();
  const ms = iso === null || iso === undefined ? Number.NaN : Date.parse(iso);
  if (Number.isNaN(ms)) {
    return <span className="infra-muted">{MISSING_DASH}</span>;
  }
  return (
    <time
      dateTime={new Date(ms).toISOString()}
      title={format.dateTimeWithOffset(ms)}
      data-testid={testId}
    >
      {format.relative(ms, now)}
    </time>
  );
}

/** A fact of a header: label and value. */
export function Fact({
  label,
  children,
  'data-testid': testId,
}: {
  readonly label: string;
  readonly children: ReactNode;
  readonly 'data-testid'?: string;
}) {
  return (
    <div className="infra-fact" data-testid={testId}>
      <dt>{label}</dt>
      <dd>{children}</dd>
    </div>
  );
}

/** Suffix of the error state's test id under a ReadState test id. */
const ERROR_SUFFIX = '-error';

/** The state of one read: children with data; else loading, or the error with retry. */
export function ReadState<T>({
  query,
  children,
  variant = 'block',
  'data-testid': testId,
}: {
  readonly query: UseQueryResult<T>;
  readonly children: (data: T) => ReactNode;
  readonly variant?: 'block' | 'table' | 'chart';
  readonly 'data-testid'?: string;
}) {
  if (query.data !== undefined) {
    return <>{children(query.data)}</>;
  }
  if (query.isError) {
    const errorProps = testId === undefined ? {} : { 'data-testid': testId + ERROR_SUFFIX };
    return (
      <ErrorState
        error={errorInfo(query.error)}
        onRetry={() => {
          void query.refetch();
        }}
        {...errorProps}
      />
    );
  }
  return <LoadingState variant={variant} />;
}

// ---------------------------------------------------------------------------------------------
// Open alerts
// ---------------------------------------------------------------------------------------------

/** The group key of the alert rules of an entity kind (docs/27 §2.3). */
export type AlertGroupKey = 'host' | 'kafka_cluster';

/** The active alerts of every application and of the server (the infrastructure rules too). */
export function useActiveAlerts(): UseQueryResult<readonly AlertEventItem[]> {
  return useQuery({
    queryKey: ['infra', 'active-alerts'] as const,
    queryFn: async ({ signal }) => (await listActiveAlerts(null, signal)).data,
    refetchInterval: 30_000,
    refetchIntervalInBackground: false,
  });
}

/** The active alerts whose group names `value` under `key` (a host or a cluster by name). */
export function alertsOf(
  alerts: readonly AlertEventItem[] | undefined,
  key: AlertGroupKey,
  names: readonly string[],
): AlertEventItem[] {
  if (alerts === undefined || names.length === 0) {
    return [];
  }
  const wanted = new Set(names);
  return alerts.filter((alert) => {
    const value = alert.group?.[key];
    return value !== undefined && wanted.has(String(value));
  });
}

/** The number of open alerts by group value (one request for a whole list). */
export function alertCounts(
  alerts: readonly AlertEventItem[] | undefined,
  key: AlertGroupKey,
): ReadonlyMap<string, { readonly count: number; readonly critical: number }> {
  const out = new Map<string, { count: number; critical: number }>();
  for (const alert of alerts ?? []) {
    const value = alert.group?.[key];
    if (value === undefined) continue;
    const name = String(value);
    const entry = out.get(name) ?? { count: 0, critical: 0 };
    entry.count += 1;
    if (alert.severity === 'critical') entry.critical += 1;
    out.set(name, entry);
  }
  return out;
}

/** The open alert count of a row: critical in red, a dash for none. */
export function AlertCount({
  count,
}: {
  readonly count: { readonly count: number; readonly critical: number } | undefined;
}) {
  const { t } = useTranslation(['common', 'infra']);
  if (count === undefined || count.count === 0) {
    return <span className="infra-muted">{MISSING_DASH}</span>;
  }
  return (
    <span
      className={count.critical > 0 ? 'infra-alerts infra-alerts--critical' : 'infra-alerts'}
      data-testid="infra-alert-count"
      title={t('infra:alerts.countTitle', { count: count.count, critical: count.critical })}
    >
      {count.count}
    </span>
  );
}

/** The open alerts of one entity: rule, severity, since when, group values; links to the alert. */
export function OpenAlerts({
  alerts,
  now,
  'data-testid': testId = 'infra-open-alerts',
}: {
  readonly alerts: readonly AlertEventItem[];
  readonly now: number;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'infra']);
  if (alerts.length === 0) {
    return (
      <p className="infra-muted" data-testid={`${testId}-none`}>
        {t('infra:alerts.none')}
      </p>
    );
  }
  return (
    <ul className="infra-alert-list" data-testid={testId}>
      {alerts.map((alert) => (
        <li
          key={alert.event_id}
          className="infra-alert-list__item"
          data-severity={alert.severity}
          data-testid={`${testId}-item`}
        >
          <span className={`infra-severity infra-severity--${alert.severity}`}>
            {t(`infra:alerts.severity.${alert.severity}`)}
          </span>
          <Link
            to={`/alerts?alert=${encodeURIComponent(alert.event_id)}`}
            data-testid={`${testId}-link`}
          >
            <SafeText value={alert.rule.name} />
          </Link>
          {alert.group === null ? null : (
            <span className="infra-muted infra-alert-list__group">
              {Object.entries(alert.group).map(([key, value]) => (
                <span key={key} className="infra-alert-list__pair">
                  <SafeText value={key} />=<SafeText value={value} />
                </span>
              ))}
            </span>
          )}
          <span className="infra-muted">
            {alert.state === 'ACKED' ? t('infra:alerts.acked') : t('infra:alerts.firing')}{' '}
            <Ago iso={alert.ts} now={now} />
          </span>
        </li>
      ))}
    </ul>
  );
}

/** A percentage (0..100) with its unit, or a dash. */
export function percentText(
  value: number | null | undefined,
  format: { readonly number: (value: number, digits?: number) => string },
): string {
  return value === null || value === undefined || Number.isNaN(value)
    ? MISSING_DASH
    : `${format.number(value, 1)}%`;
}

/** A number with fraction digits, or a dash. */
export function numberText(
  value: number | null | undefined,
  format: { readonly number: (value: number, digits?: number) => string },
  digits = 0,
): string {
  return value === null || value === undefined || Number.isNaN(value)
    ? MISSING_DASH
    : format.number(value, digits);
}

/** The team names of a host's `team` tag (several teams joined with ", "). */
export function teamNamesOfTag(value: string | null | undefined): string[] {
  if (value === undefined || value === null) {
    return [];
  }
  return value
    .split(',')
    .map((name) => name.trim())
    .filter((name) => name !== '');
}

/** The team names of the top bar's team filter, or null for every team. */
export function teamFilterNames(
  param: string | undefined,
  teams: readonly { readonly id: string; readonly name: string; readonly mine: boolean }[],
): readonly string[] | null {
  if (param === undefined) {
    return null;
  }
  const names =
    param === 'mine'
      ? teams.filter((team) => team.mine).map((team) => team.name)
      : teams.filter((team) => team.id === param).map((team) => team.name);
  return names.length === 0 ? null : names;
}

/**
 * A Kafka reason code (docs/27 §3.2) in words with the server's English hint: the UI's own text
 * for the codes it knows, else the code itself.
 */
export function useKafkaReason(): (code: string | null | undefined) => string | null {
  const { t, i18n } = useTranslation(['common', 'infra']);
  return (code) => {
    if (code === null || code === undefined || code === '') {
      return null;
    }
    const key = `infra:reason.${code}`;
    return i18n.exists(key) ? t(key as never) : code;
  };
}
