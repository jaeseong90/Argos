// SPDX-License-Identifier: Apache-2.0
//
// The host agent sections of a host page (docs/27 §3.3.11~§3.3.13, ADR-0011 C-342~C-344):
//
//   - Settings: the collection profile and where it comes from (assigned, the token's default,
//     the built-in Default), the version Argos wants against the one the host applied and the one
//     its exports carry, the last sync and status report, the host's reason for refusing a
//     version, and the host's local policy as the host reported it (what remote settings may turn
//     on, the log roots, the capabilities: `caps=none` on Amazon Linux 2).
//   - Agent health: the agent's own queues (fill), what it gave up sending and what its receivers
//     refused in the last hour, its memory and uptime.
//   - Top processes at a chosen time (now by default), by CPU or memory: executable names only,
//     never a pid, command line or owner.
//   - HTTP checks: up or down, the last status and duration, since when (names only, never the
//     URL, which never leaves the host).
//   - Log sources: the sources of the applied settings against the lines Argos received in 24
//     hours, with the last line and the lines of the last hour; a configured source that went
//     silent or was never seen stands out.
//
// Every collected string (process, check, exporter, source and file names, the host's reason and
// policy values) renders as text through SafeText.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  HOST_PROCESSES_KEPT_DAYS,
  useHostAgentHealth,
  useHostChecks,
  useHostLogSources,
  useHostProcesses,
  type HostAgentFacts,
  type HostAgentQueue,
  type HostHttpCheck,
  type HostLogSource,
  type HostProcessSort,
  type HostTopProcess,
} from '../../api/hosts';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { Hint } from '../../components/Hint';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { type Formatter, useFormat } from '../../i18n/format';
import { parseDateTimeLocalValue, toDateTimeLocalValue } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';
import { AgentVersion, RejectReason, SettingsState } from '../infra/hostSettings';
import { Ago, Fact, InfraBadge, numberText, percentText, ReadState } from '../infra/parts';

import './hostAgent.css';

/** A queue this full is a warning (the template host_agent_log_queue_filling warns at 80%). */
const QUEUE_WARN_PERCENT = 80;
const DAY_MS = 86_400_000;

/** The host agent sections, for a host with a host agent. */
export function HostAgentSections({
  entityId,
  agent,
  now,
}: {
  readonly entityId: string;
  readonly agent: HostAgentFacts;
  readonly now: number;
}) {
  return (
    <>
      <SettingsCard agent={agent} now={now} />
      <AgentHealthCard entityId={entityId} />
      <TopProcessesCard entityId={entityId} now={now} />
      <HttpChecksCard entityId={entityId} now={now} />
      <LogSourcesCard entityId={entityId} now={now} />
    </>
  );
}

// ---------------------------------------------------------------------------------------------
// Settings
// ---------------------------------------------------------------------------------------------

function SettingsCard({ agent, now }: { readonly agent: HostAgentFacts; readonly now: number }) {
  const { t } = useTranslation(['infra']);
  const settings = agent.settings;
  const policy = Object.entries(settings?.policy ?? {});
  const mode = settings?.mode ?? settings?.reported_mode ?? null;
  return (
    <Card compact title={t('infra:host.settings.title')} data-testid="infra-host-settings">
      {settings === null ? (
        <p className="infra-muted" data-testid="infra-host-settings-none">
          {t('infra:host.settings.none')}
        </p>
      ) : (
        <>
          <dl className="infra-facts">
            <Fact
              label={t('infra:host.settings.profile')}
              data-testid="infra-host-settings-profile"
            >
              <SafeText value={settings.profile_name} />{' '}
              <span className="infra-muted" data-testid="infra-host-settings-source">
                ({t(`infra:host.settings.source.${settings.profile_source}`)})
              </span>
            </Fact>
            <Fact label={t('infra:host.settings.stateLabel')}>
              <SettingsState settings={settings} />
            </Fact>
            <Fact
              label={t('infra:host.settings.desired')}
              data-testid="infra-host-settings-desired"
            >
              {t('infra:host.settings.versionValue', { version: settings.desired_version })}
            </Fact>
            <Fact
              label={t('infra:host.settings.applied')}
              data-testid="infra-host-settings-applied"
            >
              {settings.applied_version === 0
                ? t('infra:host.settings.appliedNone')
                : t('infra:host.settings.versionValue', { version: settings.applied_version })}
            </Fact>
            <Fact
              label={t('infra:host.settings.reported')}
              data-testid="infra-host-settings-reported"
            >
              {settings.reported_version === null
                ? MISSING_DASH
                : t('infra:host.settings.versionValue', { version: settings.reported_version })}
            </Fact>
            <Fact label={t('infra:host.settings.mode')} data-testid="infra-host-settings-mode">
              {mode === 'remote' || mode === 'local'
                ? t(`infra:host.settings.modeValue.${mode}`)
                : MISSING_DASH}
            </Fact>
            <Fact label={t('infra:host.settings.lastSync')} data-testid="infra-host-settings-sync">
              <Ago iso={settings.last_sync} now={now} />
            </Fact>
            <Fact label={t('infra:host.settings.lastStatus')}>
              <Ago iso={settings.last_status} now={now} />
            </Fact>
            <Fact label={t('infra:host.settings.syncVersion')}>
              <SafeText value={settings.sync_version} mono />
            </Fact>
            <Fact label={t('infra:host.fact.agent')} data-testid="infra-host-settings-agent">
              <AgentVersion outdated={agent.agent_outdated} expected={agent.expected_version}>
                <SafeText value={agent.agent_version} mono />
              </AgentVersion>
            </Fact>
          </dl>
          {settings.sync_state === 'rejected' && settings.reason !== null ? (
            <p className="infra-bad" data-testid="infra-host-settings-rejected-detail">
              <RejectReason>
                <SafeText value={settings.reason} maxLines={4} />
              </RejectReason>
            </p>
          ) : null}
          {settings.sync_state === 'never' && mode !== 'local' ? (
            <p className="infra-muted" data-testid="infra-host-settings-never">
              {t('infra:host.settings.neverHelp')}
            </p>
          ) : null}
          <h3 className="infra-field__label">{t('infra:host.settings.policy')}</h3>
          {policy.length === 0 ? (
            <p className="infra-muted" data-testid="infra-host-settings-policy-none">
              {t('infra:host.settings.policyNone')}
            </p>
          ) : (
            <p className="infra-tags" data-testid="infra-host-settings-policy">
              {policy.map(([key, value]) => (
                <span key={key} className="infra-source" data-key={key}>
                  <SafeText value={key} />: <SafeText value={value} mono />
                </span>
              ))}
            </p>
          )}
          {String(settings.policy.caps ?? '') === 'none' ? (
            <p className="infra-warn" data-testid="infra-host-settings-no-caps">
              {t('infra:host.settings.noCaps')}
            </p>
          ) : null}
        </>
      )}
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Agent health
// ---------------------------------------------------------------------------------------------

/** Items by signal ("logs 12, metrics 0"), the non-zero ones marked. */
function BySignal({
  counts,
  'data-testid': testId,
}: {
  readonly counts: Readonly<Record<string, number>>;
  readonly 'data-testid': string;
}) {
  const format = useFormat();
  const entries = Object.entries(counts).sort(([a], [b]) => a.localeCompare(b));
  if (entries.length === 0) {
    return <span data-testid={testId}>{format.number(0)}</span>;
  }
  return (
    <span className="infra-tags" data-testid={testId}>
      {entries.map(([signal, count]) => (
        <span
          key={signal}
          className={count > 0 ? 'infra-source infra-bad' : 'infra-source'}
          data-signal={signal}
          data-count={count}
        >
          <SafeText value={signal} />: {format.number(count)}
        </span>
      ))}
    </span>
  );
}

/**
 * A queue's size or capacity in its own unit: the persistent log queue is sized in bytes (the
 * template's otlp_grpc/argos_logs, sizer bytes, 1 GiB), the metrics queue in requests (docs/27
 * section 3.3.12).
 */
function queueAmount(
  value: number | null | undefined,
  signal: string,
  format: Pick<Formatter, 'bytes' | 'number'>,
): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return MISSING_DASH;
  }
  return signal === 'logs' ? format.bytes(value) : numberText(value, format);
}

function AgentHealthCard({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['infra']);
  const format = useFormat();
  const health = useHostAgentHealth(entityId, true);
  const columns = useMemo(
    (): DataTableColumn<HostAgentQueue>[] => [
      {
        id: 'exporter',
        header: t('infra:host.agentHealth.exporter'),
        value: (row) => row.exporter,
        grow: 1,
        render: (row) => <SafeText value={row.exporter} mono />,
      },
      {
        id: 'signal',
        header: t('infra:host.agentHealth.signal'),
        value: (row) => row.signal,
        width: 90,
        render: (row) => <SafeText value={row.signal} />,
      },
      {
        id: 'fill',
        header: t('infra:host.agentHealth.fill'),
        value: (row) => row.percent,
        width: 90,
        align: 'end',
        render: (row) => (
          <span
            className={(row.percent ?? 0) >= QUEUE_WARN_PERCENT ? 'infra-warn' : undefined}
            data-testid="infra-host-agent-queue-fill"
          >
            {percentText(row.percent, format)}
          </span>
        ),
      },
      {
        id: 'size',
        header: t('infra:host.agentHealth.size'),
        value: (row) => row.size,
        width: 140,
        align: 'end',
        render: (row) => (
          <span data-testid="infra-host-agent-queue-size">
            {`${queueAmount(row.size, row.signal, format)} / ${queueAmount(row.capacity, row.signal, format)}`}
          </span>
        ),
      },
    ],
    [t, format],
  );
  return (
    <Card compact title={t('infra:host.agentHealth.title')} data-testid="infra-host-agent-health">
      <ReadState query={health} data-testid="infra-host-agent-health-state">
        {(data) => (
          <>
            {data.reporting ? null : (
              <p className="infra-warn" data-testid="infra-host-agent-health-silent">
                {t('infra:host.agentHealth.notReporting')}
              </p>
            )}
            <dl className="infra-facts">
              <Fact
                label={t('infra:host.agentHealth.memory')}
                data-testid="infra-host-agent-memory"
              >
                {data.memory_bytes === null ? MISSING_DASH : format.bytes(data.memory_bytes)}
              </Fact>
              <Fact
                label={t('infra:host.agentHealth.uptime')}
                data-testid="infra-host-agent-uptime"
              >
                {data.uptime_seconds === null
                  ? MISSING_DASH
                  : format.duration(data.uptime_seconds * 1000)}
              </Fact>
              <Fact label={t('infra:host.agentHealth.sendFailed')}>
                <BySignal counts={data.send_failed_1h} data-testid="infra-host-agent-send-failed" />
              </Fact>
              <Fact label={t('infra:host.agentHealth.refused')}>
                <BySignal counts={data.refused_1h} data-testid="infra-host-agent-refused" />
              </Fact>
            </dl>
            {data.queues.length === 0 ? null : (
              <DataTable
                tableId="infra-host-agent-queues"
                caption={t('infra:host.agentHealth.queues')}
                columns={columns}
                rows={data.queues}
                rowKey={(row) => `${String(row.exporter)}|${row.signal}`}
                dataComplete
                rowAttributes={(row) => ({
                  'data-testid': 'infra-host-agent-queue',
                  'data-signal': row.signal,
                })}
              />
            )}
          </>
        )}
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Top processes
// ---------------------------------------------------------------------------------------------

function TopProcessesCard({ entityId, now }: { readonly entityId: string; readonly now: number }) {
  const { t } = useTranslation(['infra']);
  const format = useFormat();
  const [at, setAt] = useState<string | null>(null);
  const [atText, setAtText] = useState('');
  const [sort, setSort] = useState<HostProcessSort>('cpu');
  const processes = useHostProcesses(entityId, at, sort, true);
  const columns = useMemo(
    (): DataTableColumn<HostTopProcess>[] => [
      {
        id: 'name',
        header: t('infra:host.topProcesses.name'),
        value: (row) => row.name,
        grow: 2,
        render: (row) => <SafeText value={row.name} mono />,
      },
      {
        id: 'processes',
        header: t('infra:host.topProcesses.count'),
        value: (row) => row.processes,
        kind: 'count',
        width: 100,
      },
      {
        id: 'cpu',
        header: t('infra:host.topProcesses.cpu'),
        value: (row) => row.cpu_percent,
        width: 90,
        align: 'end',
        render: (row) => percentText(row.cpu_percent, format),
      },
      {
        id: 'rss',
        header: t('infra:host.topProcesses.rss'),
        value: (row) => row.rss_bytes,
        kind: 'bytes',
        width: 110,
      },
    ],
    [t, format],
  );
  const parsed = parseDateTimeLocalValue(atText);
  const minMs = now - HOST_PROCESSES_KEPT_DAYS * DAY_MS;
  const atProblem = atText !== '' && (parsed === null || parsed > now || parsed < minMs);
  return (
    <Card
      compact
      flush
      title={t('infra:host.topProcesses.title')}
      description={t('infra:host.topProcesses.description')}
      data-testid="infra-host-top-processes"
      actions={
        <span className="infra-host-agent-toolbar">
          <Segmented<HostProcessSort>
            dense
            ariaLabel={t('infra:host.topProcesses.sort')}
            value={sort}
            onChange={setSort}
            options={[
              {
                value: 'cpu',
                label: t('infra:host.topProcesses.sortCpu'),
                'data-testid': 'infra-host-top-sort-cpu',
              },
              {
                value: 'memory',
                label: t('infra:host.topProcesses.sortMemory'),
                'data-testid': 'infra-host-top-sort-memory',
              },
            ]}
          />
          <input
            type="datetime-local"
            className="infra-input"
            aria-label={t('infra:host.topProcesses.at')}
            value={atText}
            min={toDateTimeLocalValue(minMs)}
            max={toDateTimeLocalValue(now)}
            onChange={(e) => {
              const text = e.target.value;
              setAtText(text);
              const ms = parseDateTimeLocalValue(text);
              if (text === '') {
                setAt(null);
              } else if (ms !== null && ms <= Date.now() && ms >= minMs) {
                setAt(new Date(ms).toISOString());
              }
            }}
            data-testid="infra-host-top-at"
          />
          <button
            type="button"
            className="control-button"
            disabled={at === null && atText === ''}
            onClick={() => {
              setAt(null);
              setAtText('');
            }}
            data-testid="infra-host-top-now"
          >
            {t('infra:host.topProcesses.now')}
          </button>
        </span>
      }
    >
      {atProblem ? (
        <p className="infra-bad infra-card-note" role="alert" data-testid="infra-host-top-at-error">
          {t('infra:host.topProcesses.atError', { days: HOST_PROCESSES_KEPT_DAYS })}
        </p>
      ) : null}
      <ReadState query={processes} variant="table" data-testid="infra-host-top-state">
        {(data) => (
          <>
            <p className="infra-muted infra-card-note" data-testid="infra-host-top-snapshot">
              {data.snapshot_at === null ? (
                t('infra:host.topProcesses.noSnapshot')
              ) : (
                <>
                  {t('infra:host.topProcesses.snapshot')}{' '}
                  <time dateTime={data.snapshot_at}>
                    {format.dateTime(Date.parse(data.snapshot_at))}
                  </time>
                </>
              )}
            </p>
            {data.processes.length === 0 ? (
              <p className="infra-muted infra-card-note" data-testid="infra-host-top-empty">
                {t('infra:host.topProcesses.none')}
              </p>
            ) : (
              <DataTable
                tableId="infra-host-top-processes"
                caption={t('infra:host.topProcesses.title')}
                columns={columns}
                rows={data.processes}
                rowKey={(row) => String(row.name)}
                dataComplete
                rowAttributes={(row) => ({
                  'data-testid': 'infra-host-top-process',
                  'data-name': String(row.name),
                })}
              />
            )}
          </>
        )}
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// HTTP checks
// ---------------------------------------------------------------------------------------------

type CheckState = 'up' | 'down' | 'stale' | 'unknown';

function checkState(check: HostHttpCheck): CheckState {
  if (check.stale) return 'stale';
  if (check.up === true) return 'up';
  if (check.up === false) return 'down';
  return 'unknown';
}

const CHECK_TONE = { up: 'up', down: 'down', stale: 'stale', unknown: 'unknown' } as const;

function HttpChecksCard({ entityId, now }: { readonly entityId: string; readonly now: number }) {
  const { t } = useTranslation(['infra']);
  const format = useFormat();
  const checks = useHostChecks(entityId, true);
  const columns = useMemo(
    (): DataTableColumn<HostHttpCheck>[] => [
      {
        id: 'name',
        header: t('infra:host.checks.name'),
        value: (row) => row.name,
        grow: 2,
        render: (row) => <SafeText value={row.name} mono />,
      },
      {
        id: 'state',
        header: t('infra:host.checks.state'),
        value: (row) => checkState(row),
        width: 130,
        render: (row) => {
          const state = checkState(row);
          return (
            <InfraBadge
              tone={CHECK_TONE[state]}
              state={state}
              label={t(`infra:host.checks.stateValue.${state}`)}
              data-testid="infra-host-check-state"
            />
          );
        },
      },
      {
        id: 'status',
        header: t('infra:host.checks.status'),
        value: (row) => row.status,
        width: 110,
        align: 'end',
        render: (row) =>
          row.status === null
            ? MISSING_DASH
            : row.status === 0
              ? t('infra:host.checks.noResponse')
              : numberText(row.status, format),
      },
      {
        id: 'duration',
        header: t('infra:host.checks.duration'),
        value: (row) => row.duration_ms,
        width: 100,
        align: 'end',
        render: (row) =>
          row.duration_ms === null ? MISSING_DASH : format.duration(row.duration_ms),
      },
      {
        id: 'since',
        header: t('infra:host.checks.since'),
        value: (row) => row.since,
        width: 150,
        timeZone: false,
        render: (row) =>
          row.since_window_start ? (
            <span data-testid="infra-host-check-since">{t('infra:host.checks.sinceWindow')}</span>
          ) : (
            <Ago iso={row.since} now={now} data-testid="infra-host-check-since" />
          ),
      },
      {
        id: 'last',
        header: t('infra:host.checks.last'),
        value: (row) => row.last_at,
        width: 130,
        timeZone: false,
        render: (row) => <Ago iso={row.last_at} now={now} />,
      },
    ],
    [t, format, now],
  );
  return (
    <Card
      compact
      flush
      title={t('infra:host.checks.title')}
      description={t('infra:host.checks.description')}
      data-testid="infra-host-checks"
    >
      <ReadState query={checks} variant="table" data-testid="infra-host-checks-state">
        {(data) =>
          data.checks.length === 0 ? (
            <p className="infra-muted infra-card-note" data-testid="infra-host-checks-empty">
              {t('infra:host.checks.none')}
            </p>
          ) : (
            <DataTable
              tableId="infra-host-checks"
              caption={t('infra:host.checks.title')}
              columns={columns}
              rows={data.checks}
              rowKey={(row) => String(row.name)}
              dataComplete
              rowAttributes={(row) => ({
                'data-testid': 'infra-host-check',
                'data-name': String(row.name),
                'data-state': checkState(row),
              })}
            />
          )
        }
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Log sources
// ---------------------------------------------------------------------------------------------

const SOURCE_OPTIONS = [
  'log',
  'nginx_access_log',
  'nginx_error_log',
  'journald',
  'unconfigured',
] as const;

function isSourceOption(option: string): option is (typeof SOURCE_OPTIONS)[number] {
  return (SOURCE_OPTIONS as readonly string[]).includes(option);
}

const SOURCE_TONE = {
  receiving: 'up',
  silent: 'warn',
  not_seen: 'down',
} as const;

/** Whether a configured source sends nothing now (silent for an hour, or never seen in 24 h). */
function quiet(row: HostLogSource): boolean {
  return row.option !== 'unconfigured' && (row.state === 'silent' || row.state === 'not_seen');
}

/** The files a source matched, in a hint: the count, the names as text. */
function SeenFiles({ row }: { readonly row: HostLogSource }) {
  const { t } = useTranslation(['infra']);
  const format = useFormat();
  if (row.files.length === 0) {
    return <span className="infra-muted">{MISSING_DASH}</span>;
  }
  return (
    <Hint
      title={
        <span className="infra-host-agent-files">
          {row.files.map((file) => (
            <span key={String(file.file)}>
              <SafeText value={file.file} mono maxLines={2} />
            </span>
          ))}
        </span>
      }
    >
      <span data-testid="infra-host-log-source-files">
        {t('infra:host.logSources.fileCount', {
          count: row.files.length,
          formatted: format.number(row.files.length),
        })}
      </span>
    </Hint>
  );
}

function LogSourcesCard({ entityId, now }: { readonly entityId: string; readonly now: number }) {
  const { t } = useTranslation(['infra']);
  const format = useFormat();
  const sources = useHostLogSources(entityId, true);
  const columns = useMemo(
    (): DataTableColumn<HostLogSource>[] => [
      {
        id: 'source',
        header: t('infra:host.logSources.source'),
        value: (row) => row.source,
        width: 140,
        render: (row) => <SafeText value={row.source} mono />,
      },
      {
        id: 'option',
        header: t('infra:host.logSources.option'),
        value: (row) => row.option,
        width: 150,
        render: (row) =>
          isSourceOption(row.option) ? (
            t(`infra:host.logSources.optionValue.${row.option}`)
          ) : (
            <SafeText value={row.option} />
          ),
      },
      {
        id: 'pattern',
        header: t('infra:host.logSources.pattern'),
        value: (row) => row.pattern,
        grow: 2,
        render: (row) => <SafeText value={row.pattern} mono />,
      },
      {
        id: 'state',
        header: t('infra:host.logSources.state'),
        value: (row) => row.state,
        width: 120,
        render: (row) =>
          row.state === 'receiving' || row.state === 'silent' || row.state === 'not_seen' ? (
            <InfraBadge
              tone={row.option === 'unconfigured' ? 'unknown' : SOURCE_TONE[row.state]}
              state={row.state}
              label={t(`infra:host.logSources.stateValue.${row.state}`)}
              data-testid="infra-host-log-source-state"
            />
          ) : (
            <SafeText value={row.state} />
          ),
      },
      {
        id: 'last',
        header: t('infra:host.logSources.lastLine'),
        value: (row) => row.last_line,
        width: 130,
        timeZone: false,
        render: (row) => <Ago iso={row.last_line} now={now} />,
      },
      {
        id: 'lines1h',
        header: t('infra:host.logSources.lines1h'),
        value: (row) => row.lines_1h,
        kind: 'count',
        width: 100,
      },
      {
        id: 'lines24h',
        header: t('infra:host.logSources.lines24h'),
        value: (row) => row.lines_24h,
        kind: 'count',
        width: 100,
      },
      {
        id: 'files',
        header: t('infra:host.logSources.files'),
        value: (row) => row.files.length,
        width: 90,
        render: (row) => <SeenFiles row={row} />,
      },
    ],
    [t, now],
  );
  return (
    <Card
      compact
      flush
      title={t('infra:host.logSources.title')}
      description={t('infra:host.logSources.description')}
      data-testid="infra-host-log-sources"
    >
      <ReadState query={sources} variant="table" data-testid="infra-host-log-sources-state">
        {(data) => {
          const silent = data.sources.filter(quiet).length;
          return (
            <div className="infra-host-agent-sources">
              {silent === 0 ? null : (
                <p
                  className="infra-warn infra-card-note"
                  data-testid="infra-host-log-sources-silent"
                >
                  {t('infra:host.logSources.silentCount', {
                    count: silent,
                    formatted: format.number(silent),
                  })}
                </p>
              )}
              {data.sources.length === 0 ? (
                <p
                  className="infra-muted infra-card-note"
                  data-testid="infra-host-log-sources-empty"
                >
                  {t('infra:host.logSources.none')}
                </p>
              ) : (
                <DataTable
                  tableId="infra-host-log-sources"
                  caption={t('infra:host.logSources.title')}
                  columns={columns}
                  rows={data.sources}
                  rowKey={(row) => `${row.option}|${String(row.source)}|${String(row.pattern)}`}
                  dataComplete
                  rowAttributes={(row) => ({
                    'data-testid': 'infra-host-log-source',
                    'data-option': row.option,
                    'data-state': row.state,
                    'data-quiet': String(quiet(row)),
                  })}
                />
              )}
              {data.truncated ? (
                <p
                  className="infra-muted infra-card-note"
                  data-testid="infra-host-log-sources-truncated"
                >
                  {t('infra:host.logSources.truncated')}
                </p>
              ) : null}
            </div>
          );
        }}
      </ReadState>
    </Card>
  );
}
