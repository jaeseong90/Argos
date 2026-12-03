// SPDX-License-Identifier: Apache-2.0
//
// Tabs of the service hub (docs/15 §9.13, 05 §2.5-2 교차 뷰): SQL, external calls, error groups,
// instances and representative transactions, as URL state (`tab=`). The raw window note heads the
// card: the SQL statements, outgoing calls and instances come from the raw rows of the last 24 h of
// the range at most (docs/14 §4.8).
//
// - SQL (`stats-top-sql`): the service's statements with the share of its transactions that ran
//   each, and per statement the JDBC target and the exact per-execution figures over all services
//   from the SQL list (average and rows; its p95 is a bucket estimate, C-14, and stays on the SQL
//   detail). The API records executions per statement, not per service and request, so the
//   tab cannot show "executions per request" nor an N+1 badge (the transaction detail shows N+1
//   per request).
// - External calls (`stats-top-external`), error groups (`stats-top-errors`), instances
//   (`stats-by-instance`, names from the instance list).
// - Representative transactions (`stats-representative-tx`): the slowest, the latest failed and a
//   typical request near p50 of the raw window, each opening its transaction detail.
import { useMemo, useRef, type KeyboardEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { errorInfo } from '../../../../api/errors';
import type { ServiceDetail, StatsBreakdown } from '../../../../api/stats';
import type { TransactionSearchRow } from '../../../../api/transactionSearch';
import { untrusted, type Untrusted } from '../../../../api/untrusted';
import { DataTable, type DataTableColumn } from '../../../../components/DataTable';
import { ErrorState } from '../../../../components/ErrorState';
import { SafeText } from '../../../../components/SafeText';
import { useFormat } from '../../../../i18n/format';
import { SERVICE_DETAIL_TABS } from '../../../../state/urlState';
import { BreakdownTable } from '../../common/BreakdownTable';
import { StatsValue } from '../../common/cells';
import { linkColumn, numberColumn } from '../../common/columns';
import type { StatsQueryResult } from '../../common/data';
import { RawWindowNote } from '../../common/DetailParts';
import { namedInstanceRows } from '../../common/instances';

import type { RepresentativeRows } from './hubData';
import type { HubSqlRow, RepresentativeKind } from './hubModel';

export type HubTab = (typeof SERVICE_DETAIL_TABS)[number];

export interface HubTabsProps {
  readonly appId: number;
  readonly detail: ServiceDetail;
  readonly tab: HubTab;
  readonly onTab: (tab: HubTab) => void;
  readonly sqlRows: readonly HubSqlRow[];
  /** The SQL list request that names targets and per-execution figures. */
  readonly sqlStatus: 'loading' | 'error' | 'ready';
  readonly instanceNames: ReadonlyMap<number, Untrusted>;
  readonly representative: StatsQueryResult<RepresentativeRows>;
  readonly links: {
    readonly sql: (sqlId: string) => string;
    readonly external: (hostId: string) => string;
    readonly errorGroup: (groupId: string) => string;
    readonly instance: (instanceId: number) => string;
    readonly transaction: (row: TransactionSearchRow) => string;
  };
}

/** One representative transaction with the reason it was chosen. */
interface RepresentativeRow {
  readonly which: RepresentativeKind;
  readonly row: TransactionSearchRow;
}

function TabPanel({ tab, children }: { readonly tab: HubTab; readonly children: ReactNode }) {
  return (
    <div
      className="hub-tabpanel"
      role="tabpanel"
      id={`service-hub-panel-${tab}`}
      aria-labelledby={`service-hub-tab-${tab}`}
      data-testid={`service-hub-panel-${tab}`}
    >
      {children}
    </div>
  );
}

function SqlTable({
  rows,
  status,
  href,
}: {
  readonly rows: readonly HubSqlRow[];
  readonly status: 'loading' | 'error' | 'ready';
  readonly href: (sqlId: string) => string;
}) {
  const { t } = useTranslation(['common', 'stats']);
  const navigate = useNavigate();
  const columns = useMemo<DataTableColumn<HubSqlRow>[]>(
    () => [
      linkColumn<HubSqlRow>({
        id: 'name',
        header: t('stats:columns.sql'),
        value: (row) => row.name ?? row.id,
        href: (row) => href(row.id),
        onNavigate: (path) => {
          void navigate(path);
        },
        mono: true,
        maxLines: 1,
        hideable: false,
        // The tab card is about 800 px wide at 1366: every column fits without a scrollbar.
        width: 200,
      }),
      {
        id: 'db',
        header: t('stats:columns.db'),
        value: (row) => row.db?.name ?? row.db?.host ?? row.db?.target ?? null,
        width: 100,
        render: (row) => (
          <span className="hub-db">
            <SafeText
              value={row.db === null ? null : (row.db.name ?? row.db.host ?? row.db.target)}
            />
            {row.moreDbs > 0 ? (
              <span className="stats-badge">
                {t('stats:hub.sql.moreDbs', { count: row.moreDbs })}
              </span>
            ) : null}
          </span>
        ),
      },
      {
        id: 'share',
        header: t('stats:hub.sql.share'),
        kind: 'ratio',
        value: (row) => row.share,
        sortable: true,
        width: 150,
        render: (row) => (
          <span className="hub-share">
            <span className="hub-share__track" aria-hidden="true">
              <span
                className="hub-share__fill"
                style={{ width: `${String(Math.min(100, (row.share ?? 0) * 100))}%` }}
              />
            </span>
            <StatsValue value={row.share} unit="ratio" />
          </span>
        ),
      },
      numberColumn<HubSqlRow>({
        id: 'count',
        header: t('stats:hub.sql.transactions'),
        unit: 'count',
        value: (row) => row.count,
        sortable: true,
        rangeFilter: false,
        width: 96,
      }),
      numberColumn<HubSqlRow>({
        id: 'avg_ms',
        header: t('stats:hub.sql.avgPerExec'),
        unit: 'ms',
        value: (row) => row.avgMs,
        sortable: true,
        rangeFilter: false,
        width: 96,
      }),
      numberColumn<HubSqlRow>({
        id: 'rows',
        header: t('stats:hub.sql.rowsPerExec'),
        unit: 'none',
        value: (row) => row.rowsPerExec,
        sortable: true,
        rangeFilter: false,
        width: 88,
      }),
    ],
    [t, href, navigate],
  );
  return (
    <section
      className="stats-section"
      aria-labelledby="stats-top-sql-title"
      data-testid="stats-top-sql-section"
    >
      <h2 id="stats-top-sql-title" className="visually-hidden">
        {t('stats:services.cross.sql')}
      </h2>
      <p className="hub-muted" data-testid="service-hub-sql-note">
        {status === 'error' ? t('stats:hub.sql.noteFailed') : t('stats:hub.sql.note')}
      </p>
      <DataTable
        tableId="stats-top-sql"
        caption={t('stats:services.cross.sql')}
        columns={columns}
        rows={rows}
        rowKey={(row) => row.id}
        dataComplete
        density="dense"
        loading={status === 'loading'}
        empty={{ title: t('stats:services.cross.sqlEmpty') }}
      />
    </section>
  );
}

function RepresentativeTable({
  query,
  transactionHref,
  instanceNames,
}: {
  readonly query: StatsQueryResult<RepresentativeRows>;
  readonly transactionHref: (row: TransactionSearchRow) => string;
  readonly instanceNames: ReadonlyMap<number, Untrusted>;
}) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  const navigate = useNavigate();
  const data = query.data;
  const rows = useMemo<RepresentativeRow[]>(() => {
    if (data === null) return [];
    const out: RepresentativeRow[] = [];
    for (const which of ['slowest', 'error', 'typical'] as const) {
      for (const row of data[which]) {
        out.push({ which, row });
      }
    }
    return out;
  }, [data]);
  const columns = useMemo<DataTableColumn<RepresentativeRow>[]>(() => {
    const whichLabel = (which: RepresentativeKind): string =>
      which === 'slowest'
        ? t('stats:hub.representative.slowest')
        : which === 'error'
          ? t('stats:hub.representative.error')
          : t('stats:hub.representative.typical');
    return [
      {
        id: 'which',
        header: t('stats:hub.representative.which'),
        value: (row) => whichLabel(row.which),
        width: 120,
      },
      linkColumn<RepresentativeRow>({
        id: 'ts',
        header: t('stats:related.ts'),
        value: (row) => {
          const ms = Date.parse(row.row.ts);
          return Number.isFinite(ms) ? format.dateTime(ms) : row.row.ts;
        },
        href: (row) => transactionHref(row.row),
        onNavigate: (path) => {
          void navigate(path);
        },
        hideable: false,
        width: 190,
      }),
      numberColumn<RepresentativeRow>({
        id: 'elapsed_ms',
        header: t('stats:related.elapsed'),
        unit: 'ms',
        value: (row) => row.row.elapsed_ms,
        sortable: true,
        rangeFilter: false,
      }),
      {
        id: 'composition',
        header: t('stats:hub.representative.composition'),
        value: (row) => row.row.sql_time_ms,
        width: 160,
        render: (row) => {
          const total = Math.max(1, row.row.elapsed_ms);
          const sql = Math.min(100, (row.row.sql_time_ms / total) * 100);
          const ext = Math.min(100 - sql, (row.row.ext_time_ms / total) * 100);
          return (
            <span
              className="hub-stack hub-stack--cell"
              role="img"
              aria-label={t('stats:hub.representative.compositionLabel', {
                sql: format.duration(row.row.sql_time_ms),
                ext: format.duration(row.row.ext_time_ms),
              })}
              data-testid="service-hub-tx-composition"
            >
              <span
                className="hub-stack__part hub-color--sql"
                style={{ width: `${String(sql)}%` }}
              />
              <span
                className="hub-stack__part hub-color--ext"
                style={{ width: `${String(ext)}%` }}
              />
              <span
                className="hub-stack__part hub-color--rest"
                style={{ width: `${String(100 - sql - ext)}%` }}
              />
            </span>
          );
        },
      },
      {
        id: 'http_status',
        header: t('stats:hub.representative.status'),
        value: (row) => (row.row.http_status > 0 ? String(row.row.http_status) : null),
        width: 80,
      },
      {
        id: 'instance',
        header: t('stats:columns.instance'),
        value: (row) =>
          row.row.instance ??
          instanceNames.get(row.row.instance_id) ??
          untrusted(String(row.row.instance_id)),
        width: 140,
      },
    ];
  }, [t, format, navigate, transactionHref, instanceNames]);
  if (query.status === 'error' && data === null) {
    return (
      <ErrorState
        compact
        error={errorInfo(query.error)}
        onRetry={query.retry}
        data-testid="service-hub-representative-error"
      />
    );
  }
  return (
    <section
      className="stats-section"
      aria-labelledby="stats-representative-title"
      data-testid="stats-representative-tx-section"
    >
      <h2 id="stats-representative-title" className="visually-hidden">
        {t('stats:hub.representative.title')}
      </h2>
      <p className="hub-muted">{t('stats:hub.representative.note')}</p>
      <DataTable
        tableId="stats-representative-tx"
        caption={t('stats:hub.representative.title')}
        columns={columns}
        rows={rows}
        rowKey={(row) => `${row.which}:${row.row.tx_id}`}
        dataComplete
        density="dense"
        loading={query.status === 'loading'}
        rowAttributes={(row) => ({ 'data-which': row.which })}
        onRowOpen={(row) => {
          void navigate(transactionHref(row.row));
        }}
        empty={{ title: t('stats:hub.representative.empty') }}
      />
    </section>
  );
}

export function HubTabs({
  appId,
  detail,
  tab,
  onTab,
  sqlRows,
  sqlStatus,
  instanceNames,
  representative,
  links,
}: HubTabsProps) {
  const { t } = useTranslation(['common', 'stats']);
  const tabRefs = useRef(new Map<HubTab, HTMLButtonElement>());
  const counts: Readonly<Record<HubTab, number | null>> = {
    sql: detail.top_sql.length,
    external: detail.top_external.length,
    errors: detail.top_error_groups.length,
    instances: detail.by_instance.length,
    transactions: null,
  };
  const label = (value: HubTab): string => {
    switch (value) {
      case 'sql':
        return t('stats:services.cross.sqlTab');
      case 'external':
        return t('stats:services.cross.externalTab');
      case 'errors':
        return t('stats:services.cross.errorsTab');
      case 'instances':
        return t('stats:hub.tabs.instances');
      case 'transactions':
        return t('stats:hub.tabs.transactions');
    }
  };
  const instances = useMemo<StatsBreakdown[]>(
    () => namedInstanceRows(detail.by_instance, instanceNames),
    [detail.by_instance, instanceNames],
  );
  const onKeyDown = (event: KeyboardEvent<HTMLButtonElement>): void => {
    const index = SERVICE_DETAIL_TABS.indexOf(tab);
    let next: HubTab | undefined;
    if (event.key === 'ArrowRight')
      next = SERVICE_DETAIL_TABS[(index + 1) % SERVICE_DETAIL_TABS.length];
    if (event.key === 'ArrowLeft') {
      next =
        SERVICE_DETAIL_TABS[(index - 1 + SERVICE_DETAIL_TABS.length) % SERVICE_DETAIL_TABS.length];
    }
    if (event.key === 'Home') next = SERVICE_DETAIL_TABS[0];
    if (event.key === 'End') next = SERVICE_DETAIL_TABS.at(-1);
    if (next !== undefined) {
      event.preventDefault();
      onTab(next);
      tabRefs.current.get(next)?.focus();
    }
  };

  let panel: ReactNode;
  switch (tab) {
    case 'sql':
      panel = <SqlTable rows={sqlRows} status={sqlStatus} href={links.sql} />;
      break;
    case 'external':
      panel = (
        <BreakdownTable
          tableId="stats-top-external"
          title={t('stats:services.cross.external')}
          nameHeader={t('stats:columns.host')}
          rows={detail.top_external}
          metrics={['count', 'errors', 'avg_ms']}
          href={(row) => links.external(row.id)}
          mono
          note={t('stats:hub.external.note')}
          emptyText={t('stats:services.cross.externalEmpty')}
        />
      );
      break;
    case 'errors':
      panel = (
        <BreakdownTable
          tableId="stats-top-errors"
          title={t('stats:services.cross.errors')}
          nameHeader={t('stats:columns.errorGroup')}
          rows={detail.top_error_groups}
          metrics={['count', 'share']}
          href={(row) => links.errorGroup(row.id)}
          mono
          emptyText={t('stats:services.cross.errorsEmpty')}
        />
      );
      break;
    case 'instances':
      panel = (
        <BreakdownTable
          tableId="stats-by-instance"
          title={t('stats:breakdown.byInstance')}
          nameHeader={t('stats:columns.instance')}
          rows={instances}
          href={(row) => (/^\d{1,10}$/.test(row.id) ? links.instance(Number(row.id)) : null)}
          emptyText={t('stats:breakdown.rawEmpty')}
        />
      );
      break;
    case 'transactions':
      panel =
        detail.raw_window === null ? (
          <RawWindowNote window={null} />
        ) : (
          <RepresentativeTable
            query={representative}
            transactionHref={links.transaction}
            instanceNames={instanceNames}
          />
        );
      break;
  }

  return (
    <section
      className="hub-card hub-tabs-card"
      aria-label={t('stats:services.cross.label')}
      data-testid="service-hub-tabs"
      data-app={appId}
    >
      <div className="hub-tabs" role="tablist" aria-label={t('stats:services.cross.label')}>
        {SERVICE_DETAIL_TABS.map((value) => {
          const selected = value === tab;
          const count = counts[value];
          return (
            <button
              key={value}
              ref={(element) => {
                if (element === null) tabRefs.current.delete(value);
                else tabRefs.current.set(value, element);
              }}
              type="button"
              role="tab"
              id={`service-hub-tab-${value}`}
              aria-selected={selected}
              // Only the shown panel exists: a reference to a missing id is invalid ARIA.
              aria-controls={selected ? `service-hub-panel-${value}` : undefined}
              tabIndex={selected ? 0 : -1}
              className="hub-tab"
              onClick={() => {
                if (!selected) onTab(value);
              }}
              onKeyDown={onKeyDown}
              data-testid={`stats-cross-tab-${value}`}
            >
              {label(value)}
              {count === null ? null : <span className="hub-tab__count">{count}</span>}
            </button>
          );
        })}
      </div>
      {tab === 'errors' || tab === 'transactions' ? null : (
        <RawWindowNote window={detail.raw_window} />
      )}
      <TabPanel key={tab} tab={tab}>
        {panel}
      </TabPanel>
    </section>
  );
}
