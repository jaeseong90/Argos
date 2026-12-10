// SPDX-License-Identifier: Apache-2.0
//
// The topology API's answers mapped onto the drawing's own types (docs/25 §2.4, ADR-0011 C-322):
// nodes, links (one per pair with its member count), dependencies, the saved map's layout, and the
// detail of one link. Unknown states become unknown; missing numbers stay null (never 0). Since
// C-327 (docs/26 §3.3) also manual links (observed `manual`, the member's manual link id) and the
// saved map's annotations with the state of its sub-map nodes; answers of older servers without
// them read as none.
import type {
  NetworkTopology,
  TopologyLinkDetailWire,
  TopologyLinkEndDetailWire,
  TopologyLinkWire,
  TopologyNodeWire,
} from '../../../api/topology';
import type { Untrusted } from '../../../api/untrusted';

import {
  toAnnotations,
  toSubmapStates,
  type MapAnnotations,
  type SubmapState,
} from './annotations';
import type { LinkEndDetail, LinkMemberDetail, TopoLinkDetail } from './detail';
import {
  linkStateOf,
  nodeStateOf,
  type TopoDependency,
  type TopoGraph,
  type TopoLink,
  type TopoNode,
} from './graph';
import { savedPositions, type Point } from './layout';

// ---------------------------------------------------------------------------------------------
// Mapping onto the drawing's types
// ---------------------------------------------------------------------------------------------

/** A node of the answer as the map draws it. */
export function toTopoNode(node: TopologyNodeWire): TopoNode {
  const kind = node.kind === 'unmanaged' ? 'unmanaged' : 'device';
  const location = node.location ?? null;
  return {
    id: node.id,
    kind,
    name: node.name,
    state: nodeStateOf(node.state, kind),
    type: node.device_type ?? null,
    namespace: node.namespace ?? null,
    vendor: node.vendor ?? null,
    address: node.address ?? null,
    openAlerts: Math.max(0, node.open_alerts),
    location:
      location === null
        ? null
        : {
            site: location.site,
            room: location.room,
            roomId: location.room_id,
            rack: location.rack,
            rackId: location.rack_id,
            uStart: location.u_start,
          },
    neighborsAt: node.neighbors_collected_at ?? null,
    stale: node.neighbors_stale,
  };
}

function toEnd(end: TopologyLinkWire['a']) {
  return {
    node: end.node,
    interfaceId: end.interface_entity_id ?? null,
    interfaceName: end.interface ?? null,
  };
}

function observedOf(observed: string): TopoLink['observed'] {
  return observed === 'one_side' ? 'one_side' : observed === 'manual' ? 'manual' : 'both';
}

/** A link of the answer (the server sends one link per pair with its member count). */
export function toTopoLink(link: TopologyLinkWire): TopoLink {
  // Answers of servers before C-327 carry no manual_links.
  const manual = (link as Partial<TopologyLinkWire>).manual_links;
  return {
    id: link.id,
    a: toEnd(link.a),
    b: toEnd(link.b),
    state: linkStateOf(link.status),
    observed: observedOf(link.observed),
    speedBps: link.speed_bps ?? null,
    utilization: link.utilization_percent ?? null,
    stale: link.stale,
    members: Math.max(1, link.members),
    membersDown: Math.max(0, link.members_down),
    manualLinks: Math.max(0, manual ?? 0),
  };
}

/** The map the graph was drawn for (null: every visible device). */
export interface TopologyMapRefModel {
  readonly id: string;
  readonly name: Untrusted;
  readonly layoutMode: 'auto' | 'manual';
  readonly layout: ReadonlyMap<string, Point>;
  readonly version: number;
  /** Area boxes, text notes, sub-map nodes and the utilisation labels switch (C-327). */
  readonly annotations: MapAnnotations;
  /** The state of each sub-map node's map, by sub-map node id. */
  readonly submaps: ReadonlyMap<string, SubmapState>;
}

export interface TopologyModel {
  readonly graph: TopoGraph;
  readonly map: TopologyMapRefModel | null;
  readonly utilThreshold: number;
}

/** The whole answer as the screen uses it. */
export function toTopologyModel(answer: NetworkTopology): TopologyModel {
  const dependencies: TopoDependency[] = answer.dependencies.map((d) => ({
    from: d.from,
    to: d.to,
  }));
  // Answers of servers before C-327 carry no annotations or sub-map states.
  const map = (answer.map ?? null) as
    | (Omit<NonNullable<NetworkTopology['map']>, 'annotations' | 'submaps'> &
        Partial<Pick<NonNullable<NetworkTopology['map']>, 'annotations' | 'submaps'>>)
    | null;
  return {
    graph: {
      nodes: answer.nodes.map(toTopoNode),
      links: answer.links.map(toTopoLink),
      dependencies,
      hiddenDevices: answer.hidden_devices,
      truncated: answer.truncated,
      asOf: answer.as_of,
    },
    map:
      map === null
        ? null
        : {
            id: map.id,
            name: map.name,
            layoutMode: map.layout_mode === 'manual' ? 'manual' : 'auto',
            layout: savedPositions(map.layout),
            version: map.version,
            annotations: toAnnotations(map.annotations),
            submaps: toSubmapStates(map.submaps),
          },
    utilThreshold: answer.util_threshold,
  };
}

function toEndDetail(end: TopologyLinkEndDetailWire): LinkEndDetail {
  return {
    node: end.node,
    nodeName: end.node_name,
    interfaceName: end.interface ?? null,
    interfaceId: end.interface_entity_id ?? null,
    ifIndex: end.if_index ?? null,
    monitored: end.monitored,
    status: end.status ?? null,
    speedBps: end.speed_bps ?? null,
    inBps: end.in_bps ?? null,
    outBps: end.out_bps ?? null,
    inUtilization: end.in_utilization_percent ?? null,
    outUtilization: end.out_utilization_percent ?? null,
    inErrors: end.in_error_percent ?? null,
    outErrors: end.out_error_percent ?? null,
  };
}

/** The link detail as the side panel shows it. */
export function toLinkDetail(answer: TopologyLinkDetailWire): TopoLinkDetail {
  return {
    id: answer.id,
    state: linkStateOf(answer.status),
    utilThreshold: answer.util_threshold,
    members: answer.members.map((m): LinkMemberDetail => ({
      id: m.id,
      a: toEndDetail(m.a),
      b: toEndDetail(m.b),
      state: linkStateOf(m.status),
      oneSide: m.observed === 'one_side',
      manual: m.observed === 'manual',
      // Answers of servers before C-327 carry no manual_link_id.
      manualLinkId: (m as Partial<typeof m>).manual_link_id ?? null,
      stale: m.stale,
      protocols: m.protocols,
      lastSeen: m.last_seen ?? null,
    })),
  };
}
