// SPDX-License-Identifier: Apache-2.0
//
// Shared data table (docs/15 §6.3, DSN-15-05, F-U16, T-UI-004): TanStack Table for the row model
// (client sorting, column visibility) and TanStack Virtual above 100 rows. Server sorting is the
// default (onSortChange); the table sorts by itself only when told the rows are complete. Column
// filters, value include/exclude, the column chooser and CSV export only emit events: the shell
// keeps filters, sort and columns in the URL and calls the server export (DSN-15-06, the table
// never builds CSV). Every collected string renders through SafeText or SafeLink (SEC-60).
//
// Scrolling (docs/15 §13, §18 #6): up to 100 rows the table is part of the page and the document
// is the only vertical scroll container. Above 100 rows the body is virtualized inside its own
// bounded viewport (`maxHeight`, default 560 px) with a sticky header, so the page still has a
// single scrollbar and the table never grows past the viewport.
//
// Keyboard (docs/15 §6.3, §13, 03 §3.3): rows use a roving tabindex. Up/Down/Home/End move the row
// focus, Enter opens the row, / opens the first column filter, Esc clears the focus. The focused
// row has a focus cell among its value-filterable cells (first one by default): Left/Right move
// it, and Shift+F10 or the context menu key opens its include/exclude menu (05 §2.0-4), which
// gives the focus back to the row when an item is chosen or Esc closes it.
//
// Column sizing (docs/15 §13.1 "1366에서 가로 스크롤 금지"): every column has a minimum that never
// cuts its header (header text, sort mark and filter button), numbers, times and states have fixed
// widths, and the columns with a `grow` weight (service, SQL, message, host, name) share the
// remaining width (`minmax(min, <grow>fr)`). Without any `grow`, the first text column grows. A
// width the user dragged is kept per browser and fixes that column. Header texts carry a title
// tooltip (headers are UI text); cells stay on one line and end in an ellipsis (SafeText shows the
// full collected value). The pinned end column shows an edge shadow while columns are hidden under
// it. The toolbar (row count, Columns, CSV) is left out for one or two rows when there is nothing
// to choose, and can be rendered into a card header (`toolbarTarget`).
//
// Quiet chrome (UI review round 3): the column resize handles appear while the header row is
// hovered or focused, a column's filter button while its header is hovered or focused or while
// its filter is set; in a flush card the first and last cells line up with the card title (16 px,
// the `--dt-edge` share is added to those columns' tracks); the dense row height applies to the
// body only; `hideEmptyColumns` drops columns without a single value from the view (the column
// chooser says so); a cut list (`truncated`) shows its note instead of a row count.
//
// Value include/exclude uses the column's filterValue (a short key such as an id) when the column
// defines one, and only that: a row whose key is null/undefined offers no include/exclude (the
// shown value is never sent under the key's filterField). Columns without filterValue use the
// shown value, as is. A value over the server's 1,024 UTF-8 byte limit (SEC-64) is refused, not
// cut: its buttons and menu items are disabled and say why, on every path (pointer and keyboard).
import { FilterOutlined, MinusCircleOutlined, PlusCircleOutlined } from '@ant-design/icons';
import {
  columnVisibilityFeature,
  createColumnHelper,
  createSortedRowModel,
  rowSortingFeature,
  tableFeatures,
  useTable,
} from '@tanstack/react-table';
import {
  elementScroll,
  observeElementOffset,
  Virtualizer,
  type VirtualizerOptions,
} from '@tanstack/react-virtual';
import {
  useCallback,
  useEffect,
  useId,
  useLayoutEffect,
  useMemo,
  useReducer,
  useRef,
  useState,
  type CSSProperties,
  type PointerEvent as ReactPointerEvent,
  type ReactNode,
  type SubmitEvent,
} from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';

import { shapeTokens } from '../styles/tokens';
import { formatDateTime, formatUtcOffsetShort, type ValueUnit } from '../utils/format';

import {
  clampColumnWidth,
  loadColumnWidths,
  saveColumnWidths,
  type ColumnWidths,
} from './columnWidths';
import { DeltaValue, type GoodDirection } from './DeltaValue';
import { EmptyState, type EmptyStateProps } from './EmptyState';
import { ErrorState, type ApiErrorInfo } from './ErrorState';
import {
  FILTER_VALUE_MAX_LENGTH,
  fitsFilterValueLimit,
  type CellFilter,
  type FilterSpec,
} from './filters';
import { LoadingState } from './LoadingState';
import { Popup } from './Popup';
import { SafeLink } from './SafeLink';
import { SafeText } from './SafeText';
import { StatusBadge } from './StatusBadge';
import { ValueText } from './ValueText';

import './dataTable.css';

/** Rows above which the body is virtualized (docs/15 §6.3). */
export const VIRTUALIZE_THRESHOLD = 100;
/** Default height of the virtualized viewport in px. */
export const DEFAULT_TABLE_MAX_HEIGHT = 560;
/**
 * Row heights of docs/15 §13 (--row-h, --row-h-dense, --row-h-compact); dataTable.css uses the same
 * tokens. Comfortable 32px by default; dense 24px; compact 20px only for a status board that must
 * show many rows without scrolling (the overview table, T-E2E-090, ADR-0010 C-283 (4)).
 */
const ROW_HEIGHT = {
  normal: shapeTokens['row-h'],
  dense: shapeTokens['row-h-dense'],
  compact: shapeTokens['row-h-compact'],
} as const;

/** Row density of a table (C-283 (4)). */
export type TableDensity = keyof typeof ROW_HEIGHT;
const OVERSCAN = 8;
/** Height of the header row in px (dataTable.css .data-table__row--head). */
const HEADER_HEIGHT = 36;
const RESIZE_STEP = 16;
const SORT_ASC_MARK = '▲';
const SORT_DESC_MARK = '▼';

/**
 * Cell kinds: strings render with SafeText, numbers with their unit, links with SafeLink, states
 * with StatusBadge, `datetime` (epoch ms or an ISO string) as the one table timestamp form
 * ("2026-12-03 07:57:47", formatDateTime).
 */
export type CellKind = 'text' | 'link' | 'status' | 'datetime' | ValueUnit;

/** Default widths in px by kind (docs/15 §13.1); a header that needs more widens its column. */
export const COLUMN_WIDTH = {
  /** A number or a short code (14px tabular figures up to six digits, "651,387" or "12.3 MiB"). */
  number: 80,
  /** A number followed by its change in the fixed change slot (stats-delta, 64px). */
  numberWithDelta: 136,
  /** A table timestamp, "2026-12-03 07:57:47" (14px tabular figures). */
  datetime: 148,
  /** A state badge ("Suspected down"). */
  status: 132,
  /** Minimum of a growing text column. */
  text: 160,
} as const;

export type ColumnFilterType =
  | { readonly type: 'text' }
  | { readonly type: 'range' }
  | {
      readonly type: 'select';
      readonly options: readonly { readonly value: string; readonly label: string }[];
    };

/** A column of the shared table. Screens keep their definitions in features/<screen>/columns.ts. */
export interface DataTableColumn<Row> {
  /** Column id: sort key, URL `cols=` entry and default filter field. */
  readonly id: string;
  /** Translated header text. */
  readonly header: string;
  /**
   * Small static content after the header text, e.g. the "estimated" badge of bucket percentiles
   * (C-14). No collected strings here.
   */
  readonly headerSuffix?: ReactNode;
  /**
   * The column shows times in the browser time zone: its header names the zone in the label style
   * ("Issued UTC+9", readability audit X-06, ADR-0010 C-283). Default true for `kind: 'datetime'`;
   * set it on a time column drawn by `render` (relative times, a date with a badge).
   */
  readonly timeZone?: boolean;
  /** Cell value; null/undefined render the missing marker (T-UI-007). */
  readonly value: (row: Row) => string | number | null | undefined;
  readonly kind?: CellKind;
  /** Link target of a 'link' column (rendered through SafeLink). */
  readonly href?: (row: Row) => string | null | undefined;
  /** false when the server could not measure the value (shows "Not measurable"). */
  readonly measured?: (row: Row) => boolean | null | undefined;
  /** Offers "Filter by this value" / "Exclude this value" on cells (05 §2.0-4). */
  readonly filterable?: boolean;
  /** Filter field name when it differs from the id (e.g. column `service`, field `service_id`). */
  readonly filterField?: string;
  /**
   * Value used for include/exclude when it differs from the shown value (ids for names). When it
   * is defined, only its value is used: a row for which it returns null/undefined offers no
   * include/exclude on this column (the shown value never stands in for the key). Give a short
   * key for long collected strings: include/exclude is disabled for a value over 1,024 UTF-8
   * bytes (SEC-64).
   */
  readonly filterValue?: (row: Row) => string | null | undefined;
  /** Column filter UI in the header (text, range or select). */
  readonly filter?: ColumnFilterType;
  readonly sortable?: boolean;
  readonly hideable?: boolean;
  readonly defaultHidden?: boolean;
  /**
   * Stays shown under `hideEmptyColumns` even when no row has a value (a column a test or the
   * user relies on). Columns that cannot be hidden, pinned columns and columns with `render`
   * are never hidden for being empty.
   */
  readonly keepWhenEmpty?: boolean;
  /**
   * Width in px: the fixed width, or the minimum of a growing column (user widths in localStorage
   * override it). Default by kind (COLUMN_WIDTH). Never below the header's own minimum.
   */
  readonly width?: number;
  /**
   * Share of the spare width (text columns such as service, SQL, message, host, name): the column
   * is `minmax(<width>, <grow>fr)`. Without any growing column the first text column grows.
   */
  readonly grow?: number;
  /** Minimum width in px when it must be more than the header needs. */
  readonly minWidth?: number;
  /** Horizontal alignment of the header and the cells; default end for numbers, start else. */
  readonly align?: 'start' | 'end' | 'center';
  /**
   * The cell content fills the cell's width (a bar or a meter drawn by `render`), instead of
   * shrinking to its content.
   */
  readonly fill?: boolean;
  /**
   * `end`: the column stays at the right edge of the table box while the rest scrolls sideways
   * (row actions stay in reach when the columns are wider than the screen).
   */
  readonly pin?: 'end';
  /** Change column next to the value (05 §2.5): relative ratio and its good direction. */
  readonly delta?: {
    readonly value: (row: Row) => number | null | undefined;
    readonly goodWhen: GoodDirection;
  };
  readonly maxLines?: number;
  readonly mono?: boolean;
  /**
   * Custom cell content for cases the kinds do not cover. Collected strings inside it must still
   * go through SafeText/SafeLink (the lint enforces this in the caller).
   */
  readonly render?: (row: Row) => ReactNode;
}

export interface SortSpec {
  readonly id: string;
  readonly desc: boolean;
}

export interface DataTableProps<Row> {
  /** Stable table id for stored column widths (`argos.ui.cols`). */
  readonly tableId: string;
  /** Accessible name of the table. */
  readonly caption: string;
  readonly columns: readonly DataTableColumn<Row>[];
  readonly rows: readonly Row[];
  readonly rowKey: (row: Row) => string;
  /** Current sort (controlled). Uncontrolled when undefined. */
  readonly sort?: SortSpec | null;
  /** Sort change request: the caller re-queries the server (default) or just stores it. */
  readonly onSortChange?: (sort: SortSpec | null) => void;
  /** The rows are the complete result: the table sorts them itself (no server request). */
  readonly dataComplete?: boolean;
  /** Applied filters, to prefill the column filter forms and mark filtered columns. */
  readonly filters?: readonly FilterSpec[];
  /** New filter list after a column filter was applied or cleared. */
  readonly onFiltersChange?: (filters: FilterSpec[]) => void;
  /** Value include (eq) / exclude (ne) from a cell. */
  readonly onCellFilter?: (filter: CellFilter) => void;
  /** Visible column ids (controlled, URL `cols=`); uncontrolled when undefined. */
  readonly visibleColumns?: readonly string[];
  readonly onVisibleColumnsChange?: (ids: string[]) => void;
  /** Enter on a focused row (and click when `openOnClick`): open the detail. */
  readonly onRowOpen?: (row: Row) => void;
  readonly openOnClick?: boolean;
  /** Shows the CSV button; the caller runs the server export (T-UI-004, DSN-15-06). */
  readonly onExportCsv?: () => void;
  readonly csvBusy?: boolean;
  readonly loading?: boolean;
  readonly error?: ApiErrorInfo | null;
  readonly onRetry?: () => void;
  /** Props of the empty state shown for zero rows. */
  readonly empty?: EmptyStateProps;
  /** Height of the virtualized viewport in px (above 100 rows). Default 560. */
  readonly maxHeight?: number;
  readonly density?: TableDensity;
  /** Extra toolbar content (left side), e.g. a one-line note about the whole table. */
  readonly toolbar?: ReactNode;
  /**
   * Renders the toolbar into this element (a card header) instead of above the table; null while
   * that element is not mounted yet (nothing is rendered then).
   */
  readonly toolbarTarget?: HTMLElement | null;
  /**
   * Shows the row count. Default: from three rows on (one or two rows need no count). A screen
   * that shows its own count ("1,000 of 94,334") passes false.
   */
  readonly showRowCount?: boolean;
  /**
   * The rows are the first N of a longer result and the toolbar says so ("Top 100 shown; more
   * rows exist"): the row count is not shown next to that note.
   */
  readonly truncated?: boolean;
  /**
   * Hides the columns in which no row has a value (all "—"), e.g. a configuration hash nobody
   * reports. The column chooser lists them as "no values" and they come back as soon as one row
   * has a value. Off by default; `keepWhenEmpty` exempts a column.
   */
  readonly hideEmptyColumns?: boolean;
  /**
   * Extra attributes of a body row: a screen's own test id (replaces `data-table-row`) and
   * `data-*` state such as `data-status` (the overview's pinned rows, WO-31).
   */
  readonly rowAttributes?: (row: Row) => RowAttributes;
}

/** Attributes a screen adds to a body row (DataTableProps.rowAttributes). */
export type RowAttributes = Readonly<Record<`data-${string}`, string | undefined>>;

const features = tableFeatures({
  rowSortingFeature,
  sortedRowModel: createSortedRowModel(),
  columnVisibilityFeature,
});

const NUMERIC_KINDS: ReadonlySet<CellKind> = new Set<CellKind>([
  'count',
  'ms',
  'bytes',
  'percent',
  'ratio',
  'rate',
  'seconds',
  'cores',
  'none',
]);

function isNumericKind(kind: CellKind | undefined): kind is ValueUnit {
  return kind !== undefined && NUMERIC_KINDS.has(kind);
}

/** Ascending comparison of cell values: numbers numerically, strings by locale. */
export function compareCellValues(a: unknown, b: unknown): number {
  if (typeof a === 'number' && typeof b === 'number') {
    return a < b ? -1 : a > b ? 1 : 0;
  }
  return String(a).localeCompare(String(b), undefined, { numeric: true, sensitivity: 'base' });
}

/**
 * Raw value of a cell include/exclude, as a string, used as is (never cut). A column with
 * filterValue uses only that value: null/undefined from it means the cell cannot be filtered,
 * never a fallback to the shown value (which would pair the key's filterField with a display
 * string). A column without filterValue uses the shown value; null when the cell has no value.
 */
function cellFilterRaw<Row>(column: DataTableColumn<Row>, row: Row): string | null {
  const raw = column.filterValue !== undefined ? column.filterValue(row) : column.value(row);
  return raw === null || raw === undefined ? null : String(raw);
}

function defaultWidth<Row>(column: DataTableColumn<Row>): number {
  if (column.width !== undefined) {
    return column.width;
  }
  if (column.kind === 'datetime') {
    return COLUMN_WIDTH.datetime;
  }
  if (column.kind === 'status') {
    return COLUMN_WIDTH.status;
  }
  if (isNumericKind(column.kind)) {
    return column.delta === undefined ? COLUMN_WIDTH.number : COLUMN_WIDTH.numberWithDelta;
  }
  return COLUMN_WIDTH.text;
}

/**
 * Approximate width in px of a header text at 12px semibold (--fs-xs, the label size of
 * ADR-0010 C-283 (3); system UI fonts, on the generous side): 6.6 px per Latin character, 12 px per
 * CJK or Hangul character. Headers stay at the label size so that the bigger body text does not
 * widen the columns: the tables keep their 1366 fit.
 */
export function headerTextWidth(text: string): number {
  let width = 0;
  for (const char of text) {
    const code = char.codePointAt(0) ?? 0;
    width += code >= 0x1100 && code <= 0xffdc ? 12 : 6.6;
  }
  return Math.ceil(width);
}

/** Cell padding (2 × --space-2); the resize handle lies over the padding. */
const HEADER_CHROME = 16;
/** The sort mark after the text (the ▲ glyph at 12px, --fs-xs, is about 10px wide). */
const SORT_MARK_WIDTH = 10;
/** The filter button (12px icon, 2px padding) and the gap before it. */
const FILTER_BUTTON_WIDTH = 24;
/** The estimated badge and similar suffixes. */
const HEADER_SUFFIX_WIDTH = 64;

/** True when a column's header names the browser time zone (X-06). */
export function showsTimeZone<Row>(column: DataTableColumn<Row>): boolean {
  return column.timeZone ?? column.kind === 'datetime';
}

/** The time zone label of time column headers ("UTC+9"), at the time of rendering. */
export function timeZoneLabel(now: number = Date.now()): string {
  return formatUtcOffsetShort(now);
}

/** The gap between a header text and its time zone label. */
const ZONE_GAP = 4;

/**
 * The narrowest width that shows a column's header uncut: its text, the time zone label of a time
 * column, the sort mark, the filter button and a header suffix, plus the cell padding (about
 * chars × 7 + 36 px).
 */
export function headerMinWidth<Row>(column: DataTableColumn<Row>, filterShown: boolean): number {
  return (
    headerTextWidth(column.header) +
    (showsTimeZone(column) ? ZONE_GAP + headerTextWidth(timeZoneLabel()) : 0) +
    HEADER_CHROME +
    (column.sortable === false ? 0 : SORT_MARK_WIDTH) +
    (filterShown ? FILTER_BUTTON_WIDTH : 0) +
    (column.headerSuffix === undefined || column.headerSuffix === null ? 0 : HEADER_SUFFIX_WIDTH)
  );
}

/**
 * The CSS grid track of each shown column (docs/15 §13.1): a user width fixes the column; else
 * the width by kind, never below the header minimum, growing as `minmax(min, <grow>fr)` for
 * columns with a `grow` weight (or the first text column when no column has one).
 */
export function columnTracks<Row>(
  columns: readonly DataTableColumn<Row>[],
  userWidths: ColumnWidths,
  filtersShown: boolean,
): string[] {
  const anyGrow = columns.some(
    (column) => column.grow !== undefined && column.grow > 0 && userWidths[column.id] === undefined,
  );
  // Without a `grow`, the first text column the user did not size grows (else the first such
  // column), so the table always fills its box.
  const free = (column: DataTableColumn<Row>): boolean => userWidths[column.id] === undefined;
  const firstText = columns.findIndex(
    (column) =>
      free(column) &&
      (column.kind === undefined || column.kind === 'text' || column.kind === 'link'),
  );
  const fallback = firstText === -1 ? columns.findIndex(free) : firstText;
  return columns.map((column, index) => {
    const user = userWidths[column.id];
    if (user !== undefined) {
      return `${String(user)}px`;
    }
    const min = Math.max(
      column.minWidth ?? 0,
      headerMinWidth(column, filtersShown && column.filter !== undefined),
    );
    const base = Math.max(defaultWidth(column), min);
    const grow = anyGrow ? (column.grow ?? 0) : index === fallback ? 1 : 0;
    return grow > 0 ? `minmax(${String(base)}px, ${String(grow)}fr)` : `${String(base)}px`;
  });
}

/**
 * A column track with the card edge share added (`--dt-edge`, 0 outside a flush card): the first
 * and last cells carry that much more padding, so their content keeps its room.
 */
export function withEdge(track: string): string {
  const minmax = /^minmax\((.+), (.+)\)$/.exec(track);
  if (minmax !== null) {
    return `minmax(calc(${minmax[1] ?? '0px'} + var(--dt-edge)), ${minmax[2] ?? '1fr'})`;
  }
  return `calc(${track} + var(--dt-edge))`;
}

/** No value in this cell: nothing shown but the missing dash (not "Not measurable", no change). */
function isEmptyCell<Row>(column: DataTableColumn<Row>, row: Row): boolean {
  const value = column.value(row);
  if (value !== null && value !== undefined && value !== '') {
    return false;
  }
  if (column.measured?.(row) === false) {
    return false;
  }
  const delta = column.delta?.value(row);
  return delta === null || delta === undefined;
}

const NO_IDS: ReadonlySet<string> = new Set();

/** Alignment class of a column (header and cells). */
function alignOf<Row>(column: DataTableColumn<Row>): 'start' | 'end' | 'center' {
  return column.align ?? (isNumericKind(column.kind) ? 'end' : 'start');
}

/** The DataTable timestamp text of a `datetime` cell value, or null when it is not a time. */
function datetimeText(value: string | number | null | undefined): string | null {
  if (value === null || value === undefined) {
    return null;
  }
  const ms = typeof value === 'number' ? value : Date.parse(value);
  return Number.isFinite(ms) ? formatDateTime(ms) : null;
}

/** Next sort after clicking a header: numbers start descending, text ascending, then toggle. */
export function nextSort(
  current: SortSpec | null | undefined,
  id: string,
  numeric: boolean,
): SortSpec {
  if (current?.id === id) {
    return { id, desc: !current.desc };
  }
  return { id, desc: numeric };
}

/** Filters of one field replaced by the result of a column filter form. */
export function replaceFieldFilters(
  filters: readonly FilterSpec[],
  field: string,
  ops: readonly FilterSpec['op'][],
  next: readonly FilterSpec[],
): FilterSpec[] {
  return [
    ...filters.filter((filter) => !(filter.field === field && ops.includes(filter.op))),
    ...next,
  ];
}

interface BodyVirtualizerOptions {
  readonly count: number;
  readonly getScrollElement: () => HTMLDivElement | null;
  readonly rowHeight: number;
  readonly overscan: number;
  readonly enabled: boolean;
  readonly getItemKey: (index: number) => string;
  /**
   * Height of the scroll viewport, which this component sets itself (no measuring needed). The
   * viewport element is keyed by it, so a new height arrives with a new scroll element.
   */
  readonly viewportHeight: number;
}

/**
 * TanStack Virtual (DSN-15-05) for the table body: the virtual-core Virtualizer driven the way
 * @tanstack/react-virtual's useVirtualizer drives it, specialised for fixed-height rows in a
 * viewport of known height. Only the width is read from the element, so the row window is the same
 * in a browser and in jsdom (no layout there). Using the core class directly also keeps the
 * React Compiler lint quiet (it flags useVirtualizer as an incompatible library).
 */
function useBodyVirtualizer(options: BodyVirtualizerOptions): Virtualizer<HTMLDivElement, Element> {
  const [, rerender] = useReducer((tick: number) => tick + 1, 0);
  const resolved: VirtualizerOptions<HTMLDivElement, Element> = {
    count: options.count,
    getScrollElement: options.getScrollElement,
    estimateSize: () => options.rowHeight,
    overscan: options.overscan,
    enabled: options.enabled,
    getItemKey: options.getItemKey,
    initialRect: { width: 0, height: options.viewportHeight },
    scrollToFn: elementScroll,
    observeElementOffset,
    observeElementRect: (instance, callback) => {
      callback({ width: instance.scrollElement?.clientWidth ?? 0, height: options.viewportHeight });
      return undefined;
    },
    onChange: () => {
      rerender();
    },
  };
  const [instance] = useState(() => new Virtualizer<HTMLDivElement, Element>(resolved));
  instance.setOptions(resolved);
  useLayoutEffect(() => instance._didMount(), [instance]);
  useLayoutEffect(() => {
    instance._willUpdate();
  });
  return instance;
}

interface ColumnFilterFormProps {
  readonly field: string;
  readonly header: string;
  readonly filter: ColumnFilterType;
  readonly filters: readonly FilterSpec[];
  readonly onApply: (next: FilterSpec[]) => void;
  readonly onCancel: () => void;
}

const TEXT_OPS: readonly FilterSpec['op'][] = ['contains'];
const RANGE_OPS: readonly FilterSpec['op'][] = ['gte', 'lte'];
const SELECT_OPS: readonly FilterSpec['op'][] = ['eq'];

function ColumnFilterForm({
  field,
  header,
  filter,
  filters,
  onApply,
  onCancel,
}: ColumnFilterFormProps) {
  const { t } = useTranslation();
  const current = (op: FilterSpec['op']): string =>
    filters.find((candidate) => candidate.field === field && candidate.op === op)?.value ?? '';
  const [text, setText] = useState(() => current('contains'));
  const [min, setMin] = useState(() => current('gte'));
  const [max, setMax] = useState(() => current('lte'));
  const [selected, setSelected] = useState(() => current('eq'));
  const ops = filter.type === 'text' ? TEXT_OPS : filter.type === 'range' ? RANGE_OPS : SELECT_OPS;
  const rangeInvalid =
    filter.type === 'range' &&
    ((min !== '' && Number.isNaN(Number(min))) ||
      (max !== '' && Number.isNaN(Number(max))) ||
      (min !== '' && max !== '' && Number(min) > Number(max)));
  // The server counts 1,024 UTF-8 bytes (SEC-64): a longer text is refused, not cut.
  const textTooLong = filter.type === 'text' && !fitsFilterValueLimit(text);

  const submit = (event: SubmitEvent): void => {
    event.preventDefault();
    if (rangeInvalid || textTooLong) {
      return;
    }
    const next: FilterSpec[] = [];
    if (filter.type === 'text' && text.trim() !== '') {
      next.push({ field, op: 'contains', value: text });
    } else if (filter.type === 'range') {
      if (min.trim() !== '') {
        next.push({ field, op: 'gte', value: String(Number(min)) });
      }
      if (max.trim() !== '') {
        next.push({ field, op: 'lte', value: String(Number(max)) });
      }
    } else if (filter.type === 'select' && selected !== '') {
      next.push({ field, op: 'eq', value: selected });
    }
    onApply(replaceFieldFilters(filters, field, ops, next));
  };

  return (
    <form
      className="popup__form"
      onSubmit={submit}
      data-testid="data-table-filter"
      data-field={field}
    >
      <p className="popup__heading">{header}</p>
      {filter.type === 'text' ? (
        <label className="popup__field">
          <span>{t('component.dataTable.filter.contains')}</span>
          <input
            type="text"
            value={text}
            maxLength={FILTER_VALUE_MAX_LENGTH}
            aria-invalid={textTooLong || undefined}
            onChange={(event) => {
              setText(event.target.value);
            }}
            data-testid="data-table-filter-text"
          />
        </label>
      ) : null}
      {textTooLong ? (
        <p className="popup__error" role="alert" data-testid="data-table-filter-too-long">
          {t('component.dataTable.filter.tooLong')}
        </p>
      ) : null}
      {filter.type === 'range' ? (
        <>
          <label className="popup__field">
            <span>{t('component.dataTable.filter.min')}</span>
            <input
              type="number"
              value={min}
              onChange={(event) => {
                setMin(event.target.value);
              }}
              data-testid="data-table-filter-min"
            />
          </label>
          <label className="popup__field">
            <span>{t('component.dataTable.filter.max')}</span>
            <input
              type="number"
              value={max}
              onChange={(event) => {
                setMax(event.target.value);
              }}
              data-testid="data-table-filter-max"
            />
          </label>
          {rangeInvalid ? (
            <p className="popup__error" role="alert">
              {t('component.dataTable.filter.rangeInvalid')}
            </p>
          ) : null}
        </>
      ) : null}
      {filter.type === 'select' ? (
        <label className="popup__field">
          <span>{t('component.dataTable.filter.value')}</span>
          <select
            value={selected}
            onChange={(event) => {
              setSelected(event.target.value);
            }}
            data-testid="data-table-filter-select"
          >
            <option value="">{t('component.dataTable.filter.any')}</option>
            {filter.options.map((option) => (
              <option key={option.value} value={option.value}>
                {option.label}
              </option>
            ))}
          </select>
        </label>
      ) : null}
      <div className="popup__actions">
        <button
          type="button"
          className="control-button"
          onClick={() => {
            onApply(replaceFieldFilters(filters, field, ops, []));
          }}
          data-testid="data-table-filter-clear"
        >
          {t('component.dataTable.filter.clear')}
        </button>
        <button type="button" className="control-button" onClick={onCancel}>
          {t('component.common.cancel')}
        </button>
        <button
          type="submit"
          className="control-button control-button--primary"
          disabled={rangeInvalid || textTooLong}
          data-testid="data-table-filter-apply"
        >
          {t('component.common.apply')}
        </button>
      </div>
    </form>
  );
}

interface ColumnChooserProps<Row> {
  readonly columns: readonly DataTableColumn<Row>[];
  readonly visible: readonly string[];
  /** Columns hidden because no row has a value (hideEmptyColumns). */
  readonly empty: ReadonlySet<string>;
  readonly onChange: (ids: string[]) => void;
}

function ColumnChooser<Row>({ columns, visible, empty, onChange }: ColumnChooserProps<Row>) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const triggerRef = useRef<HTMLButtonElement>(null);
  return (
    <span className="data-table__anchor">
      <button
        ref={triggerRef}
        type="button"
        className="control-button"
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => {
          setOpen((current) => !current);
        }}
        data-testid="column-chooser"
      >
        {t('component.dataTable.columns')}
      </button>
      <Popup
        open={open}
        onClose={() => {
          setOpen(false);
        }}
        label={t('component.dataTable.columns')}
        triggerRef={triggerRef}
        align="end"
      >
        <ul className="popup__menu" data-testid="column-chooser-list">
          {columns.map((column) => {
            const checked = visible.includes(column.id);
            const locked = column.hideable === false;
            const noValues = empty.has(column.id);
            return (
              <li key={column.id}>
                <label
                  className={`popup__menu-item${noValues ? ' data-table__chooser-empty' : ''}`}
                  title={noValues ? t('component.dataTable.emptyColumnHint') : undefined}
                >
                  <input
                    type="checkbox"
                    checked={checked && !noValues}
                    disabled={locked || noValues}
                    onChange={() => {
                      const next = checked
                        ? visible.filter((id) => id !== column.id)
                        : columns
                            .map((candidate) => candidate.id)
                            .filter((id) => id === column.id || visible.includes(id));
                      onChange(next);
                    }}
                    data-testid={`column-chooser-${column.id}`}
                  />
                  {column.header}
                  {noValues ? (
                    <span className="data-table__chooser-note">
                      {t('component.dataTable.emptyColumn')}
                    </span>
                  ) : null}
                </label>
              </li>
            );
          })}
        </ul>
      </Popup>
    </span>
  );
}

interface HeaderFilterProps {
  readonly field: string;
  readonly header: string;
  readonly filter: ColumnFilterType;
  readonly filters: readonly FilterSpec[];
  readonly open: boolean;
  readonly align: 'start' | 'end';
  readonly onOpenChange: (open: boolean) => void;
  readonly onFiltersChange: (filters: FilterSpec[]) => void;
}

function HeaderFilter({
  field,
  header,
  filter,
  filters,
  open,
  align,
  onOpenChange,
  onFiltersChange,
}: HeaderFilterProps) {
  const { t } = useTranslation();
  const triggerRef = useRef<HTMLButtonElement>(null);
  const filtered = filters.some((candidate) => candidate.field === field);
  const label = t('component.dataTable.filterColumn', { column: header });
  return (
    <span className="data-table__anchor">
      <button
        ref={triggerRef}
        type="button"
        className={`data-table__filter-button${filtered ? ' data-table__filter-button--active' : ''}`}
        aria-label={label}
        aria-haspopup="dialog"
        aria-expanded={open}
        aria-pressed={filtered}
        onClick={() => {
          onOpenChange(!open);
        }}
        data-testid={`data-table-filter-button-${field}`}
      >
        <FilterOutlined aria-hidden="true" />
      </button>
      <Popup
        open={open}
        onClose={() => {
          onOpenChange(false);
        }}
        label={label}
        triggerRef={triggerRef}
        align={align}
      >
        <ColumnFilterForm
          field={field}
          header={header}
          filter={filter}
          filters={filters}
          onCancel={() => {
            onOpenChange(false);
            triggerRef.current?.focus();
          }}
          onApply={(next) => {
            onOpenChange(false);
            onFiltersChange(next);
          }}
        />
      </Popup>
    </span>
  );
}

interface CellMenuState {
  readonly rowKey: string;
  readonly columnId: string;
}

/** Scrolls the table viewport horizontally so that the cell of `columnId` in `row` is visible. */
function revealCell(
  scroller: HTMLElement | null,
  row: HTMLTableRowElement,
  columnId: string,
): void {
  const cell = Array.from(row.cells).find((td) => td.getAttribute('data-column') === columnId);
  if (scroller === null || cell === undefined) {
    return;
  }
  const view = scroller.getBoundingClientRect();
  const box = cell.getBoundingClientRect();
  if (box.left < view.left) {
    scroller.scrollLeft -= view.left - box.left;
  } else if (box.right > view.right) {
    scroller.scrollLeft += box.right - view.right;
  }
}

/** The shared data table. */
export function DataTable<Row extends object>({
  tableId,
  caption,
  columns,
  rows,
  rowKey,
  sort,
  onSortChange,
  dataComplete = false,
  filters = [],
  onFiltersChange,
  onCellFilter,
  visibleColumns,
  onVisibleColumnsChange,
  onRowOpen,
  openOnClick = true,
  onExportCsv,
  csvBusy = false,
  loading = false,
  error,
  onRetry,
  empty,
  maxHeight = DEFAULT_TABLE_MAX_HEIGHT,
  density = 'normal',
  toolbar,
  toolbarTarget,
  showRowCount,
  truncated = false,
  hideEmptyColumns = false,
  rowAttributes,
}: DataTableProps<Row>) {
  const { t } = useTranslation();
  const scrollRef = useRef<HTMLDivElement>(null);
  const tableRef = useRef<HTMLTableElement>(null);
  const rootRef = useRef<HTMLDivElement>(null);

  // Sort: controlled by `sort` when given, otherwise local.
  const [localSort, setLocalSort] = useState<SortSpec | null>(null);
  const activeSort = sort === undefined ? localSort : sort;
  const applySort = (next: SortSpec | null): void => {
    if (sort === undefined) {
      setLocalSort(next);
    }
    onSortChange?.(next);
  };

  // Visible columns: controlled by `visibleColumns` when given, otherwise local. Locally the table
  // keeps the user's last choice and the columns that existed then: a column that appears later
  // (for example once a summary names it) is shown unless it is defaultHidden; it is not hidden just
  // because it was missing from the first render.
  const [localChoice, setLocalChoice] = useState<{
    readonly visible: ReadonlySet<string>;
    readonly known: ReadonlySet<string>;
  } | null>(null);
  const localVisible = useMemo(
    () =>
      columns
        .filter((column) =>
          localChoice !== null && localChoice.known.has(column.id)
            ? localChoice.visible.has(column.id)
            : column.defaultHidden !== true,
        )
        .map((column) => column.id),
    [columns, localChoice],
  );
  const visible = useMemo(() => {
    const requested = visibleColumns ?? localVisible;
    // Columns that cannot be hidden are always shown.
    return columns
      .filter((column) => requested.includes(column.id) || column.hideable === false)
      .map((column) => column.id);
  }, [columns, visibleColumns, localVisible]);
  const changeVisible = (ids: string[]): void => {
    if (visibleColumns === undefined) {
      setLocalChoice({ visible: new Set(ids), known: new Set(columns.map((column) => column.id)) });
    }
    onVisibleColumnsChange?.(ids);
  };

  // Widths: user preference in localStorage (try/catch inside).
  const [widths, setWidths] = useState<ColumnWidths>(() => loadColumnWidths(tableId));
  // The width a resize starts from: the user's, else the rendered one (a growing column is wider
  // than its minimum), else the computed one (no layout, e.g. in tests).
  const widthOf = (column: DataTableColumn<Row>): number => {
    const user = widths[column.id];
    if (user !== undefined) {
      return user;
    }
    const header = Array.from(tableRef.current?.querySelectorAll('th') ?? []).find(
      (th) => th.getAttribute('data-column') === column.id,
    );
    const rendered = header?.getBoundingClientRect().width ?? 0;
    if (rendered > 0) {
      return rendered;
    }
    return Math.max(
      defaultWidth(column),
      column.minWidth ?? 0,
      headerMinWidth(column, onFiltersChange !== undefined && column.filter !== undefined),
    );
  };
  const setWidth = (id: string, width: number, persist: boolean): void => {
    setWidths((current) => {
      const next = { ...current, [id]: clampColumnWidth(width) };
      if (persist) {
        saveColumnWidths(tableId, next);
      }
      return next;
    });
  };

  const [filterOpen, setFilterOpen] = useState<string | null>(null);
  const [cellMenu, setCellMenu] = useState<CellMenuState | null>(null);
  const [focusedIndex, setFocusedIndex] = useState<number | null>(null);
  // Focus cell of the focused row (column id); null or a column the row cannot filter on means
  // the row's first value-filterable cell.
  const [focusColumn, setFocusColumn] = useState<string | null>(null);
  const focusHintId = useId();
  const tooLongHintId = useId();
  const tooLongText = t('component.dataTable.valueTooLongForFilter');

  // TanStack Table: row model, client sorting and visibility.
  const columnDefs = useMemo(() => {
    const helper = createColumnHelper<typeof features, Row>();
    return helper.columns(
      columns.map((column) =>
        helper.accessor((row: Row): unknown => column.value(row) ?? undefined, {
          id: column.id,
          enableSorting: column.sortable !== false,
          enableHiding: column.hideable !== false,
          sortUndefined: 'last',
          sortFn: (a, b, id) => compareCellValues(a.getValue(id), b.getValue(id)),
        }),
      ),
    );
  }, [columns]);
  const data = useMemo(() => [...rows], [rows]);
  const sorting = useMemo(
    () => (activeSort === null ? [] : [{ id: activeSort.id, desc: activeSort.desc }]),
    [activeSort],
  );
  const columnVisibility = useMemo(
    () => Object.fromEntries(columns.map((column) => [column.id, visible.includes(column.id)])),
    [columns, visible],
  );
  const table = useTable({
    features,
    columns: columnDefs,
    data,
    getRowId: (row: Row) => rowKey(row),
    state: { sorting, columnVisibility },
    onSortingChange: () => undefined,
    onColumnVisibilityChange: () => undefined,
    manualSorting: !dataComplete,
    enableSortingRemoval: false,
  });
  const modelRows = table.getRowModel().rows;
  // Columns without a single value (hideEmptyColumns): out of the view, listed in the chooser.
  const emptyColumns = useMemo((): ReadonlySet<string> => {
    if (!hideEmptyColumns || rows.length === 0) {
      return NO_IDS;
    }
    const ids = columns
      .filter(
        (column) =>
          column.hideable !== false &&
          column.keepWhenEmpty !== true &&
          column.render === undefined &&
          column.pin === undefined &&
          rows.every((row) => isEmptyCell(column, row)),
      )
      .map((column) => column.id);
    return ids.length === 0 ? NO_IDS : new Set(ids);
  }, [hideEmptyColumns, rows, columns]);
  // The browser time zone after the header text of time columns (X-06): "Time UTC+9". It is never
  // cut (outside the ellipsis; the header minimum counts it); the leading space keeps the words
  // apart in the accessible name and is not drawn at the start of the flex item.
  const zone = <span className="data-table__zone">{` ${timeZoneLabel()}`}</span>;
  const shownColumns = columns.filter(
    (column) => visible.includes(column.id) && !emptyColumns.has(column.id),
  );
  const tracks = columnTracks(shownColumns, widths, onFiltersChange !== undefined);
  // The first and last tracks take the card edge share (--dt-edge) unless the user sized them.
  const gridTemplate = tracks
    .map((track, index) =>
      (index === 0 || index === tracks.length - 1) &&
      widths[shownColumns[index]?.id ?? ''] === undefined
        ? withEdge(track)
        : track,
    )
    .join(' ');

  // Value include/exclude (05 §2.0-4): offered on filterable columns for present values, and
  // enabled only for a value within the filter limit (SEC-64; refused, never cut).
  const canFilterCell = (column: DataTableColumn<Row>, row: Row): boolean =>
    column.filterable === true && onCellFilter !== undefined && cellFilterRaw(column, row) !== null;
  const cellFilterTooLong = (column: DataTableColumn<Row>, row: Row): boolean => {
    const raw = cellFilterRaw(column, row);
    return raw !== null && !fitsFilterValueLimit(raw);
  };
  const filterableColumnsOf = (row: Row): DataTableColumn<Row>[] =>
    shownColumns.filter((column) => canFilterCell(column, row));
  const focusColumnOf = (row: Row): DataTableColumn<Row> | undefined => {
    const candidates = filterableColumnsOf(row);
    return candidates.find((column) => column.id === focusColumn) ?? candidates[0];
  };
  const focusedRow = focusedIndex === null ? undefined : modelRows[focusedIndex]?.original;
  const focusTarget = focusedRow === undefined ? undefined : focusColumnOf(focusedRow);
  const focusTargetTooLong =
    focusedRow !== undefined &&
    focusTarget !== undefined &&
    cellFilterTooLong(focusTarget, focusedRow);

  // Virtualization above 100 rows, in a bounded viewport of known height.
  const virtual = modelRows.length > VIRTUALIZE_THRESHOLD;
  const rowHeight = ROW_HEIGHT[density];
  const viewportHeight = Math.min(maxHeight, Math.max(rowHeight, modelRows.length * rowHeight));
  const virtualizer = useBodyVirtualizer({
    count: modelRows.length,
    getScrollElement: () => scrollRef.current,
    rowHeight,
    overscan: OVERSCAN,
    enabled: virtual,
    getItemKey: (index) => modelRows[index]?.id ?? String(index),
    viewportHeight,
  });
  const items = virtual
    ? virtualizer.getVirtualItems().map((item) => ({ index: item.index, start: item.start }))
    : modelRows.map((_, index) => ({ index, start: index * rowHeight }));

  // Keyboard focus follows focusedIndex (roving tabindex on rows).
  useEffect(() => {
    if (focusedIndex === null) {
      return;
    }
    if (virtual) {
      virtualizer.scrollToIndex(focusedIndex, { align: 'auto' });
    }
    const find = (): HTMLElement | null | undefined =>
      tableRef.current?.querySelector<HTMLElement>(`[data-row-index="${String(focusedIndex)}"]`);
    const element = find();
    if (element !== null && element !== undefined) {
      element.focus();
      return;
    }
    // A virtualized row appears after the scroll; focus it on the next frame.
    const frame = requestAnimationFrame(() => {
      find()?.focus();
    });
    return () => {
      cancelAnimationFrame(frame);
    };
  }, [focusedIndex, virtual, virtualizer]);

  const firstFilterable = shownColumns.find((column) => column.filter !== undefined);
  // Grid keys (docs/15 §6.3, §13): Up/Down/Home/End move the row focus, / opens the first column
  // filter, Esc clears the row focus and closes menus. Enter is handled on the row itself.
  const onGridKeyDown = (event: KeyboardEvent): void => {
    const target = event.target as HTMLElement | null;
    if (
      target === null ||
      tableRef.current?.contains(target) !== true ||
      target.closest('.popup') !== null ||
      target.tagName === 'INPUT'
    ) {
      return;
    }
    const last = modelRows.length - 1;
    switch (event.key) {
      case 'ArrowDown':
        event.preventDefault();
        if (last >= 0) {
          setFocusedIndex((index) => (index === null ? 0 : Math.min(last, index + 1)));
        }
        break;
      case 'ArrowUp':
        event.preventDefault();
        if (last >= 0) {
          setFocusedIndex((index) => (index === null ? 0 : Math.max(0, index - 1)));
        }
        break;
      case 'Home':
        if (last >= 0) {
          event.preventDefault();
          setFocusedIndex(0);
        }
        break;
      case 'End':
        if (last >= 0) {
          event.preventDefault();
          setFocusedIndex(last);
        }
        break;
      case '/':
        if (firstFilterable !== undefined) {
          event.preventDefault();
          setFilterOpen(firstFilterable.id);
        }
        break;
      case 'Escape':
        setCellMenu(null);
        setFilterOpen(null);
        if (focusedIndex !== null) {
          event.preventDefault();
          setFocusedIndex(null);
          (document.activeElement as HTMLElement | null)?.blur();
        }
        break;
      default:
        break;
    }
  };

  const gridKeyHandler = useRef(onGridKeyDown);
  useEffect(() => {
    gridKeyHandler.current = onGridKeyDown;
  });
  useEffect(() => {
    const root = rootRef.current;
    if (root === null) {
      return undefined;
    }
    const listener = (event: KeyboardEvent): void => {
      gridKeyHandler.current(event);
    };
    root.addEventListener('keydown', listener);
    return () => {
      root.removeEventListener('keydown', listener);
    };
  }, []);

  // Edge shadow of the pinned end column while columns are hidden under it (scrolled sideways):
  // a data attribute on the scroll box, set without a re-render.
  const hasBody = rows.length > 0 && (error === undefined || error === null);
  useEffect(() => {
    const scroller = scrollRef.current;
    if (scroller === null) {
      return undefined;
    }
    const update = (): void => {
      const hidden = scroller.scrollWidth - scroller.clientWidth - scroller.scrollLeft > 1;
      scroller.toggleAttribute('data-overflow-end', hidden);
    };
    update();
    scroller.addEventListener('scroll', update, { passive: true });
    window.addEventListener('resize', update);
    const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(update);
    observer?.observe(scroller);
    return () => {
      scroller.removeEventListener('scroll', update);
      window.removeEventListener('resize', update);
      observer?.disconnect();
    };
  }, [hasBody, virtual, viewportHeight, gridTemplate]);

  const startResize = (
    event: ReactPointerEvent<HTMLButtonElement>,
    column: DataTableColumn<Row>,
  ): void => {
    event.preventDefault();
    event.stopPropagation();
    const startX = event.clientX;
    const startWidth = widthOf(column);
    let latest = startWidth;
    const move = (moveEvent: PointerEvent): void => {
      latest = startWidth + moveEvent.clientX - startX;
      setWidth(column.id, latest, false);
    };
    const up = (): void => {
      window.removeEventListener('pointermove', move);
      window.removeEventListener('pointerup', up);
      setWidth(column.id, latest, true);
    };
    window.addEventListener('pointermove', move);
    window.addEventListener('pointerup', up);
  };

  const cellFilter = useCallback(
    (column: DataTableColumn<Row>, row: Row, op: 'eq' | 'ne'): void => {
      const raw = cellFilterRaw(column, row);
      // Over the limit the value is refused (the actions are disabled), never cut (SEC-64).
      if (raw === null || !fitsFilterValueLimit(raw) || onCellFilter === undefined) {
        return;
      }
      onCellFilter({ field: column.filterField ?? column.id, op, value: raw });
      setCellMenu(null);
    },
    [onCellFilter],
  );

  const renderValue = (column: DataTableColumn<Row>, row: Row): ReactNode => {
    if (column.render !== undefined) {
      return column.render(row);
    }
    const value = column.value(row);
    const measured = column.measured?.(row);
    if (column.kind === 'link') {
      const text = value === null || value === undefined ? null : String(value);
      return (
        <SafeLink href={column.href?.(row)}>
          <SafeText value={text} maxLines={column.maxLines ?? 1} mono={column.mono} />
        </SafeLink>
      );
    }
    if (column.kind === 'status') {
      return <StatusBadge status={value === null || value === undefined ? null : String(value)} />;
    }
    if (column.kind === 'datetime') {
      const text = datetimeText(value);
      return text === null ? (
        <SafeText value={value === null || value === undefined ? null : String(value)} />
      ) : (
        <span className="data-table__datetime">{text}</span>
      );
    }
    if (isNumericKind(column.kind)) {
      return (
        <ValueText
          value={typeof value === 'number' ? value : null}
          unit={column.kind}
          measured={measured}
        />
      );
    }
    return (
      <SafeText
        value={value === null || value === undefined ? null : String(value)}
        maxLines={column.maxLines ?? 1}
        mono={column.mono}
      />
    );
  };

  const tableStyle = { '--dt-cols': gridTemplate } as CSSProperties;

  // Compact toolbar: one or two rows need no count, and no Columns button unless a column is
  // hidden (it stays the way to show it again).
  const fewRows = rows.length <= 2;
  const hideable = columns.some((column) => column.hideable !== false);
  const someHidden = columns.some(
    (column) => column.hideable !== false && !visible.includes(column.id),
  );
  // A cut list says so in its note ("Top 100 shown; more rows exist"): no count next to it.
  const countShown = !truncated && (showRowCount ?? !fewRows);
  const chooserShown = hideable && (!fewRows || someHidden);
  const extraShown = toolbar !== undefined && toolbar !== null && toolbar !== false;
  const toolbarShown = extraShown || countShown || chooserShown || onExportCsv !== undefined;

  const toolbarNode = !toolbarShown ? null : (
    <div
      className={`data-table__toolbar${toolbarTarget === undefined ? '' : ' data-table__toolbar--embedded'}`}
      data-testid="data-table-toolbar"
    >
      <div className="data-table__toolbar-start">{toolbar}</div>
      {countShown ? (
        <span className="data-table__count" data-testid="data-table-count">
          {t('component.dataTable.rowCount', { count: rows.length })}
        </span>
      ) : null}
      {chooserShown ? (
        <ColumnChooser
          columns={columns}
          visible={visible}
          empty={emptyColumns}
          onChange={changeVisible}
        />
      ) : null}
      {onExportCsv === undefined ? null : (
        <button
          type="button"
          className="control-button"
          onClick={onExportCsv}
          disabled={csvBusy}
          aria-busy={csvBusy || undefined}
          data-testid="csv-export"
        >
          {csvBusy ? t('component.dataTable.csvBusy') : t('component.dataTable.csv')}
        </button>
      )}
    </div>
  );

  let body: ReactNode;
  if (error !== undefined && error !== null) {
    body = <ErrorState error={error} onRetry={onRetry} compact />;
  } else if (loading && rows.length === 0) {
    body = <LoadingState variant="table" />;
  } else if (rows.length === 0) {
    body = <EmptyState compact {...empty} />;
  } else {
    body = (
      <div
        key={virtual ? viewportHeight : 'flow'}
        ref={scrollRef}
        className={`data-table__scroll${virtual ? ' data-table__scroll--virtual' : ''}`}
        style={virtual ? { height: viewportHeight + HEADER_HEIGHT } : undefined}
        data-virtual={virtual ? 'true' : undefined}
      >
        <table
          ref={tableRef}
          className={`data-table__grid data-table__grid--${density}`}
          aria-label={caption}
          aria-rowcount={modelRows.length + 1}
          aria-busy={loading || undefined}
          style={tableStyle}
        >
          <thead className="data-table__head">
            <tr className="data-table__row data-table__row--head" aria-rowindex={1}>
              {shownColumns.map((column) => {
                const sorted = activeSort?.id === column.id ? activeSort : null;
                const numeric = isNumericKind(column.kind);
                return (
                  <th
                    key={column.id}
                    className={`data-table__th data-table__th--${alignOf(column)}${numeric ? ' data-table__th--num' : ''}${column.pin === 'end' ? ' data-table__pin-end' : ''}`}
                    aria-sort={
                      sorted === null ? undefined : sorted.desc ? 'descending' : 'ascending'
                    }
                    scope="col"
                    data-column={column.id}
                  >
                    {column.sortable === false ? (
                      <>
                        <span className="data-table__header-text" title={column.header}>
                          {column.header}
                          {column.headerSuffix}
                        </span>
                        {showsTimeZone(column) ? zone : null}
                      </>
                    ) : (
                      <button
                        type="button"
                        className="data-table__sort"
                        onClick={() => {
                          applySort(nextSort(activeSort, column.id, numeric));
                        }}
                        data-testid={`data-table-sort-${column.id}`}
                      >
                        <span className="data-table__header-text" title={column.header}>
                          {column.header}
                          {column.headerSuffix}
                        </span>
                        {showsTimeZone(column) ? zone : null}
                        <span className="data-table__sort-indicator" aria-hidden="true">
                          {sorted === null ? null : sorted.desc ? SORT_DESC_MARK : SORT_ASC_MARK}
                        </span>
                      </button>
                    )}
                    {column.filter === undefined || onFiltersChange === undefined ? null : (
                      <HeaderFilter
                        field={column.filterField ?? column.id}
                        header={column.header}
                        filter={column.filter}
                        filters={filters}
                        open={filterOpen === column.id}
                        align={numeric ? 'end' : 'start'}
                        onOpenChange={(open) => {
                          setFilterOpen(open ? column.id : null);
                        }}
                        onFiltersChange={onFiltersChange}
                      />
                    )}
                    <button
                      type="button"
                      className="data-table__resize"
                      aria-label={t('component.dataTable.resize', { column: column.header })}
                      onPointerDown={(event) => {
                        startResize(event, column);
                      }}
                      onKeyDown={(event) => {
                        if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
                          event.preventDefault();
                          event.stopPropagation();
                          setWidth(
                            column.id,
                            widthOf(column) +
                              (event.key === 'ArrowRight' ? RESIZE_STEP : -RESIZE_STEP),
                            true,
                          );
                        }
                      }}
                      data-testid={`data-table-resize-${column.id}`}
                    />
                  </th>
                );
              })}
            </tr>
          </thead>
          <tbody
            className="data-table__body"
            style={virtual ? { height: virtualizer.getTotalSize() } : undefined}
          >
            {items.map(({ index, start }) => {
              const modelRow = modelRows[index];
              if (modelRow === undefined) {
                return null;
              }
              const row = modelRow.original;
              const key = modelRow.id;
              const focused = focusedIndex === index;
              const focusCellId = focused ? focusTarget?.id : undefined;
              // Opens the value menu of the focus cell (Shift+F10, context menu key).
              const openFocusCellMenu = (): boolean => {
                const target = focusColumnOf(row);
                if (target === undefined) {
                  return false;
                }
                setFocusColumn(target.id);
                setCellMenu({ rowKey: key, columnId: target.id });
                return true;
              };
              return (
                <tr
                  key={key}
                  className={`data-table__row${focused ? ' data-table__row--focused' : ''}`}
                  aria-rowindex={index + 2}
                  aria-selected={focused}
                  aria-describedby={
                    focusCellId === undefined
                      ? undefined
                      : focusTargetTooLong
                        ? `${focusHintId} ${tooLongHintId}`
                        : focusHintId
                  }
                  tabIndex={focused || (focusedIndex === null && index === 0) ? 0 : -1}
                  data-row-index={index}
                  data-row-key={key}
                  style={virtual ? { transform: `translateY(${String(start)}px)` } : undefined}
                  onClick={(event) => {
                    if ((event.target as HTMLElement).closest('button, a, .popup') !== null) {
                      return;
                    }
                    setFocusedIndex(index);
                    if (openOnClick && onRowOpen !== undefined) {
                      onRowOpen(row);
                    }
                  }}
                  onKeyDown={(event) => {
                    if (event.target !== event.currentTarget) {
                      return;
                    }
                    if (event.key === 'Enter') {
                      if (onRowOpen !== undefined) {
                        event.preventDefault();
                        onRowOpen(row);
                      }
                      return;
                    }
                    if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
                      const candidates = filterableColumnsOf(row);
                      const current = focusColumnOf(row);
                      if (current === undefined) {
                        return;
                      }
                      event.preventDefault();
                      const at = candidates.indexOf(current);
                      const next =
                        candidates[
                          event.key === 'ArrowRight'
                            ? Math.min(candidates.length - 1, at + 1)
                            : Math.max(0, at - 1)
                        ] ?? current;
                      setFocusColumn(next.id);
                      revealCell(scrollRef.current, event.currentTarget, next.id);
                      return;
                    }
                    if (
                      (event.key === 'ContextMenu' || (event.shiftKey && event.key === 'F10')) &&
                      openFocusCellMenu()
                    ) {
                      event.preventDefault();
                    }
                  }}
                  onContextMenu={(event) => {
                    // The context menu key and Shift+F10 also fire contextmenu on the focused
                    // row; a pointer right-click lands on a cell (handled there).
                    if (event.target === event.currentTarget && openFocusCellMenu()) {
                      event.preventDefault();
                    }
                  }}
                  onFocus={(event) => {
                    if (event.target === event.currentTarget) {
                      setFocusedIndex(index);
                    }
                  }}
                  data-testid="data-table-row"
                  {...rowAttributes?.(row)}
                >
                  {shownColumns.map((column) => {
                    const canFilter = canFilterCell(column, row);
                    // Over the limit: shown but disabled, with the reason (SEC-64).
                    const tooLong = canFilter && cellFilterTooLong(column, row);
                    const tooLongDescription = tooLong ? tooLongHintId : undefined;
                    const menuOpen = cellMenu?.rowKey === key && cellMenu.columnId === column.id;
                    const focusCell = focusCellId === column.id;
                    return (
                      <td
                        key={column.id}
                        className={`data-table__cell data-table__cell--${alignOf(column)}${isNumericKind(column.kind) ? ' data-table__cell--num' : ''}${menuOpen ? ' data-table__cell--menu' : ''}${focusCell ? ' data-table__cell--focus' : ''}${column.pin === 'end' ? ' data-table__pin-end' : ''}`}
                        aria-current={focusCell ? 'true' : undefined}
                        onContextMenu={
                          canFilter
                            ? (event) => {
                                event.preventDefault();
                                setFocusColumn(column.id);
                                setCellMenu({ rowKey: key, columnId: column.id });
                              }
                            : undefined
                        }
                        data-column={column.id}
                        data-testid="data-table-cell"
                      >
                        <span
                          className={`data-table__value${column.fill === true ? ' data-table__value--fill' : ''}`}
                        >
                          {renderValue(column, row)}
                        </span>
                        {column.delta === undefined ? null : (
                          <span className="data-table__delta">
                            <DeltaValue
                              value={column.delta.value(row)}
                              goodWhen={column.delta.goodWhen}
                            />
                          </span>
                        )}
                        {canFilter ? (
                          <span className="data-table__cell-actions">
                            <button
                              type="button"
                              className="data-table__cell-action"
                              aria-label={t('component.dataTable.include')}
                              title={tooLong ? tooLongText : t('component.dataTable.include')}
                              disabled={tooLong}
                              aria-disabled={tooLong || undefined}
                              aria-describedby={tooLongDescription}
                              tabIndex={-1}
                              onClick={() => {
                                cellFilter(column, row, 'eq');
                              }}
                              data-testid="cell-filter-include"
                            >
                              <PlusCircleOutlined aria-hidden="true" />
                            </button>
                            <button
                              type="button"
                              className="data-table__cell-action"
                              aria-label={t('component.dataTable.exclude')}
                              title={tooLong ? tooLongText : t('component.dataTable.exclude')}
                              disabled={tooLong}
                              aria-disabled={tooLong || undefined}
                              aria-describedby={tooLongDescription}
                              tabIndex={-1}
                              onClick={() => {
                                cellFilter(column, row, 'ne');
                              }}
                              data-testid="cell-filter-exclude"
                            >
                              <MinusCircleOutlined aria-hidden="true" />
                            </button>
                          </span>
                        ) : null}
                        {menuOpen ? (
                          <Popup
                            open
                            role="menu"
                            onClose={() => {
                              setCellMenu(null);
                            }}
                            label={t('component.dataTable.cellMenu')}
                            className="data-table__cell-menu"
                            data-testid="data-table-cell-menu"
                          >
                            <button
                              type="button"
                              role="menuitem"
                              className="popup__menu-item"
                              title={tooLong ? tooLongText : undefined}
                              disabled={tooLong}
                              aria-disabled={tooLong || undefined}
                              aria-describedby={tooLongDescription}
                              onClick={(event) => {
                                const rowElement = event.currentTarget.closest('tr');
                                cellFilter(column, row, 'eq');
                                rowElement?.focus();
                              }}
                            >
                              <PlusCircleOutlined aria-hidden="true" />
                              {t('component.dataTable.include')}
                            </button>
                            <button
                              type="button"
                              role="menuitem"
                              className="popup__menu-item"
                              title={tooLong ? tooLongText : undefined}
                              disabled={tooLong}
                              aria-disabled={tooLong || undefined}
                              aria-describedby={tooLongDescription}
                              onClick={(event) => {
                                const rowElement = event.currentTarget.closest('tr');
                                cellFilter(column, row, 'ne');
                                rowElement?.focus();
                              }}
                            >
                              <MinusCircleOutlined aria-hidden="true" />
                              {t('component.dataTable.exclude')}
                            </button>
                            {tooLong ? (
                              <span
                                className="popup__note data-table__cell-menu-note"
                                data-testid="data-table-cell-too-long"
                              >
                                {tooLongText}
                              </span>
                            ) : null}
                          </Popup>
                        ) : null}
                      </td>
                    );
                  })}
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    );
  }

  return (
    <div
      ref={rootRef}
      className="data-table"
      data-testid="data-table"
      data-table-id={tableId}
      data-empty-columns={emptyColumns.size === 0 ? undefined : [...emptyColumns].join(',')}
    >
      {toolbarTarget === undefined
        ? toolbarNode
        : toolbarTarget === null || toolbarNode === null
          ? null
          : createPortal(toolbarNode, toolbarTarget)}
      {body}
      {focusTarget === undefined ? null : (
        <span id={focusHintId} className="visually-hidden">
          {t('component.dataTable.cellFocus', { column: focusTarget.header })}
        </span>
      )}
      {onCellFilter === undefined ? null : (
        // Description of disabled include/exclude actions (aria-describedby reads hidden text).
        <span id={tooLongHintId} hidden>
          {tooLongText}
        </span>
      )}
    </div>
  );
}
