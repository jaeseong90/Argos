// SPDX-License-Identifier: Apache-2.0
//
// Server state of the application map (DSN-15-01: TanStack Query). The key is the normalised
// question (scope, absolute range, kind), so a refresh of the same question shares one entry; the
// previous answer stays on screen while a newer range loads for the same scope (no flash to the
// skeleton on every minute of a relative range).
import { keepPreviousData, useQuery } from '@tanstack/react-query';

import type { ResponseMeta } from '../../../api/client';
import type { Kind } from '../../../state/urlState';

import { fetchMap, type AppMap, type MapRange, type MapScope } from './mapApi';

/** Query keys: [resource, scope, range (ISO), kind]. */
export const mapKeys = {
  all: () => ['map'] as const,
  map: (scope: MapScope, range: MapRange, kind: Kind) =>
    [
      'map',
      scope.kind === 'app' ? { app: scope.appId, depth: scope.depth } : { env: scope.env },
      new Date(range.from).toISOString(),
      new Date(range.to).toISOString(),
      kind,
    ] as const,
} as const;

export interface MapState {
  readonly status: 'loading' | 'error' | 'ready';
  readonly map: AppMap | null;
  readonly meta: ResponseMeta | null;
  readonly error: unknown;
  /** A newer question loads while the previous answer is shown. */
  readonly refreshing: boolean;
  readonly retry: () => void;
}

function scopeKey(scope: MapScope): string {
  return scope.kind === 'app' ? `app:${String(scope.appId)}:${String(scope.depth)}` : 'env';
}

/** Fetches the map of `scope`; `enabled` false requests nothing (no application yet). */
export function useMap(
  scope: MapScope,
  range: MapRange,
  kind: Kind,
  enabled: boolean = true,
): MapState {
  const key = mapKeys.map(scope, range, kind);
  const sameScope = scopeKey(scope);
  const query = useQuery({
    queryKey: key,
    queryFn: ({ signal }) => fetchMap({ scope, range, kind }, signal),
    enabled,
    placeholderData: (previous, previousQuery) => {
      const prior = previousQuery?.queryKey[1] as
        { app?: number; depth?: number; env?: string | null } | undefined;
      const priorKey =
        prior === undefined
          ? null
          : prior.app === undefined
            ? 'env'
            : `app:${String(prior.app)}:${String(prior.depth)}`;
      return priorKey === sameScope ? keepPreviousData(previous) : undefined;
    },
  });
  const refetch = query.refetch;
  return {
    status: query.data !== undefined ? 'ready' : query.isError ? 'error' : 'loading',
    map: query.data?.data ?? null,
    meta: query.data?.meta ?? null,
    error: query.error,
    refreshing: query.isPlaceholderData || (query.isFetching && query.data !== undefined),
    retry: () => {
      void refetch();
    },
  };
}
