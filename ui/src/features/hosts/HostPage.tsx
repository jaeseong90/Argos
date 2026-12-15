// SPDX-License-Identifier: Apache-2.0
//
// One host `/hosts/:entityId` (docs/27 §4, ADR-0011 C-336, C-333): the header (state from the host
// agent and the EC2 facts together, sources, tags), the facts (environment, teams, aliases, CPU
// count, memory, uptime, operating system and agent version; for an EC2 instance its id, type,
// zone, state, the three status checks and scheduled events), the open alerts of its rules, the
// charts of the global range (host agent: CPU by state, load per CPU, memory, swap, disk busy and
// throughput, network, TCP connections; an EC2 instance without a host agent: the CloudWatch
// CPU, network, EBS and status checks), the filesystems (size, used, inodes), the watched
// processes (count, CPU, RSS), nginx status pages and the Java instances on the host (links to
// their APM pages). Every collected string renders as text (SafeText).
// ADR-0011 C-342~C-344: a host agent host also shows its settings (profile, desired and applied
// version, last sync, local policy), the agent's own health, top processes at a chosen time, HTTP
// checks and log sources configured against seen (HostAgentSections); the agent version carries
// an "Outdated" mark when Argos pins a newer collector.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { isApiError, errorInfo } from '../../api/errors';
import {
  HOSTS_REFRESH_MS,
  useEc2Instance,
  useHost,
  type Ec2Instance,
  type HostDetail,
} from '../../api/hosts';
import { instancePath } from '../../api/search';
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
import { HostQ } from '../../state/infraUrlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';
import { InfraCharts, type InfraChartSpec } from '../infra/charts';
import { AgentVersion } from '../infra/hostSettings';
import {
  Ago,
  alertsOf,
  Fact,
  hostHealth,
  HostHealthBadge,
  numberText,
  OpenAlerts,
  percentText,
  Sources,
  teamNamesOfTag,
  useActiveAlerts,
} from '../infra/parts';
import { HOSTS_PATH } from '../infra/paths';
import { hostLogsHref } from '../logs/links';

import { HostAgentSections } from './HostAgentSections';

import '../../components/controls.css';
import '../infra/infra.css';

/** Tags shown as their own facts, not in the tag list. */
const OWN_TAGS = new Set(['env', 'team', 'host']);

/** The EC2 status checks, in the order shown. */
const EC2_CHECKS = ['system', 'instance', 'ebs'] as const;

export function HostPage() {
  const { t } = useTranslation(['common', 'infra']);
  const navigate = useNavigate();
  const entityId = useEntityId();
  const { state } = useUrlState(HostQ);
  const query = useHost(entityId);
  const listHref = hrefWithState(HOSTS_PATH, state);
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
      aria-labelledby="infra-host-title"
      data-testid="infra-host-page"
      data-state={screenState}
      data-entity-id={entityId ?? undefined}
    >
      <Link className="infra-back" to={listHref} data-testid="infra-host-back">
        <span className="infra-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {t('infra:host.back')}
      </Link>
      {screenState === 'not_found' ? (
        <>
          <h1 id="infra-host-title" className="visually-hidden">
            {t('infra:host.notFound.title')}
          </h1>
          <EmptyState
            title={t('infra:host.notFound.title')}
            description={t('infra:host.notFound.description')}
            actions={[
              {
                label: t('infra:host.back'),
                primary: true,
                onClick: () => {
                  void navigate(listHref);
                },
              },
            ]}
            data-testid="infra-host-not-found"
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
          data-testid="infra-host-error"
        />
      ) : query.data === undefined ? null : (
        <HostBody detail={query.data} />
      )}
    </section>
  );
}

function HostBody({ detail }: { readonly detail: HostDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const { state } = useUrlState(HostQ);
  const now = useClock(10_000);
  const host = detail.host;
  const fromEc2 = host.sources.includes('ec2');
  const ec2Query = useEc2Instance(host.entity_id, fromEc2);
  const ec2 = ec2Query.data;
  const health = hostHealth(host, ec2);
  const active = useActiveAlerts();
  const names = useMemo(
    () => [String(host.name), ...detail.aliases.map((alias) => String(alias))],
    [host.name, detail.aliases],
  );
  const openAlerts = alertsOf(active.data, 'host', names);
  const teams = teamNamesOfTag(host.tags.team);
  const otherTags = Object.entries(host.tags).filter(([key]) => !OWN_TAGS.has(key));

  return (
    <>
      <PageHeader
        titleId="infra-host-title"
        title={<SafeText value={host.name} />}
        meta={
          <span className="infra-facts">
            <HostHealthBadge health={health} />
            <Sources sources={host.sources} />
          </span>
        }
        actions={
          // The host's lines on the Logs screen of every application and host (ADR-0011 C-340):
          // files, nginx logs and journal of its host agent, for the same range and environment.
          <Link
            to={hostLogsHref(host.entity_id, state)}
            className="control-button"
            data-testid="infra-host-logs"
          >
            {t('infra:host.viewLogs')}
          </Link>
        }
      />
      <Card compact data-testid="infra-host-facts">
        <dl className="infra-facts">
          <Fact label={t('infra:host.fact.env')} data-testid="infra-host-env">
            <SafeText value={host.env} />
          </Fact>
          <Fact label={t('infra:host.fact.team')} data-testid="infra-host-team">
            {teams.length === 0 ? MISSING_DASH : <SafeText value={teams.join(', ')} />}
          </Fact>
          {detail.aliases.length === 0 ? null : (
            <Fact label={t('infra:host.fact.aliases')} data-testid="infra-host-aliases">
              <SafeText value={detail.aliases.map(String).join(', ')} />
            </Fact>
          )}
          <Fact label={t('infra:host.fact.cpus')}>{numberText(detail.cpu_count, format)}</Fact>
          <Fact label={t('infra:host.fact.memory')}>
            {detail.memory_total_bytes === null
              ? MISSING_DASH
              : format.bytes(detail.memory_total_bytes)}
          </Fact>
          <Fact label={t('infra:host.fact.uptime')}>
            {detail.uptime_seconds === null
              ? MISSING_DASH
              : format.duration(detail.uptime_seconds * 1000)}
          </Fact>
          {detail.agent === null ? (
            <Fact label={t('infra:host.fact.agent')} data-testid="infra-host-agent">
              <span className="infra-muted">{t('infra:host.noAgent')}</span>
            </Fact>
          ) : (
            <>
              <Fact label={t('infra:host.fact.os')}>
                <SafeText value={detail.agent.os} />
              </Fact>
              <Fact label={t('infra:host.fact.agent')} data-testid="infra-host-agent">
                <AgentVersion
                  outdated={detail.agent.agent_outdated}
                  expected={detail.agent.expected_version}
                >
                  <SafeText value={detail.agent.agent_version} />
                </AgentVersion>{' '}
                {detail.agent.state === 'retired' ? (
                  <span className="infra-muted">{t('infra:host.retired')}</span>
                ) : null}
              </Fact>
              <Fact label={t('infra:host.fact.lastReport')}>
                <Ago iso={detail.agent.last_report} now={now} />
              </Fact>
            </>
          )}
        </dl>
        {otherTags.length === 0 ? null : (
          <p className="infra-tags" data-testid="infra-host-tags">
            {otherTags.map(([key, value]) => (
              <span key={key} className="infra-source">
                <SafeText value={key} />: <SafeText value={value} />
              </span>
            ))}
          </p>
        )}
      </Card>
      {fromEc2 ? <Ec2Facts query={ec2Query} instance={ec2} now={now} /> : null}
      <Card compact title={t('infra:host.now.title')} data-testid="infra-host-now">
        <dl className="infra-facts">
          <Fact label={t('infra:hosts.column.cpu')} data-testid="infra-host-cpu">
            {percentText(host.cpu_utilization, format)}
          </Fact>
          <Fact label={t('infra:hosts.column.memory')} data-testid="infra-host-memory">
            {percentText(host.memory_utilization, format)}
          </Fact>
          <Fact label={t('infra:host.fact.swap')}>
            {percentText(detail.swap_utilization, format)}
          </Fact>
          <Fact label={t('infra:hosts.column.disk')} data-testid="infra-host-disk">
            {percentText(host.disk_max_utilization, format)}
          </Fact>
          <Fact label={t('infra:hosts.column.load')}>
            {numberText(host.load_5m_per_cpu, format, 2)}
          </Fact>
        </dl>
      </Card>
      <Card compact title={t('infra:alerts.title')} data-testid="infra-host-alerts">
        <OpenAlerts alerts={openAlerts} now={now} />
      </Card>
      <HostCharts detail={detail} />
      <Filesystems detail={detail} />
      <Processes detail={detail} />
      {detail.agent === null ? null : (
        // ADR-0011 C-342~C-344: settings, the agent's own health, top processes, HTTP checks
        // and log sources of a host agent host.
        <HostAgentSections entityId={host.entity_id} agent={detail.agent} now={now} />
      )}
      <Nginx detail={detail} now={now} />
      <Instances detail={detail} />
    </>
  );
}

function Ec2Facts({
  query,
  instance,
  now,
}: {
  readonly query: { readonly isPending: boolean; readonly isError: boolean };
  readonly instance: Ec2Instance | undefined;
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  return (
    <Card compact title={t('infra:host.ec2.title')} data-testid="infra-host-ec2">
      {instance === undefined ? (
        query.isError ? (
          <p className="infra-muted" data-testid="infra-host-ec2-missing">
            {t('infra:host.ec2.missing')}
          </p>
        ) : (
          <LoadingState variant="block" />
        )
      ) : (
        <>
          <dl className="infra-facts">
            <Fact label={t('infra:host.ec2.instanceId')} data-testid="infra-host-ec2-id">
              <SafeText value={instance.instance_id} mono />
            </Fact>
            <Fact label={t('infra:host.ec2.type')}>
              <SafeText value={instance.instance_type} />
            </Fact>
            <Fact label={t('infra:host.ec2.zone')}>
              <SafeText value={instance.availability_zone ?? instance.region} />
            </Fact>
            <Fact label={t('infra:host.ec2.state')} data-testid="infra-host-ec2-state">
              <SafeText value={instance.state} />
            </Fact>
            <Fact label={t('infra:host.ec2.checks')} data-testid="infra-host-ec2-checks">
              <span className="infra-tags">
                {EC2_CHECKS.map((check) => {
                  const value = instance.status_checks[check];
                  const bad = value !== null && String(value) === 'impaired';
                  return (
                    <span
                      key={check}
                      className={bad ? 'infra-source infra-bad' : 'infra-source'}
                      data-check={check}
                      data-impaired={String(bad)}
                    >
                      {t(`infra:host.ec2.check.${check}`)}:{' '}
                      {value === null ? MISSING_DASH : <SafeText value={value} />}
                    </span>
                  );
                })}
              </span>
            </Fact>
            <Fact label={t('infra:host.ec2.seen')}>
              <Ago iso={instance.seen_at} now={now} />
            </Fact>
          </dl>
          {instance.scheduled_events.length === 0 ? null : (
            <div data-testid="infra-host-ec2-events">
              <h3 className="infra-field__label">{t('infra:host.ec2.events')}</h3>
              <ul className="infra-steps">
                {instance.scheduled_events.map((event, index) => (
                  <li key={`${event.code}-${String(index)}`} className="infra-warn">
                    <SafeText value={event.code} mono />
                    {event.not_before === null
                      ? null
                      : ` ${t('infra:host.ec2.notBefore', {
                          time: format.dateTime(Date.parse(event.not_before)),
                        })}`}
                    {event.description === null ? null : (
                      <span className="infra-muted">
                        {' '}
                        <SafeText value={event.description} />
                      </span>
                    )}
                  </li>
                ))}
              </ul>
            </div>
          )}
        </>
      )}
    </Card>
  );
}

function HostCharts({ detail }: { readonly detail: HostDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const time = useTimeRange();
  const range = useMemo(
    () => ({ from: time.queryRange.from, to: time.queryRange.to }),
    [time.queryRange.from, time.queryRange.to],
  );
  const name = String(detail.host.name);
  const filters = useMemo(() => ({ host: [name] }), [name]);
  const agent = detail.host.sources.includes('host_agent') || detail.agent !== null;
  const specs = useMemo((): InfraChartSpec[] => {
    if (agent) {
      return [
        {
          id: 'cpu',
          title: t('infra:host.chart.cpu'),
          metric: 'host_cpu_state_percent',
          unit: 'percent',
          groupBy: 'state',
          hide: ['idle'],
          time: 'avg',
          space: 'avg',
        },
        {
          id: 'load',
          title: t('infra:host.chart.load'),
          metric: 'host_load_5m_per_cpu',
          unit: 'none',
          time: 'avg',
          space: 'max',
        },
        {
          id: 'memory',
          title: t('infra:host.chart.memory'),
          metric: 'host_memory_utilization',
          unit: 'percent',
          time: 'avg',
          space: 'max',
        },
        {
          id: 'swap',
          title: t('infra:host.chart.swap'),
          metric: 'host_swap_utilization',
          unit: 'percent',
          time: 'avg',
          space: 'max',
        },
        {
          id: 'disk_busy',
          title: t('infra:host.chart.diskBusy'),
          metric: 'host_disk_busy_percent',
          unit: 'percent',
          groupBy: 'disk_device',
          time: 'avg',
          space: 'max',
        },
        {
          id: 'disk_read',
          title: t('infra:host.chart.diskRead'),
          metric: 'host_disk_read_bytes',
          unit: 'bytes',
          groupBy: 'disk_device',
          time: 'sum',
          space: 'sum',
        },
        {
          id: 'disk_write',
          title: t('infra:host.chart.diskWrite'),
          metric: 'host_disk_write_bytes',
          unit: 'bytes',
          groupBy: 'disk_device',
          time: 'sum',
          space: 'sum',
        },
        {
          id: 'net_in',
          title: t('infra:host.chart.netIn'),
          metric: 'host_network_receive_bytes',
          unit: 'bytes',
          groupBy: 'net_interface',
          time: 'sum',
          space: 'sum',
        },
        {
          id: 'net_out',
          title: t('infra:host.chart.netOut'),
          metric: 'host_network_transmit_bytes',
          unit: 'bytes',
          groupBy: 'net_interface',
          time: 'sum',
          space: 'sum',
        },
        {
          id: 'tcp',
          title: t('infra:host.chart.tcp'),
          metric: 'host_tcp_connections',
          unit: 'count',
          groupBy: 'state',
          time: 'avg',
          space: 'sum',
        },
      ];
    }
    return [
      {
        id: 'ec2_cpu',
        title: t('infra:host.chart.cpu'),
        metric: 'aws_ec2_cpu_utilization',
        unit: 'percent',
        time: 'avg',
        space: 'avg',
      },
      {
        id: 'ec2_status',
        title: t('infra:host.chart.statusCheck'),
        metric: 'aws_ec2_status_check_failed',
        unit: 'count',
        time: 'max',
        space: 'max',
      },
      {
        id: 'ec2_net_in',
        title: t('infra:host.chart.netIn'),
        metric: 'aws_ec2_network_in_bytes',
        unit: 'bytesPerSecond',
        time: 'avg',
        space: 'sum',
      },
      {
        id: 'ec2_net_out',
        title: t('infra:host.chart.netOut'),
        metric: 'aws_ec2_network_out_bytes',
        unit: 'bytesPerSecond',
        time: 'avg',
        space: 'sum',
      },
      {
        id: 'ec2_ebs_read',
        title: t('infra:host.chart.diskRead'),
        metric: 'aws_ec2_ebs_read_bytes',
        unit: 'bytesPerSecond',
        time: 'avg',
        space: 'sum',
      },
      {
        id: 'ec2_ebs_write',
        title: t('infra:host.chart.diskWrite'),
        metric: 'aws_ec2_ebs_write_bytes',
        unit: 'bytesPerSecond',
        time: 'avg',
        space: 'sum',
      },
    ];
  }, [agent, t]);
  return (
    <InfraCharts
      specs={specs}
      filters={filters}
      range={range}
      {...(time.live ? { refetchMs: HOSTS_REFRESH_MS } : {})}
      syncKey={`infra-host-${detail.host.entity_id}`}
      data-testid="infra-host-charts"
    />
  );
}

function Filesystems({ detail }: { readonly detail: HostDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  type Row = HostDetail['filesystems'][number];
  const columns = useMemo(
    (): DataTableColumn<Row>[] => [
      {
        id: 'mount',
        header: t('infra:host.fs.mount'),
        value: (row) => row.mountpoint,
        grow: 2,
        mono: true,
        render: (row) => <SafeText value={row.mountpoint} mono />,
      },
      {
        id: 'size',
        header: t('infra:host.fs.size'),
        value: (row) => row.size_bytes,
        kind: 'bytes',
        width: 100,
      },
      {
        id: 'used',
        header: t('infra:host.fs.used'),
        value: (row) => row.utilization,
        width: 100,
        align: 'end',
        render: (row) => (
          <span
            className={
              (row.utilization ?? 0) >= 95
                ? 'infra-bad'
                : (row.utilization ?? 0) >= 85
                  ? 'infra-warn'
                  : undefined
            }
          >
            {percentText(row.utilization, format)}
          </span>
        ),
      },
      {
        id: 'inodes',
        header: t('infra:host.fs.inodes'),
        value: (row) => row.inodes_utilization,
        width: 100,
        align: 'end',
        render: (row) => (
          <span className={(row.inodes_utilization ?? 0) >= 85 ? 'infra-warn' : undefined}>
            {percentText(row.inodes_utilization, format)}
          </span>
        ),
      },
    ],
    [t, format],
  );
  return (
    <Card compact flush title={t('infra:host.fs.title')} data-testid="infra-host-filesystems">
      {detail.filesystems.length === 0 ? (
        <p className="infra-muted infra-card-note">{t('infra:host.fs.none')}</p>
      ) : (
        <DataTable
          tableId="infra-host-filesystems"
          caption={t('infra:host.fs.title')}
          columns={columns}
          rows={detail.filesystems}
          rowKey={(row) => String(row.mountpoint)}
          dataComplete
          rowAttributes={(row) => ({ 'data-mount': String(row.mountpoint) })}
        />
      )}
    </Card>
  );
}

function Processes({ detail }: { readonly detail: HostDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  type Row = HostDetail['processes'][number];
  const columns = useMemo(
    (): DataTableColumn<Row>[] => [
      {
        id: 'process',
        header: t('infra:host.process.name'),
        value: (row) => row.process,
        grow: 2,
        render: (row) => <SafeText value={row.process} mono />,
      },
      {
        id: 'count',
        header: t('infra:host.process.count'),
        value: (row) => row.count,
        width: 90,
        align: 'end',
        render: (row) =>
          row.count === 0 ? (
            <span className="infra-bad" data-testid="infra-process-missing">
              {t('infra:host.process.notRunning')}
            </span>
          ) : (
            numberText(row.count, format)
          ),
      },
      {
        id: 'cpu',
        header: t('infra:host.process.cpu'),
        value: (row) => row.cpu_percent,
        width: 90,
        align: 'end',
        render: (row) => percentText(row.cpu_percent, format),
      },
      {
        id: 'rss',
        header: t('infra:host.process.rss'),
        value: (row) => row.memory_rss_bytes,
        kind: 'bytes',
        width: 100,
      },
    ],
    [t, format],
  );
  return (
    <Card compact flush title={t('infra:host.process.title')} data-testid="infra-host-processes">
      {detail.processes.length === 0 ? (
        <p className="infra-muted infra-card-note">{t('infra:host.process.none')}</p>
      ) : (
        <DataTable
          tableId="infra-host-processes"
          caption={t('infra:host.process.title')}
          columns={columns}
          rows={detail.processes}
          rowKey={(row) => String(row.process)}
          dataComplete
          rowAttributes={(row) => ({ 'data-process': String(row.process) })}
        />
      )}
    </Card>
  );
}

function Nginx({ detail, now }: { readonly detail: HostDetail; readonly now: number }) {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  if (detail.nginx.length === 0) {
    return null;
  }
  return (
    <Card compact title={t('infra:host.nginx.title')} data-testid="infra-host-nginx">
      <ul className="infra-steps">
        {detail.nginx.map((row) => (
          <li key={String(row.endpoint)} data-testid="infra-host-nginx-row" data-up={row.up ?? ''}>
            <SafeText value={row.endpoint} mono />
            {row.up === 1 ? (
              <span>{t('infra:host.nginx.up')}</span>
            ) : (
              <span className="infra-bad">{t('infra:host.nginx.down')}</span>
            )}
            <span className="infra-muted">
              {t('infra:host.nginx.active', {
                count: row.connections_active ?? 0,
                value: numberText(row.connections_active, format),
              })}
            </span>
            <Ago iso={row.last_seen} now={now} />
          </li>
        ))}
      </ul>
    </Card>
  );
}

function Instances({ detail }: { readonly detail: HostDetail }) {
  const { t } = useTranslation(['common', 'infra']);
  return (
    <Card compact title={t('infra:host.instances.title')} data-testid="infra-host-instances">
      {detail.instances.length === 0 ? (
        <p className="infra-muted">{t('infra:host.instances.none')}</p>
      ) : (
        <ul className="infra-steps">
          {detail.instances.map((instance) => (
            <li key={instance.entity_id} data-testid="infra-host-instance">
              {instance.app_id === null || instance.instance_id === null ? (
                <SafeText value={instance.name} />
              ) : (
                <Link
                  to={instancePath(instance.app_id, instance.instance_id)}
                  data-testid="infra-host-instance-link"
                >
                  <SafeText value={instance.name} />
                </Link>
              )}
            </li>
          ))}
        </ul>
      )}
    </Card>
  );
}
