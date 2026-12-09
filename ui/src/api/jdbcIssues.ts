// SPDX-License-Identifier: Apache-2.0
//
// JDBC resource issues of an application (docs/14 §4.8 `GET /apps/{appId}/jdbc-issues`, docs/15
// §9.6, ADR-0011 C-310): per-kind transaction totals (every transaction), issue groups by kind,
// statement, pool or service (profiled transactions, a sample: meta.sampling), connections held
// long right now and connections held outside a transaction. Statement, pool, service and target
// are collected text (Untrusted): SafeText only.
import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

export type JdbcIssues = components['schemas']['JdbcIssues'];
export type JdbcIssueGroup = components['schemas']['JdbcIssueGroup'];
export type JdbcIssueTotals = components['schemas']['JdbcIssueTotals'];

/** The `group_by` values (docs/14 §4.8). */
export const JDBC_ISSUE_GROUPS = ['kind', 'sql', 'pool', 'service'] as const;
export type JdbcIssueGroupBy = (typeof JDBC_ISSUE_GROUPS)[number];

/** An issue kind (JdbcIssueKind 1 to 6, docs/11), as the API spells it. */
export type JdbcIssueKind = keyof JdbcIssueTotals;

/** The kinds in protocol order. */
export const JDBC_ISSUE_KINDS: readonly JdbcIssueKind[] = [
  'connection_not_closed',
  'statement_not_closed',
  'resultset_not_closed',
  'commit_missing',
  'fetch_excess',
  'connection_held_long',
];

/**
 * The label key part of a kind the API sent (`common:term.jdbcIssue.kind.<key>`): the kind itself,
 * or `unknown` for one this UI does not know (a newer server).
 */
export function jdbcIssueKindKey(kind: string | null | undefined): JdbcIssueKind | 'unknown' {
  return JDBC_ISSUE_KINDS.find((known) => known === kind) ?? 'unknown';
}

/** The longest range the endpoint reads (docs/14 §4.8 `to - from ≤ 7 days`). */
export const JDBC_ISSUES_RANGE_MAX_MS = 7 * 24 * 3_600_000;

export interface JdbcIssuesRequest {
  readonly appId: number;
  /** Epoch ms. */
  readonly from: number;
  /** Epoch ms, exclusive. */
  readonly to: number;
  readonly groupBy: JdbcIssueGroupBy;
  readonly limit?: number;
}

type JdbcIssuesEnvelope = EnvelopeOf<'/api/v1/apps/{appId}/jdbc-issues', 'get'>;

/** `GET /apps/{appId}/jdbc-issues`. */
export async function getJdbcIssues(
  request: JdbcIssuesRequest,
  signal?: AbortSignal,
): Promise<Enveloped<JdbcIssues>> {
  return unwrap<JdbcIssuesEnvelope>(
    api().client.GET('/api/v1/apps/{appId}/jdbc-issues', {
      params: {
        path: { appId: request.appId },
        query: {
          from: new Date(request.from).toISOString(),
          to: new Date(request.to).toISOString(),
          group_by: request.groupBy,
          ...(request.limit === undefined ? {} : { limit: request.limit }),
        },
      },
      ...(signal === undefined ? {} : { signal }),
    }),
  );
}
