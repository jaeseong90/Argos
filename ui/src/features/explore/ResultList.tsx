// SPDX-License-Identifier: Apache-2.0
//
// The list of the transaction explorer (docs/15 §9.13): the server search's rows (at most 1,000, in
// server order: slowest first by default, latest first selectable) in the shared DataTable — time,
// response time with its composition bar (SQL / external / code from sql_time_ms, ext_time_ms and
// elapsed_ms, the bar's length relative to the slowest listed row), service, HTTP status, instance
// and error, more columns in the chooser (`cols=`), include/exclude into conditions, keyboard
// Up/Down/Enter. "Group by" orders the rows by instance or by error class (largest group first,
// "no error" last) with a strip of the groups (count, average, longest, errors; a click keeps only
// that group). A row opens the transaction detail with `ts` and `back` (this explorer URL), and the
// order shown is remembered, so the detail's previous / next follow it (ADR-0010 C-206). CSV is the
// server export of the same search (C-205 (1)). Collected strings render through SafeText (SEC-60).
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { ErrorInfo } from '../../api/errors';
import type { SearchSort } from '../../api/transactionSearch';
import { Card } from '../../components/Card';
import { CompositionBar } from '../../components/CompositionBar';
import { DataTable, type DataTableColumn, type SortSpec } from '../../components/DataTable';
import type { CellFilter } from '../../components/filters';
import { InfoTip } from '../../components/InfoTip';
import { InstanceName } from '../../components/InstanceName';
import { QualifiedName } from '../../components/QualifiedName';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { ValueText } from '../../components/ValueText';
import type { Filter } from '../../state/urlState';
import { formatDuration } from '../../utils/format';

import {
  GROUP_BYS,
  httpStatusOf,
  rowComposition,
  rowTime,
  type ExploreRow,
  type GroupBy,
  type RowGroup,
} from './model/explore';
import { formatRowTime } from './model/rowTime';

export { formatRowTime };

/** Column ids (URL `cols=`). */
export const EXPLORE_COLUMN_IDS = [
  'ts',
  'elapsed_ms',
  'service',
  'http_status',
  'instance',
  'error_class',
  'sql_count',
  'sql_time_ms',
  'ext_count',
  'ext_time_ms',
  'version',
  'tx_id',
] as const;

/** Visible column ids of a URL `cols=` value (unknown ids dropped), or undefined for the default. */
export function exploreColumnsFromUrl(cols: string | undefined): string[] | undefined {
  if (cols === undefined) {
    return undefined;
  }
  const known = new Set<string>(EXPLORE_COLUMN_IDS);
  const ids = cols.split(',').filter((id) => known.has(id));
  return ids.length === 0 ? undefined : ids;
}

/** The URL `cols=` of a visible column list; undefined when it is the default set. */
export function exploreColumnsToUrl(
  ids: readonly string[],
  defaults: readonly string[],
): string | undefined {
  const same = ids.length === defaults.length && defaults.every((id) => ids.includes(id));
  return same || ids.length === 0 ? undefined : ids.join(',');
}

/** The composition bar of a row with its accessible name. */
function RowElapsed({ row, maxMs }: { readonly row: ExploreRow; readonly maxMs: number }) {
  const { t, i18n } = useTranslation(['common', 'explore']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const parts = rowComposition(row);
  const ms = (key: string): string =>
    formatDuration(parts.find((p) => p.key === key)?.ms ?? 0, locale);
  return (
    <span className="explore-elapsed" data-testid="explore-row-elapsed" data-ms={row.elapsed_ms}>
      <ValueText value={row.elapsed_ms} unit="ms" className="explore-elapsed__value" />
      <CompositionBar
        parts={parts}
        size="sm"
        scale={maxMs > 0 ? Math.max(0.04, row.elapsed_ms / maxMs) : 1}
        label={t('explore:list.rowComposition', {
          sql: ms('sql'),
          ext: ms('ext'),
          rest: ms('rest'),
        })}
        data-testid="explore-row-composition"
      />
    </span>
  );
}

function buildColumns(
  t: ReturnType<typeof useTranslation<['common', 'explore']>>['t'],
  locale: string,
  maxMs: number,
): DataTableColumn<ExploreRow>[] {
  return [
    {
      id: 'ts',
      header: t('explore:list.columns.time'),
      value: (row) => {
        const ms = rowTime(row);
        return ms === null ? null : formatRowTime(ms, locale);
      },
      sortable: true,
      hideable: false,
      // "Dec 3 12:20:43" (round 4 review: every pixel the fixed columns spare goes to the service);
      // the header names the browser time zone (audit X-06).
      timeZone: true,
      width: 112,
    },
    {
      id: 'elapsed_ms',
      header: t('explore:list.columns.elapsed'),
      value: (row) => row.elapsed_ms,
      kind: 'ms',
      sortable: true,
      hideable: false,
      // The value and its composition bar fill a fixed width: the service next to it takes the
      // spare width (round 3 review P1 2); the bar is a short sketch (audit A-08: 136 px, the
      // service got the 24 px).
      align: 'start',
      fill: true,
      width: 136,
      grow: 0,
      render: (row) => <RowElapsed row={row} maxMs={maxMs} />,
    },
    {
      id: 'service',
      header: t('explore:list.columns.service'),
      value: (row) => row.service,
      filterable: true,
      filterField: 'service',
      filterValue: (row) => row.service_id,
      sortable: false,
      mono: true,
      width: 200,
      grow: 3,
    },
    {
      id: 'http_status',
      header: t('explore:list.columns.http'),
      value: (row) => httpStatusOf(row),
      kind: 'none',
      filterable: true,
      filterField: 'status',
      filterValue: (row) => {
        const code = httpStatusOf(row);
        return code === null ? null : String(code);
      },
      sortable: false,
      // "200" plus the cell's include / exclude buttons (about 36 px, hidden until hover).
      width: 80,
    },
    {
      id: 'instance',
      header: t('explore:list.columns.instance'),
      value: (row) => row.instance,
      filterable: true,
      filterField: 'instance',
      filterValue: (row) => String(row.instance_id),
      sortable: false,
      // "app-01-1:8080" uncut next to the cell's include / exclude buttons; it does not grow. A
      // longer pod name keeps its distinguishing tail (audit X-01).
      width: 140,
      grow: 0,
      render: (row) => <InstanceName name={row.instance} />,
    },
    {
      id: 'error_class',
      header: t('explore:list.columns.error'),
      value: (row) => row.error_class,
      filterable: true,
      filterField: 'error_class',
      filterValue: (row) => row.error_class_id,
      sortable: false,
      mono: true,
      // Narrow while most rows have no error (the dash): at 1366 the service took the cut
      // ("GET /api/v1/r1/items/…", round 4 review); it grows with the width at 1920. The simple
      // class name ("ResourceAccessException", not "ja…"); the full name in the peek (audit A-08).
      width: 96,
      grow: 1,
      render: (row) => <QualifiedName name={row.error_class} mono />,
    },
    {
      id: 'sql_count',
      header: t('explore:list.columns.sqlCount'),
      value: (row) => row.sql_count,
      kind: 'count',
      sortable: false,
      defaultHidden: true,
      width: 64,
    },
    {
      id: 'sql_time_ms',
      header: t('explore:list.columns.sqlTime'),
      value: (row) => row.sql_time_ms,
      kind: 'ms',
      sortable: false,
      defaultHidden: true,
      width: 80,
    },
    {
      id: 'ext_count',
      header: t('explore:list.columns.extCount'),
      value: (row) => row.ext_count,
      kind: 'count',
      sortable: false,
      defaultHidden: true,
      width: 72,
    },
    {
      id: 'ext_time_ms',
      header: t('explore:list.columns.extTime'),
      value: (row) => row.ext_time_ms,
      kind: 'ms',
      sortable: false,
      defaultHidden: true,
      width: 88,
    },
    {
      id: 'version',
      header: t('explore:list.columns.version'),
      value: (row) => row.version,
      filterable: true,
      filterField: 'version',
      filterValue: (row) => row.version_id,
      sortable: false,
      mono: true,
      defaultHidden: true,
      width: 96,
    },
    {
      id: 'tx_id',
      header: t('explore:list.columns.txId'),
      value: (row) => row.tx_id,
      sortable: false,
      defaultHidden: true,
      mono: true,
      width: 160,
    },
  ];
}

export type ListState = 'idle' | 'loading' | 'ready' | 'empty' | 'error';

export interface ResultListProps {
  readonly state: ListState;
  /** Rows in display order (grouped when grouping). */
  readonly rows: readonly ExploreRow[];
  readonly groups: readonly RowGroup[] | null;
  readonly total: number | null;
  readonly truncated: boolean;
  readonly sort: SearchSort;
  readonly groupBy: GroupBy;
  readonly onGroupBy: (groupBy: GroupBy) => void;
  readonly onSort: (sort: string | undefined) => void;
  readonly filters: readonly Filter[];
  readonly onCellFilter: (cell: CellFilter) => void;
  readonly onGroupFilter: (group: RowGroup) => void;
  readonly cols: string | undefined;
  readonly onCols: (cols: string | undefined) => void;
  readonly onOpen: (row: ExploreRow) => void;
  readonly onExportCsv: (() => void) | undefined;
  readonly csvBusy: boolean;
  readonly error: ErrorInfo | null;
  readonly onRetry: () => void;
  readonly impossible: boolean;
  /** Notes above the table (unapplied conditions, CSV errors). */
  readonly notes?: ReactNode;
  /** Height of the list's rows area in px (the list fills the window). */
  readonly maxHeight?: number;
}

export function ResultList({
  state,
  rows,
  groups,
  total,
  truncated,
  sort,
  groupBy,
  onGroupBy,
  onSort,
  filters,
  onCellFilter,
  onGroupFilter,
  cols,
  onCols,
  onOpen,
  onExportCsv,
  csvBusy,
  error,
  onRetry,
  impossible,
  notes,
  maxHeight = 560,
}: ResultListProps) {
  const { t, i18n } = useTranslation(['common', 'explore']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const maxMs = rows.reduce((max, row) => Math.max(max, row.elapsed_ms), 0);
  const columns = useMemo(() => buildColumns(t, locale, maxMs), [t, locale, maxMs]);
  const defaultVisible = useMemo(
    () => columns.filter((c) => c.defaultHidden !== true).map((c) => c.id),
    [columns],
  );
  const visible = exploreColumnsFromUrl(cols) ?? defaultVisible;
  const order = sort === 'ts:desc' ? t('explore:list.order.ts') : t('explore:list.order.elapsed');
  const countText =
    state !== 'ready' && state !== 'empty'
      ? null
      : truncated && total !== null
        ? t('explore:list.countTop', { order, shown: rows.length, total })
        : t('explore:list.countAll', { order, count: rows.length });

  const toolbar = (
    <span className="explore-list__tools">
      <Segmented<GroupBy>
        ariaLabel={t('explore:list.groupBy')}
        value={groupBy}
        options={GROUP_BYS.map((option) => ({
          value: option,
          label: t(`explore:list.group.${option}`),
          'data-testid': `explore-group-${option}`,
        }))}
        onChange={onGroupBy}
        dense
        data-testid="explore-group-by"
      />
      {countText === null ? null : (
        <span
          className="explore-list__count"
          data-testid="explore-list-count"
          data-total={total ?? ''}
        >
          {countText}
        </span>
      )}
      {truncated && rows.length > 0 ? (
        <InfoTip label={t('explore:list.truncatedLabel')} data-testid="explore-list-truncated">
          {t('explore:list.truncated', { shown: rows.length })}
        </InfoTip>
      ) : null}
    </span>
  );

  return (
    <div
      className="explore-list"
      data-testid="explore-list"
      data-state={state}
      data-rows={rows.length}
      data-group={groupBy}
    >
      <Card aria-label={t('explore:list.title')} className="explore-list__card">
        {notes === null || notes === undefined ? null : (
          <div className="explore-list__notes">{notes}</div>
        )}
        {groups === null || groups.length === 0 ? null : (
          <ul
            className="explore-groups"
            aria-label={t('explore:list.groupsLabel')}
            data-testid="explore-groups"
          >
            {groups.map((group) => (
              <li key={group.key}>
                <button
                  type="button"
                  className="explore-group"
                  disabled={group.filter === null}
                  onClick={() => {
                    onGroupFilter(group);
                  }}
                  data-testid="explore-group"
                  data-key={group.key}
                  data-count={group.count}
                >
                  <span className="explore-group__name">
                    {group.noError ? (
                      <span>{t('explore:list.noError')}</span>
                    ) : group.label === null ? (
                      <span>{t('explore:list.unknownError')}</span>
                    ) : (
                      <SafeText value={group.label} />
                    )}
                  </span>
                  <span className="explore-group__stats">
                    {t('explore:list.groupStats', {
                      count: group.count,
                      avg: formatDuration(group.avgMs, locale),
                      max: formatDuration(group.maxMs, locale),
                    })}
                    {group.errors > 0 && !group.noError && groupBy === 'instance' ? (
                      <span className="explore-group__errors">
                        {' · '}
                        {t('explore:list.groupErrors', { count: group.errors })}
                      </span>
                    ) : null}
                  </span>
                </button>
              </li>
            ))}
          </ul>
        )}
        <DataTable<ExploreRow>
          tableId="explore-transactions"
          caption={t('explore:list.caption')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.tx_id}
          sort={{ id: sort === 'ts:desc' ? 'ts' : 'elapsed_ms', desc: true }}
          onSortChange={(next: SortSpec | null) => {
            onSort(next?.id === 'ts' ? 'ts:desc' : undefined);
          }}
          filters={filters}
          onCellFilter={onCellFilter}
          visibleColumns={visible}
          onVisibleColumnsChange={(ids) => {
            onCols(exploreColumnsToUrl(ids, defaultVisible));
          }}
          onRowOpen={onOpen}
          onExportCsv={onExportCsv}
          csvBusy={csvBusy}
          loading={state === 'loading'}
          error={error}
          onRetry={onRetry}
          toolbar={toolbar}
          // The toolbar says "1,000 of 94,334" itself.
          showRowCount={false}
          // A column without a single value (no errors in the list) leaves the view.
          hideEmptyColumns
          empty={{
            title: t('explore:list.noMatch.title'),
            description: impossible
              ? t('explore:list.noMatch.impossible')
              : t('explore:list.noMatch.description'),
            'data-testid': 'explore-list-empty',
          }}
          density="dense"
          maxHeight={maxHeight}
        />
      </Card>
    </div>
  );
}
