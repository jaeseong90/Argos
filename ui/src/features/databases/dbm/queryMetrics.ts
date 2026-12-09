// SPDX-License-Identifier: Apache-2.0
//
// The query metrics list of a database (docs/21 §1 "쿼리 지표 목록", §2, ADR-0011 C-306): the top
// 200 statements of the window by total time plus one "Other queries" row that adds up the rest
// (nothing is dropped, docs/21 §2 "상위 200 + 기타"), with the common columns (calls, total and
// average time, rows, errors, share of the database's time) and the engine's own columns:
//
//   PostgreSQL  shared blocks hit/read, temp blocks read/written, block read/write time
//   MySQL       lock time, no-index executions, temporary disk tables, sorted rows
//   SQL Server  worker (CPU) time, logical/physical reads, logical writes, memory grant, spills
//   Oracle      buffer gets, disk reads, CPU time, elapsed time, fetches
//
// A column the engine (or its version) does not report is null in every row and the table hides
// it. Sorting keeps the "Other queries" row last whatever the order: it is not a statement and its
// totals would otherwise lead every sort.
import type { DatabaseVendor } from '../../../api/databases';
import type { Untrusted } from '../../../api/untrusted';
import type { ValueUnit } from '../../../utils/format';

/** The signature of the "Other queries" row (docs/21 §2: signature 0). */
export const OTHER_SIGNATURE = '0';

/** Statements listed by name (the API's top N); the rest are in the Other row. */
export const QUERY_TOP_N = 200;

export const ENGINE_COLUMNS = {
  postgresql: [
    'shared_blks_hit',
    'shared_blks_read',
    'temp_blks_read',
    'temp_blks_written',
    'blk_read_time_ms',
    'blk_write_time_ms',
    'shared_blks_dirtied',
    'shared_blks_written',
    'local_blks_hit',
    'local_blks_read',
    'wal_records',
    'wal_fpi',
    'wal_bytes',
    'plans',
    'plan_time_ms',
  ],
  mysql: [
    'rows_examined',
    'rows_sent',
    'rows_affected',
    'lock_time_ms',
    'cpu_time_ms',
    'no_index_used',
    'no_good_index_used',
    'select_full_join',
    'select_scan',
    'tmp_tables',
    'tmp_disk_tables',
    'sort_rows',
    'sort_merge_passes',
    'warnings',
  ],
  sqlserver: [
    'worker_time_ms',
    'logical_reads',
    'physical_reads',
    'logical_writes',
    'memory_grant_kb',
    'spills',
  ],
  oracle: [
    'buffer_gets',
    'disk_reads',
    'cpu_time_ms',
    'elapsed_time_ms',
    'fetches',
    'user_io_wait_time_ms',
    'application_wait_time_ms',
    'concurrency_wait_time_ms',
    'cluster_wait_time_ms',
    'plsql_exec_time_ms',
    'parse_calls',
    'physical_read_bytes',
    'physical_write_bytes',
    'direct_writes',
  ],
} as const;

export type EngineColumn = (typeof ENGINE_COLUMNS)[keyof typeof ENGINE_COLUMNS][number];

/** Every engine column, for the type of a row's engine values. */
export const ALL_ENGINE_COLUMNS: readonly EngineColumn[] = [
  ...new Set<EngineColumn>([
    ...ENGINE_COLUMNS.postgresql,
    ...ENGINE_COLUMNS.mysql,
    ...ENGINE_COLUMNS.sqlserver,
    ...ENGINE_COLUMNS.oracle,
  ]),
];

/** The engine columns of a vendor (none for "other"). */
export function engineColumns(vendor: DatabaseVendor): readonly EngineColumn[] {
  return vendor === 'other' ? [] : ENGINE_COLUMNS[vendor];
}

/** The unit an engine column is shown in. */
export function engineColumnUnit(column: EngineColumn): ValueUnit {
  if (column.endsWith('_ms')) {
    return 'ms';
  }
  if (column === 'memory_grant_kb' || column.endsWith('_bytes')) {
    return 'bytes';
  }
  return 'count';
}

/** The value of an engine column in its shown unit (memory grants are KiB, shown as bytes). */
export function engineColumnValue(column: EngineColumn, value: number | null): number | null {
  if (value === null) {
    return null;
  }
  return column === 'memory_grant_kb' ? value * 1024 : value;
}

/** One row of the query metrics list. */
export interface QueryMetricRow {
  /** The query signature (OTHER_SIGNATURE for the Other row). */
  readonly signature: string;
  /** The masked normalized text, or null when it is not known (yet). */
  readonly text: Untrusted | null;
  /** The text was cut (by the database or the collector): masking is not certain past it. */
  readonly textTruncated: boolean;
  /** SQL Server: the stored procedure the statement belongs to, or null. */
  readonly procedure: Untrusted | null;
  /** The logical database (schema) and user, or null when the row adds them up. */
  readonly database: Untrusted | null;
  readonly user: Untrusted | null;
  readonly calls: number | null;
  readonly totalTimeMs: number | null;
  readonly rows: number | null;
  readonly errors: number | null;
  readonly engine: Readonly<Partial<Record<EngineColumn, number | null>>>;
}

/** A row with its derived values. */
export interface QueryMetricView extends QueryMetricRow {
  readonly isOther: boolean;
  readonly avgTimeMs: number | null;
  readonly rowsPerCall: number | null;
  /** Share of the database's statement time in the window (0..1). */
  readonly timeShare: number | null;
}

/** The derived values of the rows: average, rows per call and share of the total time. */
export function viewRows(rows: readonly QueryMetricRow[]): QueryMetricView[] {
  const total = rows.reduce((sum, row) => sum + Math.max(0, row.totalTimeMs ?? 0), 0);
  return rows.map((row) => {
    const calls = row.calls;
    return {
      ...row,
      isOther: row.signature === OTHER_SIGNATURE,
      avgTimeMs:
        calls !== null && calls > 0 && row.totalTimeMs !== null ? row.totalTimeMs / calls : null,
      rowsPerCall: calls !== null && calls > 0 && row.rows !== null ? row.rows / calls : null,
      timeShare:
        total > 0 && row.totalTimeMs !== null ? Math.max(0, row.totalTimeMs) / total : null,
    };
  });
}

/** The sort keys of the list. */
export type QuerySortKey =
  'total_time' | 'calls' | 'avg_time' | 'rows' | 'errors' | 'time_share' | EngineColumn;

function sortValue(row: QueryMetricView, key: QuerySortKey): number | null {
  switch (key) {
    case 'total_time':
      return row.totalTimeMs;
    case 'calls':
      return row.calls;
    case 'avg_time':
      return row.avgTimeMs;
    case 'rows':
      return row.rows;
    case 'errors':
      return row.errors;
    case 'time_share':
      return row.timeShare;
    default:
      return row.engine[key] ?? null;
  }
}

/** The rows in `key` order (missing values last), the Other row always last. */
export function sortQueryRows(
  rows: readonly QueryMetricView[],
  key: QuerySortKey,
  desc = true,
): QueryMetricView[] {
  const statements = rows.filter((row) => !row.isOther);
  const other = rows.filter((row) => row.isOther);
  statements.sort((a, b) => {
    const va = sortValue(a, key);
    const vb = sortValue(b, key);
    if (va === null || vb === null) {
      return va === null && vb === null
        ? a.signature.localeCompare(b.signature)
        : va === null
          ? 1
          : -1;
    }
    return (desc ? vb - va : va - vb) || a.signature.localeCompare(b.signature);
  });
  return [...statements, ...other];
}

/** The engine columns at least one row has a value in (the table shows only those). */
export function reportedEngineColumns(
  vendor: DatabaseVendor,
  rows: readonly QueryMetricRow[],
): EngineColumn[] {
  return engineColumns(vendor).filter((column) =>
    rows.some((row) => row.engine[column] !== null && row.engine[column] !== undefined),
  );
}

/** Rows that match a text filter (signature or text, case-insensitive); the Other row stays. */
export function filterQueryRows<T extends QueryMetricRow>(rows: readonly T[], q: string): T[] {
  const needle = q.trim().toLowerCase();
  if (needle === '') {
    return [...rows];
  }
  return rows.filter(
    (row) =>
      row.signature === OTHER_SIGNATURE ||
      row.signature.toLowerCase().includes(needle) ||
      (row.text ?? '').toLowerCase().includes(needle) ||
      (row.procedure ?? '').toLowerCase().includes(needle),
  );
}

/**
 * SQL Server stored procedures (docs/21 §1 "SQL Server 저장 프로시저 묶음"): the statements grouped
 * by their procedure with the summed counters; statements outside a procedure are not grouped.
 */
export interface ProcedureGroup {
  readonly procedure: Untrusted;
  readonly statements: readonly QueryMetricView[];
  readonly calls: number | null;
  readonly totalTimeMs: number | null;
  readonly timeShare: number | null;
}

export function groupByProcedure(rows: readonly QueryMetricView[]): ProcedureGroup[] {
  const groups = new Map<string, QueryMetricView[]>();
  for (const row of rows) {
    if (row.procedure === null || row.isOther) {
      continue;
    }
    const list = groups.get(row.procedure) ?? [];
    list.push(row);
    groups.set(row.procedure, list);
  }
  const sum = (list: readonly QueryMetricView[], pick: (r: QueryMetricView) => number | null) => {
    let any = false;
    let total = 0;
    for (const r of list) {
      const v = pick(r);
      if (v !== null) {
        any = true;
        total += v;
      }
    }
    return any ? total : null;
  };
  return [...groups.values()]
    .map((statements) => ({
      procedure: statements[0]?.procedure ?? (statements[0]?.signature as Untrusted),
      statements,
      calls: sum(statements, (r) => r.calls),
      totalTimeMs: sum(statements, (r) => r.totalTimeMs),
      timeShare: sum(statements, (r) => r.timeShare),
    }))
    .sort((a, b) => (b.totalTimeMs ?? -1) - (a.totalTimeMs ?? -1));
}
