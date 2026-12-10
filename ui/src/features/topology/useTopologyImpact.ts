// SPDX-License-Identifier: Apache-2.0
//
// The impact range of one device for any screen (docs/26 §3.3, ADR-0011 C-327): the topology map,
// the device screen's connection tab and the network overview's small map read the same answer.
// `useTopologyImpact(device, map)` reads `GET /network/topology/impact` (refreshed every 15
// seconds, the last answer kept while a refresh fails) and gives the screen's model; with the
// links of a drawn graph, `impactHighlight` gives what TopologyCanvas highlights (its `highlight`
// prop):
//
//   const impact = useTopologyImpact(deviceId);
//   const highlight =
//     impact?.status === 'ready' ? impactHighlight(impact.impact, graph.links) : null;
//   <TopologyCanvas ... highlight={highlight} />
import { useMemo } from 'react';

import { isApiError } from '../../api/errors';
import { useTopologyImpactQuery } from '../../api/topology';

import { toImpactModel, type ImpactModel } from './model/impact';

export { impactHighlight, type ImpactModel, type TopoHighlight } from './model/impact';

/** The impact as read: loading, failed (404: unknown or hidden device) or there. */
export type ImpactRead =
  | { readonly status: 'loading' }
  | { readonly status: 'error'; readonly notFound: boolean }
  | { readonly status: 'ready'; readonly impact: ImpactModel; readonly stale: boolean };

/**
 * The impact of `device` (a NETWORK_DEVICE entity id; null: nothing is read). `mapId` chooses the
 * core among a saved map's devices when the device has no dependency.
 */
export function useTopologyImpact(
  device: string | null,
  mapId: string | null = null,
): ImpactRead | null {
  const query = useTopologyImpactQuery(device, mapId);
  const model = useMemo(
    () => (query.data === undefined ? null : toImpactModel(query.data.data)),
    [query.data],
  );
  if (device === null) return null;
  if (model !== null && model.device === device) {
    return { status: 'ready', impact: model, stale: query.isError };
  }
  if (query.isError) {
    return {
      status: 'error',
      notFound: isApiError(query.error) && query.error.status === 404,
    };
  }
  return { status: 'loading' };
}
