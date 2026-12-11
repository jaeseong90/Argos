// SPDX-License-Identifier: Apache-2.0
//
// The grouped view of an XLog selection (ADR-0011 C-331 (3), docs/14 §4.5 addition):
//
//   GET /apps/{appId}/xlog/groups?from&to&kind&service[]&instance[]&error&jdbc_issue&min_ms&max_ms
//       &y&y_min&y_max&group_by&limit
//   -> { groups: [{ key, label?, count, errors, avg_ms, max_ms, sum_ms }], total, truncated }
//
// The request is the selection's question: its time bounds, the kind and the URL filters the XLog
// API knows (the same conversion as the points and the server summary, toXlogPointFilters), and
// its y range: for the response time it narrows min_ms/max_ms like the summary does; for another
// perspective it is `y` (the stored column) with `y_min`/`y_max`. Sorted by count, descending, at
// most `limit` (≤ 200) groups. `avg_ms`, `max_ms` and `sum_ms` are in the perspective's unit
// (milliseconds, or a count for sql_count/ext_count).
//
// user and ip are grouped only while instances of the application record them (user id plain or
// hashed, IP address in mode full); otherwise the server answers 400 with the detail
// `{field: group_by, reason: not_collected}` (SEC-138): the screen shows that as a state, not as an
// error. Keys and labels are collected text: rendered through SafeText only (SEC-60).
import type { Enveloped } from '../../../api/client';
import { isApiError } from '../../../api/errors';
import {
  queryBounds,
  toXlogPointFilters,
  type UnappliedFilter,
  type XLogSearchQuery,
} from '../../../api/transactionSearch';
import { getXLogGroups, type XLogGroupBy, type XLogGroupsQuery } from '../../../api/xlogGroups';
import { z } from '../../../app/zod';
import { formatInstant, type XLogGroupTab } from '../../../state/urlState';
import { apiYName, isYField, type YField } from '../../../xlog/perspective';
import { SEL_UNBOUNDED_MS } from '../data/selection';

export type { XLogGroupBy, XLogGroupsQuery } from '../../../api/xlogGroups';

/** Most groups of one answer (the API's cap). */
export const GROUPS_LIMIT_MAX = 200;
/** Groups asked for by the tabs. */
export const GROUPS_LIMIT = 50;

const Value = z.number();

const GroupSchema = z.object({
  key: z.string().max(1_024),
  label: z.string().max(1_024).nullish(),
  count: z.number().int().nonnegative(),
  errors: z.number().int().nonnegative().optional().default(0),
  avg_ms: Value.nullish(),
  max_ms: Value.nullish(),
  sum_ms: Value.nullish(),
});

const GroupsSchema = z.object({
  groups: z.array(GroupSchema).max(GROUPS_LIMIT_MAX),
  total: z.number().int().nonnegative().optional(),
  truncated: z.boolean().optional().default(false),
});

/** One group as the screen uses it (null where the server sent no value). */
export interface XLogGroup {
  /** The grouping value: a service or error key, an instance id, a user, an address or a trace. */
  readonly key: string;
  /** Display name for id keys (service, instance, error); collected text. */
  readonly label: string | null;
  readonly count: number;
  readonly errors: number;
  readonly avg: number | null;
  readonly max: number | null;
  readonly sum: number | null;
}

export interface XLogGroups {
  readonly groups: readonly XLogGroup[];
  /** Groups in the selection (more than shown when truncated). */
  readonly total: number;
  readonly truncated: boolean;
}

export interface XLogGroupsCall {
  readonly appId: number;
  readonly query: XLogGroupsQuery;
  /** URL filters the API does not know (shown, never emulated). */
  readonly unapplied: readonly UnappliedFilter[];
  /** Nothing can match (contradicting filters): no request. */
  readonly empty: boolean;
}

/** The API grouping of a tab (null for the transaction list). */
export function groupByOfTab(tab: XLogGroupTab): XLogGroupBy | null {
  return tab === 'transactions' ? null : tab;
}

/**
 * The groups request of an XLog selection, or null without a selection. The y range follows the
 * perspective (`xlogQuery.y`); an open upper bound (SEL_UNBOUNDED_MS) is not sent.
 */
export function toXlogGroupsRequest(
  appId: number,
  xlogQuery: XLogSearchQuery,
  groupBy: XLogGroupBy,
  limit: number = GROUPS_LIMIT,
): XLogGroupsCall | null {
  const sel = xlogQuery.sel;
  if (sel === undefined) {
    return null;
  }
  const field: YField = isYField(xlogQuery.y) ? xlogQuery.y : 'elapsed';
  const bounds = queryBounds({ time: xlogQuery.time, sel, y: field });
  const points = toXlogPointFilters(xlogQuery.filters);
  const query: XLogGroupsQuery = {
    from: formatInstant(bounds.from),
    to: formatInstant(bounds.to),
    kind: xlogQuery.kind,
    group_by: groupBy,
    limit: Math.max(1, Math.min(GROUPS_LIMIT_MAX, Math.round(limit))),
  };
  let minMs = points.minMs;
  let maxMs = points.maxMs;
  if (field === 'elapsed') {
    minMs = minMs === undefined ? sel.msMin : Math.max(minMs, sel.msMin);
    if (sel.msMax < SEL_UNBOUNDED_MS) {
      maxMs = maxMs === undefined ? sel.msMax : Math.min(maxMs, sel.msMax);
    }
  } else {
    query.y = apiYName(field);
    query.y_min = sel.msMin;
    if (sel.msMax < SEL_UNBOUNDED_MS) {
      query.y_max = sel.msMax;
    }
  }
  if (minMs !== undefined && minMs > 0) query.min_ms = minMs;
  if (maxMs !== undefined) query.max_ms = maxMs;
  if (points.service.length > 0) query.service = [...points.service];
  if (points.instance.length > 0) query.instance = [...points.instance];
  if (points.error !== undefined) query.error = points.error;
  if (points.jdbcIssue !== undefined) query.jdbc_issue = points.jdbcIssue;
  const empty = points.empty || (minMs !== undefined && maxMs !== undefined && minMs > maxMs);
  return { appId, query, unapplied: points.unapplied, empty };
}

/** Validates a groups answer (a wrong shape is an invalid response, never partly shown). */
export function parseXLogGroups(data: unknown): XLogGroups | null {
  const parsed = GroupsSchema.safeParse(data);
  if (!parsed.success) {
    return null;
  }
  const groups = parsed.data.groups.map((g): XLogGroup => ({
    key: g.key,
    label: g.label ?? null,
    count: g.count,
    errors: g.errors,
    avg: g.avg_ms ?? null,
    max: g.max_ms ?? null,
    sum: g.sum_ms ?? null,
  }));
  return {
    groups,
    total: parsed.data.total ?? groups.length,
    truncated: parsed.data.truncated,
  };
}

/** Thrown for an answer of the wrong shape. */
export class InvalidGroupsResponse extends Error {
  constructor() {
    super('The groups response does not have the expected shape');
    this.name = 'InvalidGroupsResponse';
  }
}

export async function fetchXLogGroups(
  call: Pick<XLogGroupsCall, 'appId' | 'query'>,
  signal?: AbortSignal,
): Promise<Enveloped<XLogGroups>> {
  const result = await getXLogGroups(call.appId, call.query, signal);
  const groups = parseXLogGroups(result.data);
  if (groups === null) {
    throw new InvalidGroupsResponse();
  }
  return { data: groups, meta: result.meta };
}

/**
 * True for the "not collected" answer of a user or IP grouping (400 with the detail
 * `group_by`/`not_collected`, SEC-138): a state of the application, not a failure.
 */
export function isNotCollected(error: unknown): boolean {
  if (!isApiError(error) || error.status !== 400) {
    return false;
  }
  return error.details.some(
    (detail) => detail.reason === 'not_collected' && (detail.field ?? 'group_by') === 'group_by',
  );
}
