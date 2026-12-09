// SPDX-License-Identifier: Apache-2.0
//
// Instances of an application /apps/:appId/instances (docs/15 §3.1, WO-37; the administration
// table with archive and delete is /admin/instances, WO-39), drawn as a health table (ADR-0010
// C-271): per instance its state, the load and health figures of the selected range (TPS, p95,
// error rate, active, CPU and heap as meters, the server's outlier marks), the application version
// and the last heartbeat; agent version, host, uptime, IP capture and virtual threads are in the
// column chooser. Data: `GET /apps/{appId}/instances` (the rows, refreshed every 30 s) and
// `GET /apps/{appId}/instances/compare` for the URL range and kind (the figures, the same answer
// the dashboard's comparison table uses; the outlier flags are the server's, ADR-0010 C-177).
// Neither answer has a per-instance time series, so the table has no trend column. Collected
// strings render through SafeText (SEC-60); missing values are the D-23 dash.
import { useQuery } from '@tanstack/react-query';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { Enveloped } from '../../api/client';
import { compareInstances, type InstanceComparison } from '../../api/dashboard';
import { errorInfo } from '../../api/errors';
import { useInstances, type Instance } from '../../api/instances';
import { queryKeys } from '../../api/queryKeys';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { ErrorState } from '../../components/ErrorState';
import { InstanceName } from '../../components/InstanceName';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { STATUS_LABEL_KEYS, StatusBadge } from '../../components/StatusBadge';
import { ValueText } from '../../components/ValueText';
import { useFormat } from '../../i18n/format';
import { useAppId } from '../../routes/navigation';
import { CommonQ } from '../../state/urlState';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import type { ValueUnit } from '../../utils/format';

import { compatOf, ipModeOf, uptimeMs, virtualThreadMode, warnReasons } from './header/model';
import { instanceUrl } from './links';
import {
  healthRows,
  STATE_COLUMN_WIDTH,
  stateCounts,
  type HealthRow,
  type OutlierFlag,
} from './listModel';
import { useInstanceRange } from './useInstanceRange';

import './instance.css';

const EMPTY: readonly Instance[] = [];

type CompareKey = ReturnType<typeof queryKeys.screen>;

/** A figure that may carry the server's outlier flag: highlighted and labelled in words. */
function Figure({
  value,
  unit,
  outlier,
  label,
}: {
  readonly value: number | null;
  readonly unit: ValueUnit;
  readonly outlier: boolean;
  readonly label: string;
}) {
  if (!outlier) {
    return <ValueText value={value} unit={unit} />;
  }
  return (
    <span className="instance-outlier" data-outlier="true">
      <ValueText value={value} unit={unit} />
      <span className="visually-hidden">{label}</span>
    </span>
  );
}

/** A ratio (0..1) as a short bar and its percentage (CPU, heap). */
function Meter({
  value,
  outlier = false,
  label,
}: {
  readonly value: number | null;
  readonly outlier?: boolean;
  readonly label: string;
}) {
  const share =
    value === null || !Number.isFinite(value) ? null : Math.max(0, Math.min(1, value)) * 100;
  return (
    <span className="instance-meter" data-value={value ?? undefined}>
      <span className="instance-meter__track" aria-hidden="true">
        {share === null ? null : (
          <span
            className="instance-meter__fill"
            // React sets style through the CSSOM, which CSP style-src allows (docs/16 §9.9).
            style={{ width: `${String(share)}%` }}
          />
        )}
      </span>
      <Figure value={value} unit="ratio" outlier={outlier} label={label} />
    </span>
  );
}

export function InstancesPage() {
  const { t } = useTranslation(['common', 'instance']);
  const format = useFormat();
  const navigate = useNavigate();
  const appId = useAppId();
  const { state } = useUrlState(CommonQ);
  const now = useClock();
  const range = useInstanceRange(state.time);
  const query = useInstances(appId);
  const list = query.data?.data ?? EMPTY;
  const kind = state.kind;
  const compare = useQuery<
    Enveloped<InstanceComparison[]>,
    Error,
    Enveloped<InstanceComparison[]>,
    CompareKey
  >({
    queryKey: queryKeys.screen('instances-health', { appId, range, kind }),
    queryFn: ({ signal }) =>
      compareInstances({ appId: appId ?? 0, from: range.from, to: range.to, kind }, signal),
    enabled: appId !== null && appId > 0,
    placeholderData: (previous, previousQuery) =>
      previousQuery?.queryKey[1] === appId ? previous : undefined,
  });
  const figures = compare.data?.data ?? null;
  const rows = useMemo(() => healthRows(list, figures), [list, figures]);
  const counts = useMemo(() => stateCounts(list), [list]);
  const [toolbarHost, setToolbarHost] = useState<HTMLElement | null>(null);

  const current = useMemo(
    () => ({
      time: state.time,
      live: state.live,
      kind: state.kind,
      env: state.env,
      kiosk: state.kiosk,
    }),
    [state.time, state.live, state.kind, state.env, state.kiosk],
  );
  const detailUrl = (row: Instance): string =>
    instanceUrl(row.app.app_id, row.instance_id, current);
  const outlier = t('instance:list.outlier');
  const isOutlier = (row: HealthRow, flag: OutlierFlag): boolean =>
    row.figures?.outlier[flag] === true;

  const columns: DataTableColumn<HealthRow>[] = [
    {
      id: 'name',
      header: t('instance:list.name'),
      value: (row) => row.instance.name,
      sortable: true,
      hideable: false,
      width: 176,
      grow: 2,
      render: (row) => {
        const compat = compatOf(row.instance);
        return (
          <span className="instance-name-cell">
            <SafeLink
              href={detailUrl(row.instance)}
              onNavigate={(path) => {
                void navigate(path);
              }}
              data-testid={`instances-link-${String(row.instance.instance_id)}`}
            >
              <InstanceName name={row.instance.name} />
            </SafeLink>
            {compat === 'old' ? (
              <span className="instance-warning instance-warning--warn" data-compat="old">
                {t('instance:list.compatOldShort')}
              </span>
            ) : compat === 'unsupported' ? (
              <span className="instance-warning instance-warning--error" data-compat="unsupported">
                {t('instance:list.compatUnsupportedShort')}
              </span>
            ) : null}
          </span>
        );
      },
    },
    {
      id: 'state',
      header: t('instance:list.state'),
      value: (row) => row.instance.state,
      sortable: true,
      // "Suspected down" with its dot at the 12px badge size (COLUMN_WIDTH.status cuts it).
      width: STATE_COLUMN_WIDTH,
      render: (row) => (
        <StatusBadge
          status={row.instance.state}
          warnReasons={warnReasons(row.instance)}
          cause={row.instance.state_cause ?? null}
          since={row.instance.state_since ?? null}
          liveness={row.instance.liveness ?? null}
        />
      ),
    },
    {
      id: 'tps',
      header: t('instance:list.columns.tps'),
      value: (row) => row.figures?.tps ?? null,
      kind: 'rate',
      sortable: true,
      width: 80,
    },
    {
      id: 'p95',
      header: t('instance:list.columns.p95'),
      value: (row) => row.figures?.p95_ms ?? null,
      kind: 'ms',
      sortable: true,
      width: 80,
      render: (row) => (
        <Figure
          value={row.figures?.p95_ms ?? null}
          unit="ms"
          outlier={isOutlier(row, 'p95')}
          label={outlier}
        />
      ),
    },
    {
      id: 'error_rate',
      header: t('instance:list.columns.errorRate'),
      value: (row) => row.figures?.error_rate ?? null,
      kind: 'ratio',
      sortable: true,
      width: 88,
      render: (row) => (
        <Figure
          value={row.figures?.error_rate ?? null}
          unit="ratio"
          outlier={isOutlier(row, 'error_rate')}
          label={outlier}
        />
      ),
    },
    {
      id: 'active',
      header: t('instance:list.columns.active'),
      value: (row) => row.figures?.active ?? null,
      kind: 'count',
      sortable: true,
      width: 72,
    },
    {
      id: 'cpu',
      header: t('instance:list.columns.cpu'),
      value: (row) => row.figures?.cpu ?? null,
      kind: 'ratio',
      sortable: true,
      width: 120,
      align: 'start',
      fill: true,
      render: (row) => (
        <Meter value={row.figures?.cpu ?? null} outlier={isOutlier(row, 'cpu')} label={outlier} />
      ),
    },
    {
      id: 'heap',
      header: t('instance:list.columns.heap'),
      value: (row) => row.figures?.heap_ratio ?? null,
      kind: 'ratio',
      sortable: true,
      width: 120,
      align: 'start',
      fill: true,
      render: (row) => <Meter value={row.figures?.heap_ratio ?? null} label={outlier} />,
    },
    {
      id: 'version',
      header: t('instance:header.version'),
      value: (row) => row.instance.version,
      sortable: true,
      width: 96,
      render: (row) => <SafeText value={row.instance.version} />,
    },
    {
      id: 'last_heartbeat_at',
      header: t('instance:list.lastHeartbeat'),
      value: (row) => row.instance.last_heartbeat_at,
      sortable: true,
      width: 120,
      render: (row) => {
        const value = row.instance.last_heartbeat_at;
        const at = value === null ? NaN : Date.parse(value);
        return Number.isFinite(at) ? (
          <time dateTime={value ?? undefined} title={format.dateTimeWithOffset(at)}>
            {format.relative(at, now)}
          </time>
        ) : (
          <SafeText value={null} />
        );
      },
    },
    {
      id: 'agent_version',
      header: t('instance:header.agentVersion'),
      value: (row) => row.instance.agent_version,
      defaultHidden: true,
      width: 128,
      render: (row) => {
        const compat = compatOf(row.instance);
        return (
          <span data-compat={compat ?? undefined}>
            <SafeText value={row.instance.agent_version} />
            {compat === 'old' ? (
              <span className="instance-warning instance-warning--warn">
                {t('instance:list.compatOld')}
              </span>
            ) : compat === 'unsupported' ? (
              <span className="instance-warning instance-warning--error">
                {t('instance:list.compatUnsupported')}
              </span>
            ) : null}
          </span>
        );
      },
    },
    {
      id: 'host',
      header: t('instance:header.host'),
      value: (row) => row.instance.host,
      sortable: true,
      defaultHidden: true,
      width: 128,
      grow: 1,
      render: (row) => <SafeText value={row.instance.host} />,
    },
    {
      id: 'uptime',
      header: t('instance:header.uptime'),
      value: (row) => uptimeMs(row.instance, now),
      kind: 'ms',
      sortable: true,
      defaultHidden: true,
      width: 88,
      render: (row) => {
        const uptime = uptimeMs(row.instance, now);
        return uptime === null ? <SafeText value={null} /> : <span>{format.duration(uptime)}</span>;
      },
    },
    {
      id: 'ip_mode',
      header: t('instance:list.ipMode'),
      value: (row) => ipModeOf(row.instance),
      defaultHidden: true,
      width: 96,
      render: (row) => {
        switch (ipModeOf(row.instance)) {
          case 'full':
            return t('instance:header.ipMode.full');
          case 'masked':
            return t('instance:header.ipMode.masked');
          case 'off':
            return t('instance:header.ipMode.off');
          case null:
            return <SafeText value={null} />;
        }
      },
    },
    {
      id: 'virtual_threads',
      header: t('instance:list.virtualThreads'),
      value: (row) => virtualThreadMode(row.instance),
      defaultHidden: true,
      width: 104,
      render: (row) => {
        switch (virtualThreadMode(row.instance)) {
          case 'on':
            return t('instance:header.virtualThreads.on');
          case 'off':
            return t('instance:header.virtualThreads.off');
          case null:
            return <SafeText value={null} />;
        }
      },
    },
  ];

  const pageState = query.isError
    ? 'error'
    : query.data === undefined
      ? 'loading'
      : list.length === 0
        ? 'empty'
        : 'ready';

  const meta: ReactNode =
    query.data === undefined || list.length === 0 ? undefined : (
      <>
        <span className="instance-count" data-testid="instances-count">
          {t('instance:list.count', { count: list.length })}
        </span>
        {counts.map(({ state: status, count }) => (
          <span
            key={status}
            className={`instance-count instance-count--${status.toLowerCase()}`}
            data-state={status}
            data-count={count}
          >
            <span className="instance-count__dot" aria-hidden="true" />
            {t(STATUS_LABEL_KEYS[status])} <strong>{format.number(count)}</strong>
          </span>
        ))}
      </>
    );

  return (
    <section
      className="instance-page"
      data-testid="instances-page"
      data-state={pageState}
      aria-labelledby="instances-title"
    >
      <PageHeader
        titleId="instances-title"
        title={t('instance:list.title')}
        meta={meta}
        description={t('instance:list.description')}
      />
      {query.isError ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
          data-testid="instances-error"
        />
      ) : (
        <Card
          title={t('instance:list.tableTitle')}
          description={t('instance:list.tableDescription')}
          actions={<div ref={setToolbarHost} className="instance-table-toolbar" />}
          flush
          data-testid="instances-table"
          className="instance-health"
        >
          {compare.isError && query.data !== undefined && list.length > 0 ? (
            <div className="instance-health__notice">
              <Notice
                tone="warn"
                actions={
                  <button
                    type="button"
                    className="control-button control-button--dense"
                    onClick={() => {
                      void compare.refetch();
                    }}
                  >
                    {t('common:component.error.retry')}
                  </button>
                }
                data-testid="instances-figures-error"
              >
                {t('instance:list.figuresFailed')}
              </Notice>
            </div>
          ) : null}
          <DataTable<HealthRow>
            tableId="instances-health"
            caption={t('instance:list.title')}
            columns={columns}
            rows={rows}
            rowKey={(row) => String(row.instance.instance_id)}
            dataComplete
            loading={query.data === undefined}
            onRowOpen={(row) => {
              void navigate(detailUrl(row.instance));
            }}
            empty={{
              title: t('instance:list.empty.title'),
              description: t('instance:list.empty.description'),
            }}
            toolbarTarget={toolbarHost}
            rowAttributes={(row) => ({
              'data-testid': `instances-row-${String(row.instance.instance_id)}`,
              'data-state': row.instance.state,
            })}
          />
        </Card>
      )}
    </section>
  );
}
