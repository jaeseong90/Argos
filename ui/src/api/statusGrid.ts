// SPDX-License-Identifier: Apache-2.0
//
// Status board API (docs/25 §4.1 `status_grid`, ADR-0011 C-322): the visible entities of one kind
// (network devices, hosts or databases) with their state, filtered by team, namespace, device type
// and tag, problems first, up to 500 tiles with the counts of all of them. Through the generated
// client and the generated `StatusGrid*` types. Entity names are Untrusted (SafeText only).
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

export type StatusGrid = Schemas['StatusGrid'];
export type StatusGridTile = Schemas['StatusGridTile'];

export interface StatusGridParams {
  readonly kind: 'network_device' | 'host' | 'database';
  readonly team?: readonly string[];
  readonly namespace?: readonly string[];
  readonly type?: readonly string[];
  readonly tag?: readonly string[];
  readonly sort?: 'problems_first' | 'name';
}

export const statusGridKeys = {
  all: () => ['status-grid'] as const,
  grid: (params: StatusGridParams) => ['status-grid', params] as const,
};

function listOrUndefined(values: readonly string[] | undefined): string[] | undefined {
  return values === undefined || values.length === 0 ? undefined : [...values];
}

/** `GET /status-grid`. */
export async function getStatusGrid(
  params: StatusGridParams,
  signal?: AbortSignal,
): Promise<Enveloped<StatusGrid>> {
  const query = {
    kind: params.kind,
    team: listOrUndefined(params.team),
    namespace: listOrUndefined(params.namespace),
    type: listOrUndefined(params.type),
    tag: listOrUndefined(params.tag),
    sort: params.sort,
  };
  return unwrap<EnvelopeOf<'/api/v1/status-grid', 'get'>>(
    api().client.GET('/api/v1/status-grid', {
      params: {
        query: Object.fromEntries(
          Object.entries(query).filter(([, v]) => v !== undefined),
        ) as typeof query,
      },
      ...(signal === undefined ? {} : { signal }),
    }),
  );
}

/** The board, refreshed every `refetchMs` (the dashboard's refresh). */
export function useStatusGrid(
  params: StatusGridParams,
  refetchMs: number | false,
): UseQueryResult<Enveloped<StatusGrid>> {
  return useQuery({
    queryKey: statusGridKeys.grid(params),
    queryFn: ({ signal }) => getStatusGrid(params, signal),
    refetchInterval: refetchMs,
    placeholderData: keepPreviousData,
    retry: false,
  });
}
