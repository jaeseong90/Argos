// SPDX-License-Identifier: Apache-2.0
//
// GET /apps/{appId}/xlog/groups (ADR-0011 C-331 (3), docs/14 §4.5 addition): the transport of the
// XLog drag analysis' group tabs through the generated client (CSRF, 401 refresh, error envelope).
// The request is built and the answer validated in features/xlog/groups/xlogGroupsApi.ts.
import { api, unwrap, type EnvelopeOf, type Enveloped } from './client';
import type { operations } from './generated/schema';

/** Groupings of the API (the XLog screen's tabs use all but `status`). */
export type XLogGroupBy = 'service' | 'instance' | 'user' | 'ip' | 'trace' | 'error' | 'status';

/** The query of a groups request (docs/14 §4.5 names). */
export type XLogGroupsQuery = operations['xlog_groups']['parameters']['query'];

type GroupsEnvelope = EnvelopeOf<'/api/v1/apps/{appId}/xlog/groups', 'get'>;

/** One groups answer (`data` is validated again by the caller before it is shown). */
export async function getXLogGroups(
  appId: number,
  query: XLogGroupsQuery,
  signal?: AbortSignal,
): Promise<Enveloped<GroupsEnvelope['data']>> {
  return unwrap<GroupsEnvelope>(
    api().client.GET('/api/v1/apps/{appId}/xlog/groups', {
      params: { path: { appId }, query },
      signal,
    }),
  );
}
