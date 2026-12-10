// SPDX-License-Identifier: Apache-2.0
//
// Top queries of a database (docs/21 §2 "상위 200 + 기타", §8 (2) "상위 쿼리", ADR-0011 C-306): the
// normalized statements of the window by total time, with calls, average time, rows, errors,
// their share of the database's statement time and the engine's own columns (only those some row
// reports). The "Other queries" row (signature 0, everything past the top 200) always stays last
// and has no page. SQL Server can group statements by stored procedure. The statement text is the
// masked normalized SQL from the server, shown as text (SafeText, one line, full text on the query
// page).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DatabaseVendor } from '../../../api/databases';
import { DataTable, type DataTableColumn, type SortSpec } from '../../../components/DataTable';
import type { ApiErrorInfo } from '../../../components/ErrorState';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { previousTableColumns, type PreviousCell } from '../analysis/DetailBlocks';

import {
  engineColumnUnit,
  engineColumnValue,
  filterQueryRows,
  groupByProcedure,
  reportedEngineColumns,
  sortQueryRows,
  viewRows,
  type QueryMetricRow,
  type QueryMetricView,
  type QuerySortKey,
} from './queryMetrics';

const SORT_KEYS: readonly string[] = [
  'total_time',
  'calls',
  'avg_time',
  'rows',
  'errors',
  'time_share',
];

export interface QueryMetricsTableProps {
  readonly rows: readonly QueryMetricRow[];
  readonly vendor: DatabaseVendor;
  readonly sort: { readonly key: QuerySortKey; readonly desc: boolean };
  readonly onSortChange: (sort: { readonly key: QuerySortKey; readonly desc: boolean }) => void;
  /** Text filter on signature, text and procedure. */
  readonly q?: string;
  /** SQL Server: show statements grouped by stored procedure. */
  readonly byProcedure?: boolean;
  readonly queryHref: (signature: string) => string;
  readonly loading?: boolean;
  readonly error?: ApiErrorInfo | null;
  readonly onRetry?: () => void;
  /** The window had more statements than the top 200 (the Other row carries them). */
  readonly truncated?: boolean;
  /**
   * The change of each listed query against the previous period of the same length (docs/26
   * §2.2): adds the share change and average latency change columns.
   */
  readonly previous?: ReadonlyMap<string, PreviousCell> | null;
}

export function QueryMetricsTable({
  rows,
  vendor,
  sort,
  onSortChange,
  q = '',
  byProcedure = false,
  queryHref,
  loading = false,
  error = null,
  onRetry,
  truncated = false,
  previous = null,
}: QueryMetricsTableProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const views = useMemo(() => viewRows(rows), [rows]);
  const filtered = useMemo(() => filterQueryRows(views, q), [views, q]);
  const sorted = useMemo(() => sortQueryRows(filtered, sort.key, sort.desc), [filtered, sort]);
  const engine = useMemo(() => reportedEngineColumns(vendor, rows), [vendor, rows]);
  const procedures = useMemo(
    () => (byProcedure ? groupByProcedure(views) : []),
    [byProcedure, views],
  );

  const columns: DataTableColumn<QueryMetricView>[] = [
    {
      id: 'text',
      header: t('dbm:queries.statement'),
      value: (row) => row.text ?? row.signature,
      grow: 4,
      minWidth: 280,
      render: (row) =>
        row.isOther ? (
          <span className="dbm-muted" data-testid="dbm-query-other">
            {t('dbm:queries.other')}
          </span>
        ) : (
          <span className="dbm-waitbar-cell">
            <Link
              to={queryHref(row.signature)}
              className="dbm-sql-cell"
              data-testid="dbm-query-link"
            >
              {row.text === null ? (
                <span className="dbm-muted">
                  {t('dbm:queries.textUnknown', { signature: row.signature })}
                </span>
              ) : (
                <SafeText value={row.text} maxLines={1} mono />
              )}
            </Link>
            {row.procedure !== null && (
              <span className="dbm-proc">
                <SafeText value={row.procedure} mono />
              </span>
            )}
          </span>
        ),
    },
    {
      id: 'database',
      header: t('dbm:queries.database'),
      value: (row) => row.database,
      width: 120,
      hideable: true,
      render: (row) => (row.database === null ? '—' : <SafeText value={row.database} />),
    },
    {
      id: 'time_share',
      header: t('dbm:queries.timeShare'),
      value: (row) => row.timeShare,
      kind: 'ratio',
      sortable: true,
      width: 110,
      align: 'end',
      render: (row) =>
        row.timeShare === null ? (
          '—'
        ) : (
          <span className="dbm-share">
            <span className="dbm-share__track" aria-hidden="true">
              <span
                className="dbm-share__fill"
                style={{ width: `${String(row.timeShare * 100)}%`, display: 'block' }}
              />
            </span>
            <span className="dbm-share__value">{format.number(row.timeShare * 100, 1)}%</span>
          </span>
        ),
    },
    {
      id: 'total_time',
      header: t('dbm:queries.totalTime'),
      value: (row) => row.totalTimeMs,
      kind: 'ms',
      sortable: true,
      align: 'end',
    },
    {
      id: 'calls',
      header: t('dbm:queries.calls'),
      value: (row) => row.calls,
      kind: 'count',
      sortable: true,
      align: 'end',
    },
    {
      id: 'avg_time',
      header: t('dbm:queries.avgTime'),
      value: (row) => row.avgTimeMs,
      kind: 'ms',
      sortable: true,
      align: 'end',
    },
    {
      id: 'rows',
      header: t('dbm:queries.rows'),
      value: (row) => row.rows,
      kind: 'count',
      sortable: true,
      align: 'end',
    },
    {
      id: 'errors',
      header: t('dbm:queries.errors'),
      value: (row) => row.errors,
      kind: 'count',
      sortable: true,
      align: 'end',
      hideable: true,
    },
    ...(previous === null
      ? []
      : previousTableColumns<QueryMetricView>(previous, {
          share: t('dbm:analysis.detail.shareChange'),
          avg: t('dbm:analysis.detail.avgChange'),
        })),
    ...engine.map((column): DataTableColumn<QueryMetricView> => ({
      id: column,
      header: t(`dbm:queries.engine.${column}`),
      value: (row) => engineColumnValue(column, row.engine[column] ?? null),
      kind: engineColumnUnit(column),
      sortable: true,
      align: 'end',
      hideable: true,
    })),
  ];

  const spec: SortSpec = { id: sort.key, desc: sort.desc };
  return (
    <div className="dbm-panel">
      {byProcedure && procedures.length > 0 && (
        <section aria-label={t('dbm:queries.procedures')} data-testid="dbm-procedures">
          <h3 className="dbm-install__purpose">{t('dbm:queries.procedures')}</h3>
          <ul className="dbm-items">
            {procedures.map((group) => (
              <li key={group.procedure} className="dbm-item" data-testid="dbm-procedure">
                <span>
                  <SafeText value={group.procedure} mono />
                </span>
                <span className="dbm-num">
                  {t('dbm:queries.statements', { count: group.statements.length })}
                </span>
                <span className="dbm-num">
                  {group.totalTimeMs === null ? '—' : format.duration(group.totalTimeMs)}
                  {group.timeShare === null ? '' : ` · ${format.number(group.timeShare * 100, 1)}%`}
                </span>
                <span className="dbm-num">
                  {group.calls === null ? '—' : t('dbm:queries.callsCount', { count: group.calls })}
                </span>
              </li>
            ))}
          </ul>
        </section>
      )}
      <DataTable<QueryMetricView>
        tableId="dbm-queries"
        caption={t('dbm:queries.title')}
        columns={columns}
        rows={sorted}
        rowKey={(row) => row.signature}
        sort={spec}
        onSortChange={(next) => {
          if (next !== null && (SORT_KEYS.includes(next.id) || engine.includes(next.id as never))) {
            onSortChange({ key: next.id as QuerySortKey, desc: next.desc });
          }
        }}
        loading={loading}
        error={error}
        {...(onRetry === undefined ? {} : { onRetry })}
        truncated={truncated}
        empty={{ title: t('dbm:queries.empty'), compact: true }}
        rowAttributes={(row) => ({
          'data-signature': row.signature,
          'data-other': row.isOther ? 'true' : undefined,
        })}
      />
    </div>
  );
}
