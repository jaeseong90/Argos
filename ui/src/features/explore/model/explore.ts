// SPDX-License-Identifier: Apache-2.0
//
// The model of the transaction explorer (docs/15 §9.13 "트랜잭션 탐색", ADR-0010 C-265 (2)): pure
// functions over the URL conditions (XLogQ: time, kind, filters, sel, sort), the server search
// (`POST /apps/{appId}/transactions/search`, the list) and the XLog summary (`POST /apps/{appId}/
// xlog/summary`, the facets). Nothing is invented: a figure the data does not determine is null and
// the screen shows the dash (T-UI-007).
//
//   - Summary requests: the summary of the conditions without a selection too (the whole range), and
//     for the service and instance facets the same request without that field's own condition, so
//     that checking one value still lists the others (the summary knows service[], instance[],
//     error, min_ms and max_ms only; other conditions are reported as not applied).
//   - Percentiles: nearest rank over all matches. The list is the slowest 1,000 (elapsed_ms:desc), so
//     the k-th largest response time is known exactly for k <= rows: p95 needs at most 20,000
//     matches, p50 at most 2,000; with ts:desc only a complete list gives them. Beyond that the
//     summary's p50_ms / p95_ms (the same nearest rank on the server, t-digest estimates above two
//     million matches, ADR-0010 C-270) when the summary counted the same transactions.
//   - Errors: the summary's groups add up to the error count when one of its group lists covers every
//     match and the summary counted the same transactions as the search; otherwise a complete list.
//   - Time composition: SQL and external time cut to the response time (overlapping asynchronous
//     calls can add up to more), the rest is code; averages are time-weighted over the listed rows.
import {
  queryBounds,
  toXlogPointFilters,
  type ConversionOptions,
  type SearchSort,
  type TransactionSearchRow,
  type XlogSummary,
  type XlogSummaryCall,
  type XlogSummaryRequest,
  type XLogSearchQuery,
} from '../../../api/transactionSearch';
import { untrusted, type Untrusted } from '../../../api/untrusted';
import { clampComposition, type CompositionPart } from '../../../components/CompositionBar';
import { addCellFilter, type CellFilter, type FilterSpec } from '../../../components/filters';
import { toUrlFilters } from '../../../state/filters';
import { FILTER_MAX, formatInstant, type Filter } from '../../../state/urlState';

export type ExploreRow = TransactionSearchRow;

/** How the list is grouped (docs/15 §9.13 "묶기: 목록·인스턴스별·에러별"). */
export type GroupBy = 'list' | 'instance' | 'error';
export const GROUP_BYS: readonly GroupBy[] = ['list', 'instance', 'error'];

/** Facet fields with their own condition left out of their summary. */
export type OwnFacetField = 'service' | 'instance';

/**
 * The summary request of the conditions (docs/14 §4.5): the selection's bounds or the resolved
 * range, kind, and the point filters; `omit` leaves one field's conditions out (its facet).
 */
export function exploreSummaryCall(
  appId: number,
  query: XLogSearchQuery,
  omit?: OwnFacetField,
  options: ConversionOptions = {},
): XlogSummaryCall {
  const bounds = queryBounds(query, options);
  const filters =
    omit === undefined ? query.filters : query.filters.filter((f) => f.field !== omit);
  const points = toXlogPointFilters(filters);
  const min = [bounds.minMs, points.minMs].filter((v): v is number => v !== undefined);
  const max = [bounds.maxMs, points.maxMs].filter((v): v is number => v !== undefined);
  const minMs = min.length === 0 ? undefined : Math.max(...min);
  const maxMs = max.length === 0 ? undefined : Math.min(...max);
  const body: XlogSummaryRequest = {
    from: formatInstant(bounds.from),
    to: formatInstant(bounds.to),
    kind: query.kind,
  };
  if (minMs !== undefined) body.min_ms = minMs;
  if (maxMs !== undefined) body.max_ms = maxMs;
  if (points.service.length > 0) body.service = points.service;
  if (points.instance.length > 0) body.instance = points.instance;
  if (points.error !== undefined) body.error = points.error;
  const empty = points.empty || (minMs !== undefined && maxMs !== undefined && minMs > maxMs);
  return { appId, body, unapplied: points.unapplied, empty };
}

/** Start time of a row in epoch ms (null when the server sent an unreadable instant). */
export function rowTime(row: Pick<ExploreRow, 'ts'>): number | null {
  const ms = Date.parse(row.ts);
  return Number.isFinite(ms) ? ms : null;
}

/** The HTTP status of a row, or null when the transaction is not an HTTP request. */
export function httpStatusOf(row: Pick<ExploreRow, 'kind' | 'http_status'>): number | null {
  return row.kind.toUpperCase() === 'HTTP' && row.http_status > 0 ? row.http_status : null;
}

/** True when the application collects user ids (a row carries a plain or hashed user id mode). */
export function userIdCollected(rows: readonly ExploreRow[]): boolean {
  return rows.some((row) => row.user_id_mode === 'plain' || row.user_id_mode === 'hashed');
}

/** The SQL / external / code parts of one row (docs/15 §9.13 "구성 막대"). */
export function rowComposition(
  row: Pick<ExploreRow, 'elapsed_ms' | 'sql_time_ms' | 'ext_time_ms'>,
): CompositionPart[] {
  return clampComposition(
    row.elapsed_ms,
    [
      { key: 'sql', tone: 'sql', ms: row.sql_time_ms },
      { key: 'ext', tone: 'ext', ms: row.ext_time_ms },
    ],
    'rest',
  );
}

/** Time-weighted average composition of rows (each row cut to its response time), or null. */
export function averageComposition(rows: readonly ExploreRow[]): CompositionPart[] | null {
  let total = 0;
  let sql = 0;
  let ext = 0;
  for (const row of rows) {
    const parts = rowComposition(row);
    total += Math.max(0, row.elapsed_ms);
    sql += parts.find((p) => p.key === 'sql')?.ms ?? 0;
    ext += parts.find((p) => p.key === 'ext')?.ms ?? 0;
  }
  if (total <= 0) {
    return null;
  }
  return clampComposition(
    total,
    [
      { key: 'sql', tone: 'sql', ms: sql },
      { key: 'ext', tone: 'ext', ms: ext },
    ],
    'rest',
  );
}

/**
 * The nearest-rank percentile `p` (0..1) of the response times of `total` matches, read from rows
 * in server order: exact when the rank is among the rows (elapsed_ms:desc) or the rows are every
 * match; otherwise null.
 */
export function percentileFromRows(
  rows: readonly ExploreRow[],
  total: number | null,
  p: number,
  sort: SearchSort,
): number | null {
  if (total === null || total <= 0) {
    return null;
  }
  // Integer percent times the count, then the division: ceil(0.95 * n) without float error.
  const rank = Math.max(1, Math.ceil((Math.round(p * 100) * total) / 100));
  if (rows.length >= total) {
    const ascending = rows.map((row) => row.elapsed_ms).sort((a, b) => a - b);
    return ascending[rank - 1] ?? null;
  }
  if (sort !== 'elapsed_ms:desc') {
    return null;
  }
  const fromTop = total - rank;
  return fromTop < rows.length ? (rows[fromTop]?.elapsed_ms ?? null) : null;
}

/** A percentile of the matches and whether it is an estimate. */
export interface MatchPercentile {
  readonly value: number | null;
  readonly estimated: boolean;
}

/**
 * The nearest-rank percentile `p` (0.5 or 0.95) of the matches: exact from the rows when they
 * determine it; otherwise the summary's (`p50_ms` / `p95_ms`) when the summary counted the same
 * transactions as the search (its count equals the total, as for the error count); otherwise null.
 */
export function matchPercentile(input: {
  readonly rows: readonly ExploreRow[];
  readonly total: number | null;
  readonly summary: XlogSummary | null;
  readonly sort: SearchSort;
  readonly p: 0.5 | 0.95;
}): MatchPercentile {
  const { rows, total, summary, sort, p } = input;
  const fromRows = percentileFromRows(rows, total, p, sort);
  if (fromRows !== null) {
    return { value: fromRows, estimated: false };
  }
  if (summary !== null && total !== null && total > 0 && summary.count === total) {
    const value = p === 0.5 ? summary.p50_ms : summary.p95_ms;
    if (value !== null) {
      return { value, estimated: summary.percentiles_estimated };
    }
  }
  return { value: null, estimated: false };
}

/** Most matches for which p95 can be read from the slowest 1,000 rows. */
export function percentileReach(p: number, rows: number): number {
  return Math.floor(rows / (1 - p));
}

/** The error count of the matches, or null when the data does not determine it. */
export function errorCount(input: {
  readonly rows: readonly ExploreRow[];
  readonly total: number | null;
  readonly summary: XlogSummary | null;
  readonly filters: readonly Filter[];
}): number | null {
  const { rows, total, summary, filters } = input;
  if (total === null) {
    return null;
  }
  const errorFilter = filters.find((f) => f.field === 'error' && f.op === 'eq');
  if (errorFilter !== undefined) {
    return String(errorFilter.value) === 'true' ? total : 0;
  }
  if (summary !== null && summary.count === total) {
    for (const groups of [summary.by_instance, summary.by_service, summary.by_status]) {
      const counted = groups.reduce((sum, group) => sum + group.count, 0);
      if (counted === summary.count) {
        return groups.reduce((sum, group) => sum + group.errors, 0);
      }
    }
  }
  if (rows.length >= total) {
    return rows.filter((row) => row.error).length;
  }
  return null;
}

/** A group of the grouped list. */
export interface RowGroup {
  readonly key: string;
  /** Collected name (SafeText), null for the "no error" group or an unnamed key. */
  readonly label: Untrusted | null;
  /** The group is the transactions without an error (error grouping). */
  readonly noError: boolean;
  /** The condition that keeps only this group, null when none can express it. */
  readonly filter: Filter | null;
  readonly count: number;
  readonly errors: number;
  readonly avgMs: number;
  readonly maxMs: number;
  readonly rows: readonly ExploreRow[];
}

interface MutableGroup {
  key: string;
  label: Untrusted | null;
  noError: boolean;
  filter: Filter | null;
  rows: ExploreRow[];
}

/**
 * The rows grouped by instance or by error class, largest group first ("no error" last), rows in
 * list order inside a group.
 */
export function groupRows(rows: readonly ExploreRow[], by: Exclude<GroupBy, 'list'>): RowGroup[] {
  const groups = new Map<string, MutableGroup>();
  for (const row of rows) {
    let key: string;
    let label: Untrusted | null;
    let filter: Filter | null;
    let noError = false;
    if (by === 'instance') {
      key = `i${String(row.instance_id)}`;
      label = row.instance;
      filter = { field: 'instance', op: 'eq', value: untrusted(String(row.instance_id)) };
    } else if (!row.error) {
      key = 'none';
      label = null;
      noError = true;
      filter = { field: 'error', op: 'eq', value: untrusted('false') };
    } else if (row.error_class_id !== null) {
      key = `e${row.error_class_id}`;
      label = row.error_class;
      filter = { field: 'error_class', op: 'eq', value: untrusted(row.error_class_id) };
    } else {
      key = 'unknown';
      label = row.error_class;
      filter = null;
    }
    const group = groups.get(key) ?? { key, label, noError, filter, rows: [] };
    group.rows.push(row);
    groups.set(key, group);
  }
  return [...groups.values()]
    .map((group): RowGroup => {
      const elapsed = group.rows.map((row) => row.elapsed_ms);
      return {
        ...group,
        count: group.rows.length,
        errors: group.rows.filter((row) => row.error).length,
        avgMs: elapsed.reduce((sum, ms) => sum + ms, 0) / Math.max(1, elapsed.length),
        maxMs: Math.max(0, ...elapsed),
      };
    })
    .sort((a, b) => Number(a.noError) - Number(b.noError) || b.count - a.count);
}

/** True when the conditions hold exactly this `eq` value of the field. */
export function hasCondition(filters: readonly Filter[], field: string, value: string): boolean {
  return filters.some((f) => f.field === field && f.op === 'eq' && String(f.value) === value);
}

/**
 * The conditions with the `eq` value of a field toggled: removed when present, otherwise added (a
 * single-valued field such as `error` replaces its other value). Null when the 20-condition limit
 * of the URL would be passed (docs/14 §6).
 */
export function toggleCondition(
  filters: readonly Filter[],
  field: string,
  value: string,
  single = false,
): Filter[] | null {
  if (hasCondition(filters, field, value)) {
    return filters.filter(
      (f) => !(f.field === field && f.op === 'eq' && String(f.value) === value),
    );
  }
  const kept = single ? filters.filter((f) => f.field !== field) : [...filters];
  const next = [...kept, { field, op: 'eq' as const, value: untrusted(value) }];
  return next.length > FILTER_MAX ? null : next;
}

/** The conditions after a cell include/exclude, or null when they would break the URL limits. */
export function conditionsAfterCellFilter(
  current: readonly Filter[],
  cell: CellFilter,
): Filter[] | null {
  const specs: FilterSpec[] = addCellFilter(
    current.map((f) => ({ field: f.field, op: f.op, value: f.value })),
    cell,
  );
  const next: Filter[] = [];
  for (const spec of specs) {
    const converted = toUrlFilters(spec);
    if (converted === null) {
      return null;
    }
    next.push(...converted);
  }
  return next.length > FILTER_MAX ? null : next;
}

/**
 * The response-time conditions of a range in ms (`f.elapsed_ms.gte` / `.lte`), replacing earlier
 * ones; null bounds are left out. Null when a bound is not a whole number of ms or min > max.
 */
export function withElapsedRange(
  filters: readonly Filter[],
  minMs: number | null,
  maxMs: number | null,
): Filter[] | null {
  for (const bound of [minMs, maxMs]) {
    if (bound !== null && (!Number.isInteger(bound) || bound < 0)) {
      return null;
    }
  }
  if (minMs !== null && maxMs !== null && minMs > maxMs) {
    return null;
  }
  const next: Filter[] = filters.filter((f) => f.field !== 'elapsed_ms');
  if (minMs !== null)
    next.push({ field: 'elapsed_ms', op: 'gte', value: untrusted(String(minMs)) });
  if (maxMs !== null)
    next.push({ field: 'elapsed_ms', op: 'lte', value: untrusted(String(maxMs)) });
  return next.length > FILTER_MAX ? null : next;
}
