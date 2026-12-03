// SPDX-License-Identifier: Apache-2.0
//
// Server calls of the application map (docs/14 §4.8 map, docs/15 §9.15, F-U11) through the
// generated client: one application's map (`depth` 1 or 2) and the map of an environment. The
// range is absolute (ISO-8601 UTC) and the kind is the URL kind (HTTP is the server default).
// 64-bit keys (db_id, host_id) stay unsigned decimal strings (ADR-0010 C-175); names are
// Untrusted (render through SafeText only).
import { api, unwrap, type Enveloped, type EnvelopeOf } from '../../../api/client';
import type { Kind } from '../../../state/urlState';

type AppMapEnvelope = EnvelopeOf<'/api/v1/apps/{appId}/map', 'get'>;
type EnvMapEnvelope = EnvelopeOf<'/api/v1/map', 'get'>;

/** docs/14 §4.8 map (AppMap of docs/api/openapi.yaml). */
export type AppMap = AppMapEnvelope['data'];
/** An application, database or external host node. */
export type AppMapNode = AppMap['nodes'][number];
/** A call from a caller node to a callee node. */
export type AppMapEdge = AppMap['edges'][number];

/** Hops from the centre of an application map (docs/15 §9.15: 1, expandable to 2). */
export type MapDepth = 1 | 2;

/** An absolute range (epoch ms). */
export interface MapRange {
  readonly from: number;
  readonly to: number;
}

/** What a map shows: one application within `depth` hops, or an environment. */
export type MapScope =
  | { readonly kind: 'app'; readonly appId: number; readonly depth: MapDepth }
  | { readonly kind: 'env'; readonly env: string | null };

export interface MapRequest {
  readonly scope: MapScope;
  readonly range: MapRange;
  readonly kind: Kind;
}

interface MapQuery {
  from: string;
  to: string;
  kind?: Kind;
}

function baseQuery(request: MapRequest): MapQuery {
  const query: MapQuery = {
    from: new Date(request.range.from).toISOString(),
    to: new Date(request.range.to).toISOString(),
  };
  if (request.kind !== 'HTTP') {
    query.kind = request.kind;
  }
  return query;
}

function withSignal(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** `GET /apps/{appId}/map` or `GET /map` (docs/14 §4.8). */
export async function fetchMap(
  request: MapRequest,
  signal?: AbortSignal,
): Promise<Enveloped<AppMap>> {
  const scope = request.scope;
  if (scope.kind === 'app') {
    return unwrap<AppMapEnvelope>(
      api().client.GET('/api/v1/apps/{appId}/map', {
        params: {
          path: { appId: scope.appId },
          query: { ...baseQuery(request), ...(scope.depth === 2 ? { depth: 2 } : {}) },
        },
        ...withSignal(signal),
      }),
    );
  }
  return unwrap<EnvMapEnvelope>(
    api().client.GET('/api/v1/map', {
      params: {
        query: { ...baseQuery(request), ...(scope.env === null ? {} : { env: scope.env }) },
      },
      ...withSignal(signal),
    }),
  );
}
