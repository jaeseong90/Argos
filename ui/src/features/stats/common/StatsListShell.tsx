// SPDX-License-Identifier: Apache-2.0
//
// The list screen of a statistics endpoint (docs/15 §9.7, 05 §2.5-1): sort switch, Top N, the
// screen's own toggles, the source label, the filter scope note and the shared DataTable (server
// sort, value include/exclude, column filters, column chooser, server CSV, keyboard). The table id
// is the root test id (`stats-services`, ...); rows carry the API key in `data-row-key`.
// Layout (ADR-0010 C-271): the page header with a one-line description, the headline, then one
// card holding the controls and the table; the table's toolbar (source, routine limits, rows,
// columns, CSV) sits in the card's toolbar row. Columns listed in `narrowHidden` start hidden on
// screens narrower than WIDE_SCREEN (1366: the names keep their width), unless the URL names the
// visible columns.
import { useMemo, useState, useSyncExternalStore, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import type { StatsCsvRequest } from '../../../api/stats';
import { DataTable, type DataTableColumn, type RowAttributes } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import type { Filter } from '../../../state/urlState';

import { NoComparisonNote } from './cells';
import type { StatsQueryResult } from './data';
import {
  FilterScopeNote,
  LimitSelect,
  PartialNotices,
  SortSegment,
  SourceTip,
  TruncatedNote,
  type SortOption,
} from './ListControls';
import { narrowsOnClient, type ClientFilterResult } from './model';
import { StatsScreen, type StatsScreenState } from './StatsScreen';
import type { StatsListApi } from './useStatsList';

export interface StatsListShellProps<Row extends object> {
  /** Root test id and DataTable id (`stats-services`, `stats-sql`, ...). */
  readonly testId: string;
  readonly title: string;
  /** The one-line plain description under the title. */
  readonly description?: string;
  /** The headline under the header (ListHeadline), when the list has rows. */
  readonly headline?: ReactNode;
  /**
   * The application's trend strip under the headline (AppTrendStrip, round 4 review P3 1), in
   * every state of the list: it answers its own question.
   */
  readonly trend?: ReactNode;
  /** Column ids hidden by default below WIDE_SCREEN (Columns menu shows them). */
  readonly narrowHidden?: readonly string[];
  /** Accessible name of the table. */
  readonly caption: string;
  readonly list: StatsListApi;
  readonly sortOptions: readonly SortOption[];
  /** Toggles of the screen (split by version, new only). */
  readonly extraControls?: ReactNode;
  readonly headerActions?: ReactNode;
  /** Right after the title (StatsScreen `titleAside`): the SQL screen's tab switch. */
  readonly titleAside?: ReactNode;
  /** A block above the list shown in every state (StatsScreen `lead`). */
  readonly lead?: ReactNode;
  readonly query: StatsQueryResult<Row[]>;
  /** The response rows after the URL filters (applyClientFilters). */
  readonly filtered: ClientFilterResult<Row>;
  /** Applied filters the server applied itself (e.g. the single `db` of the SQL list). */
  readonly serverApplied?: readonly Filter[];
  readonly columns: readonly DataTableColumn<Row>[];
  readonly rowKey: (row: Row) => string;
  readonly onRowOpen?: (row: Row) => void;
  readonly rowAttributes?: (row: Row) => RowAttributes;
  /** The CSV export of the same request, or null before the request exists. */
  readonly csv: StatsCsvRequest | null;
  /** Texts of an empty response. */
  readonly empty: { readonly title: string; readonly description: string };
}

/** Screens at least this wide (CSS px) show every default column. */
export const WIDE_SCREEN = 1600;
const WIDE_QUERY = `(min-width: ${String(WIDE_SCREEN)}px)`;

function subscribeWide(onChange: () => void): () => void {
  if (typeof window.matchMedia !== 'function') {
    return () => undefined;
  }
  const media = window.matchMedia(WIDE_QUERY);
  media.addEventListener('change', onChange);
  return () => {
    media.removeEventListener('change', onChange);
  };
}

/** Whether the window is wide (no matchMedia, e.g. a test environment: wide). */
function wideNow(): boolean {
  return typeof window.matchMedia !== 'function' || window.matchMedia(WIDE_QUERY).matches;
}

/** Follows the window width against WIDE_SCREEN. */
export function useWideScreen(): boolean {
  return useSyncExternalStore(subscribeWide, wideNow, () => true);
}

/**
 * Whether no row has a change against the previous range (no `delta` value at all): the table
 * then says so once (NoComparisonNote) and its change cells stay empty (C-211 (3)).
 */
export function noComparison(rows: readonly object[]): boolean {
  return (
    rows.length > 0 &&
    rows.every((row) => {
      const delta = (row as { readonly delta?: Readonly<Record<string, unknown>> | null }).delta;
      return (
        delta === undefined ||
        delta === null ||
        Object.values(delta).every((value) => typeof value !== 'number' || !Number.isFinite(value))
      );
    })
  );
}

export function StatsListShell<Row extends object>({
  testId,
  title,
  description,
  headline,
  trend,
  narrowHidden,
  caption,
  list,
  sortOptions,
  extraControls,
  headerActions,
  titleAside,
  lead,
  query,
  filtered,
  serverApplied = [],
  columns,
  rowKey,
  onRowOpen,
  rowAttributes,
  csv,
  empty,
}: StatsListShellProps<Row>) {
  const { t } = useTranslation(['common', 'stats']);
  const received = query.data?.length ?? 0;
  const narrowed = narrowsOnClient(filtered.applied, serverApplied);
  let state: StatsScreenState;
  if (query.status === 'loading') {
    state = 'loading';
  } else if (query.status === 'error') {
    state = 'error';
  } else if (filtered.rows.length === 0) {
    state = 'empty';
  } else {
    state = 'ready';
  }
  const filteredEmpty = received > 0 && filtered.rows.length === 0;
  // Controlled columns: the URL's `cols=`, else the defaults of the current columns (a column
  // that appears later, such as the version of the split, is shown).
  const wide = useWideScreen();
  const visibleColumns = useMemo(
    () =>
      list.visibleColumns ??
      columns
        .filter(
          (column) =>
            column.defaultHidden !== true &&
            (wide || narrowHidden === undefined || !narrowHidden.includes(column.id)),
        )
        .map((column) => column.id),
    [list.visibleColumns, columns, wide, narrowHidden],
  );
  const [tools, setTools] = useState<HTMLElement | null>(null);
  const meta = query.meta;
  const notices = (
    <>
      <FilterScopeNote narrowed={narrowed} received={received} unapplied={filtered.unapplied} />
      <PartialNotices meta={meta} skipTruncated />
      {list.csvError === null || list.csvError === undefined ? null : (
        <ErrorState compact error={errorInfo(list.csvError)} data-testid="stats-csv-error" />
      )}
    </>
  );
  return (
    <StatsScreen
      testId={testId}
      title={title}
      description={description}
      headline={
        <>
          {state === 'ready' ? headline : null}
          {trend}
        </>
      }
      framed
      framedLabel={caption}
      onToolsTarget={setTools}
      state={state}
      range={list.range}
      error={query.error}
      onRetry={query.retry}
      onNarrowRange={list.narrowRange}
      refreshing={query.refreshing}
      headerActions={headerActions}
      titleAside={titleAside}
      lead={lead}
      empty={{
        title: filteredEmpty ? t('stats:state.filteredTitle') : empty.title,
        description: filteredEmpty ? t('stats:state.filteredDescription') : empty.description,
        onWidenRange: list.widenRange,
        onClearFilters: list.clearFilters,
      }}
      controls={
        <>
          <SortSegment
            options={sortOptions}
            selected={list.sortField}
            onSelect={list.setSortField}
          />
          <LimitSelect value={list.state.limit} onChange={list.setLimit} />
          {extraControls}
        </>
      }
    >
      <div className="stats-list-card__notes">{notices}</div>
      <DataTable
        tableId={testId}
        caption={caption}
        columns={columns}
        rows={filtered.rows}
        rowKey={rowKey}
        sort={list.tableSort}
        onSortChange={list.onTableSort}
        filters={list.state.filters}
        onFiltersChange={list.onFiltersChange}
        onCellFilter={list.onCellFilter}
        visibleColumns={visibleColumns}
        onVisibleColumnsChange={list.onVisibleColumnsChange}
        onRowOpen={onRowOpen}
        onExportCsv={
          csv === null
            ? undefined
            : () => {
                list.exportCsv(csv);
              }
        }
        csvBusy={list.csvBusy}
        // The first N of a longer result: the toolbar says so once, without a row count.
        truncated={meta?.truncated === true}
        loading={query.refreshing}
        rowAttributes={rowAttributes}
        toolbarTarget={tools}
        toolbar={
          <>
            <SourceTip meta={meta} />
            <TruncatedNote meta={meta} limit={Number(list.state.limit)} />
            {noComparison(filtered.rows) ? <NoComparisonNote /> : null}
          </>
        }
      />
    </StatsScreen>
  );
}
