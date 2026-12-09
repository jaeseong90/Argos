// SPDX-License-Identifier: Apache-2.0
//
// The recommendations of a database (docs/21 §1 "권장 사항", ADR-0011 C-306): the server finds eight
// kinds over the last 24 hours (long running statements, blockers that held many sessions, queries
// that read many rows per call, missing indexes from the engine's counters or SQL Server's
// optimizer, unused and duplicate indexes, temporary spills, and statements that became at least
// twice as slow as in the week before) and gives each its evidence as a small key/value map. The
// screen lists them most severe first and shows the evidence by key: counts, durations, ratios,
// sizes, and names (columns, indexes, sessions) as collected text.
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
export function sortRecommendations(rows: readonly DbmRecommendation[]): DbmRecommendation[] {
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

/** How a detail value of a recommendation is shown. */
export type DetailKind =
  'count' | 'number' | 'seconds' | 'ms' | 'ratio' | 'percent' | 'bytes' | 'text';

/** One evidence entry: a number shown by its kind, or a collected name shown as text. */
export interface RecommendationDetail {
  readonly key: string;
  readonly kind: DetailKind;
  readonly value: number | string;
}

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
};

const DETAIL_ORDER = Object.keys(DETAIL_KINDS);

/** The detail entries in display order (known keys first, then the rest by name; no empty values). */
export function recommendationDetails(
  detail: Readonly<Record<string, unknown>>,
): RecommendationDetail[] {
  const out: RecommendationDetail[] = [];
  for (const [key, raw] of Object.entries(detail)) {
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
    const kind: DetailKind =
      typeof value === 'string'
        ? 'text'
        : known === undefined || known === 'text'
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
