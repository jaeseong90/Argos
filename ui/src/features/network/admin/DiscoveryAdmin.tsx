// SPDX-License-Identifier: Apache-2.0
//
// Administration › Network devices › Discovery (docs/24 §3.4, §12.7): address ranges the server
// may probe (IPv4 CIDRs of /20 or narrower, at most 65,536 addresses, public ranges only when
// allowed), exclusions, the credentials to try, the probe rate and an optional schedule. Running
// a range asks first, with the number of addresses and the estimated time, because it sends SNMP
// requests to every address of the range; nothing is sent outside it. Each run lists what it found
// (new, known, duplicate, missing devices).
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import {
  createDiscoveryRange,
  deleteDiscoveryRange,
  listDiscoveryRanges,
  listDiscoveryResults,
  listDiscoveryRuns,
  listNetworkCredentials,
  networkKeys,
  runDiscovery,
  updateDiscoveryRange,
  useNetworkAdminRead,
  type DiscoveryRange,
  type DiscoveryRangeRequest,
  type DiscoveryResult,
  type DiscoveryRun,
  type NetworkCredential,
} from '../../../api/network';
import { Card } from '../../../components/Card';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { Switch } from '../../../components/Switch';
import { useFormat } from '../../../i18n/format';
import { useClock } from '../../../state/useTimeRange';
import { MISSING_DASH } from '../../../utils/missing';
import { ConfirmDialog } from '../../admin/common/ConfirmDialog';
import { rangeAddresses, splitList } from '../model';
import { Ago } from '../parts';

import { Drawer, FormField } from './parts';

/** The schedule choices (hours between runs; empty: manual only). */
export const RANGE_INTERVALS = ['', '6', '12', '24', '168'] as const;
/** The default probe rate (requests per second). */
export const DEFAULT_PPS = 50;
/** Most addresses of one range (the discovery API). */
export const RANGE_MAX_ADDRESSES = 65_536;

export function DiscoveryAdmin() {
  const { t } = useTranslation(['common', 'admin', 'network']);
  const format = useFormat();
  const client = useQueryClient();
  const now = useClock(30_000);
  const ranges = useNetworkAdminRead<DiscoveryRange[]>(
    'ranges',
    '',
    (signal) => listDiscoveryRanges(signal),
    {
      refetchMs: 15_000,
    },
  );
  const credentials = useNetworkAdminRead<NetworkCredential[]>('credentials', '', (signal) =>
    listNetworkCredentials(signal),
  );
  const [editing, setEditing] = useState<DiscoveryRange | 'new' | null>(null);
  const [deleting, setDeleting] = useState<DiscoveryRange | null>(null);
  const [running, setRunning] = useState<DiscoveryRange | null>(null);
  const [selected, setSelected] = useState<string | null>(null);
  const remove = useMutation({
    mutationFn: (id: string) => deleteDiscoveryRange(id),
    onSuccess: () => {
      setDeleting(null);
      void client.invalidateQueries({ queryKey: networkKeys.admin('ranges') });
    },
  });
  const run = useMutation({
    mutationFn: (id: string) => runDiscovery(id),
    onSuccess: (_answer, id) => {
      setRunning(null);
      setSelected(id);
      void client.invalidateQueries({ queryKey: networkKeys.admin('ranges') });
      void client.invalidateQueries({ queryKey: networkKeys.admin('runs', id) });
    },
  });
  const columns: DataTableColumn<DiscoveryRange>[] = [
    {
      id: 'name',
      header: t('network:discovery.col.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 1,
      minWidth: 140,
    },
    {
      id: 'cidrs',
      header: t('network:discovery.col.cidrs'),
      value: (row) => row.cidrs.join(' '),
      grow: 1,
      minWidth: 160,
      render: (row) => (
        <span className="ndm-cell-stack ndm-mono">
          {row.cidrs.slice(0, 2).map((cidr) => (
            <span key={cidr}>{cidr}</span>
          ))}
          {row.cidrs.length > 2 && (
            <span className="ndm-muted">
              {t('network:profiles.more', { count: row.cidrs.length - 2 })}
            </span>
          )}
          {row.excludes.length > 0 && (
            <span className="ndm-muted">
              {t('network:discovery.excluding', { count: row.excludes.length })}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'addresses',
      header: t('network:discovery.col.addresses'),
      value: (row) => row.addresses,
      kind: 'count',
      width: COLUMN_WIDTH.number,
      align: 'end',
    },
    {
      id: 'estimate',
      header: t('network:discovery.col.estimate'),
      value: (row) => row.estimated_seconds,
      width: 96,
      align: 'end',
      render: (row) => (
        <span className="ndm-num">{format.duration(row.estimated_seconds * 1000)}</span>
      ),
    },
    {
      id: 'schedule',
      header: t('network:discovery.col.schedule'),
      value: (row) => row.interval_hours,
      width: 120,
      render: (row) => (
        <span>
          {row.interval_hours === null
            ? t('network:discovery.manual')
            : t('network:discovery.every', { count: row.interval_hours })}
        </span>
      ),
    },
    {
      id: 'lastRun',
      header: t('network:discovery.col.lastRun'),
      value: (row) => (row.last_run_at === null ? null : Date.parse(row.last_run_at)),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.last_run_at} now={now} />,
    },
    {
      id: 'flags',
      header: t('network:discovery.col.options'),
      value: (row) => `${String(row.enabled)} ${String(row.auto_monitor)}`,
      width: 160,
      render: (row) => (
        <span className="ndm-teams">
          {!row.enabled && <span className="pill">{t('network:discovery.disabled')}</span>}
          {row.auto_monitor && <span className="pill">{t('network:discovery.autoMonitor')}</span>}
          {row.public_ranges && (
            <span className="pill pill--warn">{t('network:discovery.public')}</span>
          )}
        </span>
      ),
    },
    {
      id: 'actions',
      header: t('network:admin.devices.col.actions'),
      value: () => null,
      width: 236,
      hideable: false,
      render: (row) => (
        <span className="admin-actions">
          <button
            type="button"
            className="control-button control-button--dense control-button--primary"
            onClick={() => {
              run.reset();
              setRunning(row);
            }}
            data-testid="ndm-range-run"
          >
            {t('network:discovery.run')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense"
            aria-pressed={selected === row.id}
            onClick={() => {
              setSelected(selected === row.id ? null : row.id);
            }}
            data-testid="ndm-range-runs"
          >
            {t('network:discovery.runs')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense"
            onClick={() => {
              setEditing(row);
            }}
            data-testid="ndm-range-edit"
          >
            {t('network:common.edit')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense control-button--danger"
            onClick={() => {
              remove.reset();
              setDeleting(row);
            }}
            data-testid="ndm-range-delete"
          >
            {t('network:common.delete')}
          </button>
        </span>
      ),
    },
  ];
  const selectedRange = (ranges.data?.data ?? []).find((r) => r.id === selected) ?? null;
  return (
    <>
      <Card
        title={t('network:discovery.title')}
        description={t('network:discovery.hint')}
        flush={ranges.data !== undefined}
        actions={
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={() => {
              setEditing('new');
            }}
            data-testid="ndm-range-add"
          >
            {t('network:discovery.add')}
          </button>
        }
        data-testid="ndm-admin-discovery"
      >
        {ranges.data === undefined ? (
          ranges.isPending ? (
            <LoadingState variant="table" slowHint="wait" />
          ) : (
            <ErrorState
              error={errorInfo(ranges.error)}
              onRetry={() => {
                void ranges.refetch();
              }}
            />
          )
        ) : (
          <DataTable
            tableId="network-admin-ranges"
            caption={t('network:discovery.title')}
            columns={columns}
            rows={ranges.data.data}
            rowKey={(row) => row.id}
            rowAttributes={(row) => ({ 'data-range-id': row.id })}
            empty={{
              title: t('network:discovery.none'),
              description: t('network:discovery.noneHint'),
            }}
          />
        )}
      </Card>
      {selectedRange !== null && <RunsCard range={selectedRange} />}
      {editing !== null && (
        <RangeDrawer
          range={editing === 'new' ? null : editing}
          credentials={credentials.data?.data ?? []}
          onClose={() => {
            setEditing(null);
          }}
        />
      )}
      <ConfirmDialog
        open={running !== null}
        title={t('network:discovery.runTitle')}
        impact={
          running === null ? null : (
            <span
              data-testid="ndm-range-run-impact"
              data-addresses={running.addresses}
              data-seconds={running.estimated_seconds}
            >
              {t('network:discovery.runImpact', {
                name: running.name,
                addresses: format.number(running.addresses),
                duration: format.duration(running.estimated_seconds * 1000),
                pps: running.pps,
                credentials: running.credential_ids.length,
              })}
            </span>
          )
        }
        okLabel={t('network:discovery.run')}
        pending={run.isPending}
        error={run.error}
        onOk={() => {
          if (running !== null) {
            run.mutate(running.id);
          }
        }}
        onCancel={() => {
          setRunning(null);
        }}
      />
      <ConfirmDialog
        open={deleting !== null}
        title={t('network:discovery.deleteTitle')}
        impact={
          deleting === null ? null : (
            <span>{t('network:discovery.deleteImpact', { name: deleting.name })}</span>
          )
        }
        okLabel={t('network:common.delete')}
        pending={remove.isPending}
        error={remove.error}
        onOk={() => {
          if (deleting !== null) {
            remove.mutate(deleting.id);
          }
        }}
        onCancel={() => {
          setDeleting(null);
        }}
      />
    </>
  );
}

const RUN_STATUS_TONE = {
  running: 'stale',
  done: 'up',
  failed: 'down',
  cancelled: 'unknown',
} as const;

function RunsCard({ range }: { readonly range: DiscoveryRange }) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const runs = useNetworkAdminRead<DiscoveryRun[]>(
    'runs',
    range.id,
    (signal) => listDiscoveryRuns(range.id, signal),
    {
      refetchMs: 5_000,
    },
  );
  const [runId, setRunId] = useState<string | null>(null);
  const rows = runs.data?.data ?? [];
  const current = runId ?? rows[0]?.id ?? null;
  const columns: DataTableColumn<DiscoveryRun>[] = [
    {
      id: 'started',
      header: t('network:discovery.runCol.started'),
      value: (row) => Date.parse(row.started_at),
      kind: 'datetime',
      width: COLUMN_WIDTH.datetime,
    },
    {
      id: 'status',
      header: t('network:discovery.runCol.status'),
      value: (row) => row.status,
      width: 120,
      render: (row) => (
        <span
          className={`status-badge status-badge--${RUN_STATUS_TONE[row.status]}`}
          data-status={row.status}
        >
          <span className="status-badge__dot" aria-hidden="true" />
          {t(`network:discovery.status.${row.status}`)}
        </span>
      ),
    },
    {
      id: 'trigger',
      header: t('network:discovery.runCol.trigger'),
      value: (row) => row.trigger,
      width: 96,
      render: (row) => <span>{t(`network:discovery.trigger.${row.trigger}`)}</span>,
    },
    {
      id: 'progress',
      header: t('network:discovery.runCol.probed'),
      value: (row) => row.probed,
      width: 120,
      align: 'end',
      render: (row) => (
        <span className="ndm-num">
          {format.number(row.probed)} / {format.number(row.addresses)}
        </span>
      ),
    },
    {
      id: 'found',
      header: t('network:discovery.runCol.found'),
      value: (row) => row.found,
      kind: 'count',
      width: 80,
      align: 'end',
    },
    {
      id: 'new',
      header: t('network:discovery.runCol.new'),
      value: (row) => row.new_devices,
      kind: 'count',
      width: 80,
      align: 'end',
    },
    {
      id: 'missing',
      header: t('network:discovery.runCol.missing'),
      value: (row) => row.missing,
      kind: 'count',
      width: 80,
      align: 'end',
    },
    {
      id: 'reason',
      header: t('network:discovery.runCol.reason'),
      value: (row) => row.reason,
      grow: 1,
      minWidth: 120,
      render: (row) =>
        row.reason === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-mono">{row.reason}</span>
        ),
    },
  ];
  return (
    <Card
      title={t('network:discovery.runsOf', { name: range.name })}
      flush={runs.data !== undefined}
      data-testid="ndm-range-runs-card"
    >
      {runs.data === undefined ? (
        runs.isPending ? (
          <LoadingState variant="table" rows={3} />
        ) : (
          <ErrorState error={errorInfo(runs.error)} compact />
        )
      ) : (
        <>
          <DataTable
            tableId="network-admin-runs"
            caption={t('network:discovery.runs')}
            columns={columns}
            rows={rows}
            rowKey={(row) => row.id}
            onRowOpen={(row) => {
              setRunId(row.id);
            }}
            rowAttributes={(row) => ({
              'data-run-id': row.id,
              'data-selected': row.id === current ? 'true' : undefined,
            })}
            empty={{ title: t('network:discovery.noRuns') }}
          />
          {current !== null && <ResultsTable runId={current} />}
        </>
      )}
    </Card>
  );
}

function ResultsTable({ runId }: { readonly runId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const results = useNetworkAdminRead<DiscoveryResult[]>(
    'results',
    runId,
    (signal) => listDiscoveryResults(runId, signal),
    {
      refetchMs: 5_000,
    },
  );
  const columns: DataTableColumn<DiscoveryResult>[] = [
    {
      id: 'address',
      header: t('network:discovery.resultCol.address'),
      value: (row) => row.address,
      width: 140,
      mono: true,
    },
    {
      id: 'outcome',
      header: t('network:discovery.resultCol.outcome'),
      value: (row) => row.outcome,
      width: 112,
      render: (row) => (
        <span className={row.outcome === 'new' ? 'pill pill--warn' : 'pill'}>
          {t(`network:discovery.outcome.${row.outcome}`)}
        </span>
      ),
    },
    {
      id: 'sysName',
      header: t('network:discovery.resultCol.sysName'),
      value: (row) => row.sys_name,
      grow: 1,
      minWidth: 140,
      render: (row) =>
        row.sys_name === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <SafeText value={row.sys_name} />
        ),
    },
    {
      id: 'sysDescr',
      header: t('network:discovery.resultCol.sysDescr'),
      value: (row) => row.sys_descr,
      grow: 2,
      minWidth: 200,
      render: (row) =>
        row.sys_descr === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <SafeText value={row.sys_descr} />
        ),
    },
    {
      id: 'oid',
      header: t('network:device.sysObjectId'),
      value: (row) => row.sys_object_id,
      width: 180,
      mono: true,
      defaultHidden: true,
    },
  ];
  return (
    <div className="ndm-panel" data-testid="ndm-range-results">
      {results.data === undefined ? (
        results.isPending ? (
          <LoadingState variant="table" rows={3} />
        ) : (
          <ErrorState error={errorInfo(results.error)} compact />
        )
      ) : (
        <DataTable
          tableId="network-admin-results"
          caption={t('network:discovery.results')}
          columns={columns}
          rows={results.data.data}
          rowKey={(row) => row.address}
          rowAttributes={(row) => ({ 'data-outcome': row.outcome })}
          empty={{ title: t('network:discovery.noResults') }}
        />
      )}
    </div>
  );
}

/** The client's estimate of a range before the server counts it: addresses and seconds. */
export function rangeEstimate(
  cidrs: string,
  excludes: string,
  pps: number,
  credentials: number,
): { readonly addresses: number | null; readonly seconds: number | null } {
  const included = rangeAddresses(splitList(cidrs));
  const excluded = rangeAddresses(splitList(excludes)) ?? 0;
  if (included === null) {
    return { addresses: null, seconds: null };
  }
  const addresses = Math.max(0, included - excluded);
  const seconds = pps <= 0 ? null : Math.ceil((addresses * Math.max(1, credentials)) / pps);
  return { addresses, seconds };
}

function RangeDrawer({
  range,
  credentials,
  onClose,
}: {
  readonly range: DiscoveryRange | null;
  readonly credentials: readonly NetworkCredential[];
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'admin', 'network']);
  const format = useFormat();
  const client = useQueryClient();
  const [name, setName] = useState(range?.name ?? '');
  const [cidrs, setCidrs] = useState((range?.cidrs ?? []).join('\n'));
  const [excludes, setExcludes] = useState((range?.excludes ?? []).join('\n'));
  const [namespace, setNamespace] = useState(range?.namespace ?? 'default');
  const [port, setPort] = useState(String(range?.port ?? 161));
  const [pps, setPps] = useState(String(range?.pps ?? DEFAULT_PPS));
  const [intervalHours, setIntervalHours] = useState<string>(
    range?.interval_hours === null || range === null ? '' : String(range.interval_hours),
  );
  const [credentialIds, setCredentialIds] = useState<string[]>([...(range?.credential_ids ?? [])]);
  const [autoMonitor, setAutoMonitor] = useState(range?.auto_monitor ?? false);
  const [publicRanges, setPublicRanges] = useState(range?.public_ranges ?? false);
  const [enabled, setEnabled] = useState(range?.enabled ?? true);
  const [touched, setTouched] = useState(false);
  const estimate = rangeEstimate(cidrs, excludes, Number(pps), credentialIds.length);
  const nameError = name.trim() === '' ? t('network:admin.form.error.required') : null;
  const cidrError =
    splitList(cidrs).length === 0
      ? t('network:admin.form.error.required')
      : estimate.addresses === null
        ? t('network:discovery.error.cidr')
        : estimate.addresses > RANGE_MAX_ADDRESSES
          ? t('network:discovery.error.tooLarge', { max: format.number(RANGE_MAX_ADDRESSES) })
          : null;
  const ppsError =
    /^\d{1,4}$/.test(pps.trim()) && Number(pps) > 0 ? null : t('network:discovery.error.pps');
  const valid = nameError === null && cidrError === null && ppsError === null;
  const save = useMutation({
    mutationFn: () => {
      const body: DiscoveryRangeRequest = {
        name: name.trim(),
        cidrs: splitList(cidrs),
        excludes: splitList(excludes),
        namespace: namespace.trim() === '' ? 'default' : namespace.trim(),
        port: Number(port),
        pps: Number(pps),
        credential_ids: credentialIds,
        auto_monitor: autoMonitor,
        public_ranges: publicRanges,
        enabled,
        ...(intervalHours === '' ? {} : { interval_hours: Number(intervalHours) }),
      };
      return range === null ? createDiscoveryRange(body) : updateDiscoveryRange(range.id, body);
    },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: networkKeys.admin('ranges') });
      onClose();
    },
  });
  const pollCredentials = credentials.filter((c) => c.usage.includes('poll'));
  return (
    <Drawer
      title={range === null ? t('network:discovery.addTitle') : t('network:discovery.editTitle')}
      onClose={onClose}
      data-testid="ndm-range-form"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('network:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={save.isPending}
            onClick={() => {
              setTouched(true);
              if (valid) {
                save.mutate();
              }
            }}
            data-testid="ndm-range-form-save"
          >
            {save.isPending ? t('network:common.saving') : t('network:common.save')}
          </button>
        </>
      }
    >
      <div className="admin-form-grid">
        <FormField label={t('network:discovery.col.name')} error={touched ? nameError : null}>
          <input
            className="admin-input"
            value={name}
            maxLength={64}
            onChange={(event) => {
              setName(event.target.value);
            }}
            data-testid="ndm-range-form-name"
          />
        </FormField>
        <FormField label={t('network:admin.form.namespace')}>
          <input
            className="admin-input"
            value={namespace}
            maxLength={64}
            onChange={(event) => {
              setNamespace(event.target.value);
            }}
          />
        </FormField>
      </div>
      <FormField
        label={t('network:discovery.col.cidrs')}
        help={t('network:discovery.cidrsHelp')}
        error={touched ? cidrError : null}
      >
        <textarea
          className="admin-input ndm-csv"
          value={cidrs}
          spellCheck={false}
          maxLength={4096}
          onChange={(event) => {
            setCidrs(event.target.value);
          }}
          data-testid="ndm-range-form-cidrs"
        />
      </FormField>
      <FormField label={t('network:discovery.excludes')} help={t('network:discovery.excludesHelp')}>
        <textarea
          className="admin-input ndm-csv"
          value={excludes}
          spellCheck={false}
          maxLength={4096}
          onChange={(event) => {
            setExcludes(event.target.value);
          }}
          data-testid="ndm-range-form-excludes"
        />
      </FormField>
      <p
        className="ndm-muted"
        data-testid="ndm-range-form-estimate"
        data-addresses={estimate.addresses ?? ''}
      >
        {estimate.addresses === null
          ? t('network:discovery.estimateUnknown')
          : t('network:discovery.estimate', {
              addresses: format.number(estimate.addresses),
              duration:
                estimate.seconds === null ? MISSING_DASH : format.duration(estimate.seconds * 1000),
            })}
      </p>
      <div className="admin-form-grid">
        <FormField label={t('network:admin.form.port')}>
          <input
            className="admin-input"
            inputMode="numeric"
            value={port}
            maxLength={5}
            onChange={(event) => {
              setPort(event.target.value);
            }}
          />
        </FormField>
        <FormField
          label={t('network:discovery.pps')}
          help={t('network:discovery.ppsHelp')}
          error={touched ? ppsError : null}
        >
          <input
            className="admin-input"
            inputMode="numeric"
            value={pps}
            maxLength={4}
            onChange={(event) => {
              setPps(event.target.value);
            }}
            data-testid="ndm-range-form-pps"
          />
        </FormField>
        <FormField label={t('network:discovery.col.schedule')}>
          <Select<string>
            ariaLabel={t('network:discovery.col.schedule')}
            value={intervalHours}
            options={RANGE_INTERVALS.map((value) => ({
              value,
              label:
                value === ''
                  ? t('network:discovery.manual')
                  : t('network:discovery.every', { count: Number(value) }),
            }))}
            width="block"
            onChange={setIntervalHours}
          />
        </FormField>
      </div>
      <FormField
        label={t('network:discovery.credentials')}
        help={t('network:discovery.credentialsHelp')}
      >
        <span className="ndm-checks" data-testid="ndm-range-form-credentials">
          {pollCredentials.length === 0 && (
            <span className="ndm-muted">{t('network:discovery.noCredentials')}</span>
          )}
          {pollCredentials.map((c) => (
            <label key={c.id} className="admin-field--inline">
              <input
                type="checkbox"
                checked={credentialIds.includes(c.id)}
                onChange={(event) => {
                  setCredentialIds(
                    event.target.checked
                      ? [...credentialIds, c.id]
                      : credentialIds.filter((id) => id !== c.id),
                  );
                }}
              />
              {c.name}
            </label>
          ))}
        </span>
      </FormField>
      <Switch
        checked={autoMonitor}
        label={t('network:discovery.autoMonitorLabel')}
        onChange={setAutoMonitor}
        data-testid="ndm-range-form-auto"
      />
      <Switch
        checked={publicRanges}
        label={t('network:discovery.publicLabel')}
        onChange={setPublicRanges}
        data-testid="ndm-range-form-public"
      />
      {publicRanges && (
        <Notice tone="warn" data-testid="ndm-range-form-public-warning">
          {t('network:discovery.publicWarning')}
        </Notice>
      )}
      <Switch checked={enabled} label={t('network:discovery.enabledLabel')} onChange={setEnabled} />
      {save.isError && (
        <ErrorState error={errorInfo(save.error)} compact data-testid="ndm-range-form-error" />
      )}
    </Drawer>
  );
}
