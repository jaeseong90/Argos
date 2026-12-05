// SPDX-License-Identifier: Apache-2.0
//
// Top list and table widgets (docs/15 §9.14): the top N of the service, SQL, external host (and,
// for the table, error group) statistics (docs/14 §4.8) by the widget's sort field, for each chosen
// application, merged and cut to N. The top list shows a name, a proportional bar and the value; the
// table is the shared DataTable (client-sorted: the rows are the whole answer). Names are collected
// strings (SafeText); a row links to its statistics detail screen.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../../api/errors';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { SafeText } from '../../../components/SafeText';
import { ValueText } from '../../../components/ValueText';
import { useFormat } from '../../../i18n/format';
import { asSortField, resolveApps, sortUnit, type StatsOptions } from '../definition';

import { combinedState, mergeStatsRows, useStatsRows, type StatsRow, type WidgetEnv } from './data';
import { isNoAccess, WidgetEmpty, WidgetError, WidgetLoading, WidgetNoAccess } from './states';

interface StatsWidgetProps {
  readonly options: StatsOptions;
  readonly env: WidgetEnv;
}

function useMergedRows({ options, env }: StatsWidgetProps) {
  const apps = resolveApps(options.app, env.variables);
  const queries = useStatsRows(options.stats, apps, env, options.sort, options.limit);
  const state = combinedState(queries);
  const rows = mergeStatsRows(
    queries.map((query) => query.data),
    options.sort,
    options.limit,
  );
  return { apps, queries, state, rows };
}

function href(row: StatsRow, carried: string): string {
  return carried === '' ? row.path : `${row.path}?${carried}`;
}

export function TopListWidget(props: StatsWidgetProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const { apps, queries, state, rows } = useMergedRows(props);
  const { options, env } = props;
  if (apps.length === 0) {
    return <WidgetEmpty reason="noApp" />;
  }
  if (state === 'loading') {
    return <WidgetLoading variant="table" />;
  }
  if (state === 'error') {
    return (
      <WidgetError
        error={queries.find((query) => query.isError)?.error}
        onRetry={() => {
          for (const query of queries) {
            void query.refetch();
          }
        }}
      />
    );
  }
  if (rows.length === 0) {
    return <WidgetEmpty reason="noData" />;
  }
  const unit = sortUnit(options.sort);
  const max = Math.max(0, ...rows.map((row) => row.values[options.sort] ?? 0));
  return (
    <ol className="cdash-toplist" data-testid="cdash-widget-toplist">
      {rows.map((row) => {
        const value = row.values[options.sort] ?? null;
        const share = max > 0 && value !== null ? Math.max(1, Math.round((value / max) * 100)) : 0;
        const app = env.appsById.get(row.appId);
        return (
          <li key={row.key} className="cdash-toplist__row" data-testid="cdash-toplist-row">
            <span className="cdash-toplist__name">
              <Link to={href(row, env.carried)} className="cdash-toplist__link">
                <SafeText value={row.name} mono={options.stats !== 'services'} />
              </Link>
              {apps.length > 1 ? (
                <span className="cdash-muted cdash-toplist__app">
                  {app === undefined ? (
                    t('dashboards:widget.unknownApp', { id: row.appId })
                  ) : (
                    <SafeText value={app.name} />
                  )}
                </span>
              ) : null}
              <span className="cdash-toplist__track" aria-hidden="true">
                <span className="cdash-toplist__bar" style={{ width: `${String(share)}%` }} />
              </span>
            </span>
            <span className="cdash-toplist__value">
              <ValueText value={value} unit={unit} />
            </span>
          </li>
        );
      })}
    </ol>
  );
}

/** Columns of a statistics list in the table widget. */
const TABLE_COLUMNS: Readonly<Record<StatsOptions['stats'], readonly string[]>> = {
  services: ['count', 'error_rate', 'avg_ms', 'p95_ms', 'sum_ms'],
  sql: ['count', 'avg_ms', 'p95_ms', 'errors', 'sum_ms'],
  external: ['count', 'p95_ms', 'errors', 'timeouts'],
  errors: ['count', 'last_seen'],
};

export function TableWidget(props: StatsWidgetProps & { readonly height: number }) {
  const { t } = useTranslation(['common', 'dashboards']);
  const format = useFormat();
  const { apps, queries, state, rows } = useMergedRows(props);
  const { options, env } = props;
  if (apps.length === 0) {
    return <WidgetEmpty reason="noApp" />;
  }
  const columns: DataTableColumn<StatsRow>[] = [
    {
      id: 'name',
      header: t(`dashboards:widget.table.name.${options.stats}`),
      value: (row) => row.name,
      sortable: true,
      width: 280,
      render: (row) => (
        <span className="cdash-table__name">
          <Link to={href(row, env.carried)}>
            <SafeText value={row.name} mono={options.stats === 'sql'} />
          </Link>
          {row.detail === null ? null : (
            <span className="cdash-muted">
              <SafeText value={row.detail} />
            </span>
          )}
        </span>
      ),
    },
  ];
  if (apps.length > 1) {
    columns.push({
      id: 'app',
      header: t('dashboards:widget.table.app'),
      value: (row) => env.appsById.get(row.appId)?.name ?? null,
      sortable: true,
      width: 140,
      render: (row) => {
        const app = env.appsById.get(row.appId);
        return app === undefined ? (
          <span>{t('dashboards:widget.unknownApp', { id: row.appId })}</span>
        ) : (
          <SafeText value={app.name} />
        );
      },
    });
  }
  for (const field of TABLE_COLUMNS[options.stats]) {
    if (field === 'last_seen' || field === 'first_seen') {
      columns.push({
        id: field,
        header: t(`dashboards:sorts.${asSortField(field)}`),
        value: (row) => row.values[field] ?? null,
        sortable: true,
        // The header names the browser time zone (audit X-06).
        timeZone: true,
        width: 170,
        render: (row) => {
          const at = row.values[field];
          return at === null || at === undefined || !Number.isFinite(at)
            ? '—'
            : format.dateTime(at);
        },
      });
      continue;
    }
    columns.push({
      id: field,
      header: t(`dashboards:sorts.${asSortField(field)}`),
      value: (row) => row.values[field] ?? null,
      kind: sortUnit(field),
      sortable: true,
      width: 110,
    });
  }
  if (state === 'error' && isNoAccess(queries.find((query) => query.isError)?.error)) {
    return <WidgetNoAccess />;
  }
  return (
    <div className="cdash-table" data-testid="cdash-widget-table">
      <DataTable
        tableId={`custom-dashboard-${options.stats}`}
        caption={t(`dashboards:widget.table.caption.${options.stats}`)}
        columns={columns}
        rows={rows}
        rowKey={(row) => row.key}
        dataComplete
        density="dense"
        maxHeight={props.height}
        loading={state === 'loading'}
        error={state === 'error' ? errorInfo(queries.find((query) => query.isError)?.error) : null}
        onRetry={() => {
          for (const query of queries) {
            void query.refetch();
          }
        }}
        empty={{
          title: t('dashboards:widget.empty.noData.title'),
          description: t('dashboards:widget.empty.noData.description'),
          compact: true,
        }}
      />
    </div>
  );
}
