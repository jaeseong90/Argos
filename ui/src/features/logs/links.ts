// SPDX-License-Identifier: Apache-2.0
//
// Links to the Logs screens (docs/15 §9.18, ADR-0011 C-340): the lines of every application and
// host `/logs` with filters (the host screen's "View logs" for one host, the application screen's
// "All applications and hosts"), and an application's screen around one line. Links carry the
// global keys (range, environment, docs/15 §5). No component here, so a screen can link to the
// logs without loading the logs chunk.
import {
  buildUrl,
  carriedState,
  defaultState,
  GlobalLogsQ,
  LogsQ,
  type CommonState,
  type UrlStateOf,
} from '../../state/urlState';

/** The path of the logs of every application and host. */
export const GLOBAL_LOGS_PATH = '/logs';

/** Time shown before and after one line when its application's logs open around it. */
export const AROUND_LINE_MS = 5 * 60_000;

type GlobalLogsState = UrlStateOf<typeof GlobalLogsQ>;

/** The filter keys a link to the global screen may set. */
export type GlobalLogsFilters = Partial<
  Pick<GlobalLogsState, 'levels' | 'logger' | 'q' | 'match' | 'source' | 'host' | 'file'>
>;

/** `/logs` with the carried global keys of `state` and `filters`. */
export function globalLogsHref(
  state: Partial<CommonState>,
  filters: GlobalLogsFilters = {},
): string {
  return buildUrl(GLOBAL_LOGS_PATH, GlobalLogsQ, {
    ...defaultState(GlobalLogsQ),
    ...carriedState(state),
    ...filters,
  });
}

/** The lines of one host (its entity id) for the carried range and environment. */
export function hostLogsHref(entityId: string, state: Partial<CommonState>): string {
  return globalLogsHref(state, { host: entityId });
}

/** An application's logs from five minutes before to five minutes after a line. */
export function appLogsAroundHref(appId: number, ts: string): string {
  const at = Date.parse(ts);
  return buildUrl(`/apps/${String(appId)}/logs`, LogsQ, {
    ...defaultState(LogsQ),
    time: { kind: 'absolute', from: at - AROUND_LINE_MS, to: at + AROUND_LINE_MS },
  });
}
