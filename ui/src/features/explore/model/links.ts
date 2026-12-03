// SPDX-License-Identifier: Apache-2.0
//
// Links into the transaction explorer `/apps/:appId/explore` (docs/15 §9.13, ADR-0010 C-265 (2)).
// The explorer's URL schema is the XLog's (XLogQ: time, kind, filters, sel, sort, cols), so the XLog
// selection, the service hub's "explore slow requests" and the transaction detail open it with the
// same conditions. View-only XLog keys (colour, y axis, live) are not carried. Pure functions, no
// texts: any screen may import them. Links stay within the 2 KB URL write limit (docs/14 §6).
import { untrusted } from '../../../api/untrusted';
import {
  buildUrl,
  carriedState,
  defaultState,
  fitsWriteLimit,
  XLogQ,
  type CommonState,
  type Filter,
  type Selection,
} from '../../../state/urlState';

/** The explorer's path of an application. */
export function explorePath(appId: number): string {
  return `/apps/${String(appId)}/explore`;
}

/** The conditions an explorer link carries. */
export interface ExploreLinkState extends Partial<CommonState> {
  readonly sel?: Selection | undefined;
}

/**
 * The explorer of `appId` with the time range, kind, environment, filters, sort, columns and
 * selection of `state` (live off: the explorer lists a fixed range). When the full link does not
 * fit 2 KB the columns and sort are dropped first, then the filters (never a cut filter list).
 */
export function exploreHref(appId: number, state: ExploreLinkState = {}): string {
  const base = {
    ...defaultState(XLogQ),
    ...carriedState(state),
    live: false,
    kiosk: false,
  };
  const full = {
    ...base,
    filters: state.filters ?? [],
    sort: state.sort,
    cols: state.cols,
    sel: state.sel,
  };
  for (const candidate of [
    full,
    { ...full, cols: undefined, sort: undefined },
    { ...full, cols: undefined, sort: undefined, filters: [] },
  ]) {
    const href = buildUrl(explorePath(appId), XLogQ, candidate);
    if (fitsWriteLimit(href)) {
      return href;
    }
  }
  return explorePath(appId);
}

/** Response time of a slow request for the service hub's "explore slow requests" (1 s). */
export const SLOW_REQUEST_MS = 1000;

/**
 * The service hub's "explore slow requests" (docs/15 §9.13): the service's transactions of the
 * context's range that took 1 s or more, slowest first.
 */
export function slowRequestsHref(
  appId: number,
  serviceId: string,
  context: Partial<CommonState> = {},
): string {
  const filters: Filter[] = [
    { field: 'service', op: 'eq', value: untrusted(serviceId) },
    { field: 'elapsed_ms', op: 'gte', value: untrusted(String(SLOW_REQUEST_MS)) },
  ];
  return exploreHref(appId, { ...context, filters });
}

/** The transactions that ran one SQL statement (`f.sql`, docs/14 §4.6 sql_id) in a range. */
export function sqlTransactionsHref(
  appId: number,
  sqlId: string,
  context: Partial<CommonState> = {},
): string {
  return exploreHref(appId, {
    ...context,
    filters: [{ field: 'sql', op: 'eq', value: untrusted(sqlId) }],
  });
}
