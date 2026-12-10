// SPDX-License-Identifier: Apache-2.0
//
// The recommendations of a database (docs/21 §1 "권장 사항", ADR-0011 C-306): the server finds eight
// kinds over the last 24 hours (long running statements, blockers that held many sessions, queries
// that read many rows per call, missing indexes from the engine's counters or SQL Server's
// optimizer, unused and duplicate indexes, temporary spills, and statements that became at least
// twice as slow as in the week before; for RDS and Aurora with CloudWatch collection also a sustained
// disk queue and low free storage, docs/21 §5.4) and gives each its evidence as a small key/value
// map. The screen lists them most severe first and shows the evidence by key: counts, durations,
// ratios, sizes, and names (columns, indexes, sessions) as collected text.
import { DBM_RECOMMENDATION_KINDS, type DbmRecommendation } from '../../../api/dbm';

/** Critical first; a severity the screen does not know sorts last. */
function severityRank(severity: string): number {
  switch (severity) {
    case 'critical':
      return 0;
    case 'warning':
      return 1;
    case 'info':
      return 2;
    default:
      return 3;
  }
}

/** Most severe first, then in the screen's kind order (blockers and long runs before indexes). */
/**
 * The kinds present in a list for the kind filter: the known kinds in their order, then any kind
 * this screen does not know yet (a newer server's, by name), so no finding is out of reach.
 */
export function presentKinds(rows: readonly { readonly kind: string }[]): string[] {
  const present = new Set(rows.map((r) => r.kind));
  const known: readonly string[] = DBM_RECOMMENDATION_KINDS;
  return [
    ...known.filter((k) => present.has(k)),
    ...[...present].filter((k) => !known.includes(k)).sort(),
  ];
}

export function sortRecommendations<
  R extends Pick<DbmRecommendation, 'severity' | 'kind'> = DbmRecommendation,
>(rows: readonly R[]): R[] {
  const kindRank = (kind: string): number => {
    const i = (DBM_RECOMMENDATION_KINDS as readonly string[]).indexOf(kind);
    return i < 0 ? DBM_RECOMMENDATION_KINDS.length : i;
  };
  return rows
    .map((row, i) => ({ row, i }))
    .sort(
      (a, b) =>
        severityRank(a.row.severity) - severityRank(b.row.severity) ||
        kindRank(a.row.kind) - kindRank(b.row.kind) ||
        a.i - b.i,
    )
    .map(({ row }) => row);
}

/**
 * How a detail value of a recommendation is shown: `share` is a 0..1 fraction shown as a percent,
 * `percent` is already 0..100, `queries` a list of query signatures (links to the query pages).
 */
export type DetailKind =
  | 'count'
  | 'number'
  | 'seconds'
  | 'ms'
  | 'ratio'
  | 'percent'
  | 'share'
  | 'bytes'
  | 'text'
  | 'queries';

/**
 * One evidence entry: a number shown by its kind, a collected name shown as text (a list of names
 * is joined with ", "), or the signatures of the queries behind it.
 */
export type RecommendationDetail =
  | {
      readonly key: string;
      readonly kind: Exclude<DetailKind, 'queries'>;
      readonly value: number | string;
    }
  | { readonly key: string; readonly kind: 'queries'; readonly value: readonly string[] };

/** A query signature as the API writes it (unsigned decimal or 16 hex). */
const SIGNATURE = /^(0|[1-9]\d{0,19}|[0-9a-f]{16})$/;

/** The detail keys the server writes (DbmQueries.recommendations), in display order. */
const DETAIL_KINDS: Readonly<Record<string, DetailKind>> = {
  max_seconds: 'seconds',
  session_id: 'text',
  max_blocked: 'count',
  avg_ms: 'ms',
  baseline_avg_ms: 'ms',
  ratio: 'ratio',
  rows_per_call: 'number',
  executions_without_index: 'number',
  spilled: 'number',
  source: 'text',
  equality_columns: 'text',
  inequality_columns: 'text',
  included_columns: 'text',
  improvement_measure: 'number',
  avg_total_user_cost: 'number',
  avg_user_impact: 'percent',
  seeks: 'count',
  scans: 'count',
  size_bytes: 'bytes',
  covered_by: 'text',
  columns: 'text',
  calls: 'count',
  samples: 'count',
  // Missing index from sequential scans (PostgreSQL, source seq_scan; ADR-0011 C-323).
  live_rows: 'count',
  estimated_rows: 'count',
  seq_scans: 'count',
  seq_rows_read: 'count',
  index_scans: 'count',
  seq_scan_share: 'share',
  queries: 'queries',
  // Managed databases (CloudWatch, docs/21 §5.4).
  avg_disk_queue_depth: 'number',
  max_disk_queue_depth: 'number',
  minutes: 'count',
  free_storage_percent: 'percent',
  free_storage_bytes: 'bytes',
  allocated_storage_bytes: 'bytes',
  max_allocated_storage_bytes: 'bytes',
  storage_autoscaling: 'text',
};

const DETAIL_ORDER = Object.keys(DETAIL_KINDS);

/** The detail entries in display order (known keys first, then the rest by name; no empty values). */
export function recommendationDetails(
  detail: Readonly<Record<string, unknown>>,
): RecommendationDetail[] {
  const out: RecommendationDetail[] = [];
  for (const [key, raw] of Object.entries(detail)) {
    if (Array.isArray(raw)) {
      const items = raw.filter((v): v is string => typeof v === 'string' && v.trim() !== '');
      if (items.length === 0) {
        continue;
      }
      if (DETAIL_KINDS[key] === 'queries') {
        const signatures = items.filter((v) => SIGNATURE.test(v));
        if (signatures.length > 0) {
          out.push({ key, kind: 'queries', value: signatures });
        }
        continue;
      }
      out.push({ key, kind: 'text', value: items.join(', ') });
      continue;
    }
    let value: number | string | null = null;
    if (typeof raw === 'number' && Number.isFinite(raw)) {
      value = raw;
    } else if (typeof raw === 'string' && raw.trim() !== '') {
      value = raw;
    } else if (typeof raw === 'boolean') {
      value = String(raw);
    }
    if (value === null) {
      continue;
    }
    const known = DETAIL_KINDS[key];
    const kind: Exclude<DetailKind, 'queries'> =
      typeof value === 'string'
        ? 'text'
        : known === undefined || known === 'text' || known === 'queries'
          ? 'number'
          : known;
    out.push({ key, kind, value });
  }
  const rank = (key: string): number => {
    const i = DETAIL_ORDER.indexOf(key);
    return i < 0 ? DETAIL_ORDER.length : i;
  };
  return out.sort((a, b) => rank(a.key) - rank(b.key) || a.key.localeCompare(b.key));
}

/** Where a missing-index finding comes from (`detail.source`), or null for the other kinds. */
export function recommendationSource(detail: Readonly<Record<string, unknown>>): string | null {
  const source = detail.source;
  return typeof source === 'string' && source !== '' ? source : null;
}
