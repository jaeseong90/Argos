// SPDX-License-Identifier: Apache-2.0
//
// A small topology drawing of some devices (docs/26 §3.1.1 problem map, §3.2 connection tab): the
// graph of `GET /network/topology` narrowed to the given nodes and the links between them, laid
// out automatically and drawn with the topology screen's canvas (read-only use of
// features/topology, ADR-0011 C-322). At most 50 nodes; a node opens its device. The full map is a
// link away.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { useTopology } from '../../api/topology';
import { useTopologyWords } from '../topology/labels';
import { bundleLinks } from '../topology/model/graph';
import { autoLayout } from '../topology/model/layout';
import { toTopologyModel } from '../topology/model/wire';
import { TopologyCanvas } from '../topology/TopologyCanvas';

import { devicePath, TOPOLOGY_PATH, topologyNodePath } from './paths';

/** Most nodes a small map draws. */
export const MINI_MAP_NODES = 50;

export function NetworkMiniMap({
  nodeIds,
  around = null,
  focusId = null,
  height = 280,
  'data-testid': testId = 'netarea-minimap',
}: {
  /** The nodes to draw (device entity ids or unmanaged node ids), in priority order. */
  readonly nodeIds: readonly string[];
  /** Also draw every node linked to this one (a device's neighbours, managed or not). */
  readonly around?: string | null;
  /** The node the map is about (the device page): links to the full map centre on it. */
  readonly focusId?: string | null;
  readonly height?: number;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'network', 'topology']);
  const navigate = useNavigate();
  const words = useTopologyWords();
  const query = useTopology(null, nodeIds.length > 0 || around !== null);
  const view = useMemo(() => {
    if (query.data === undefined) return null;
    const graph = toTopologyModel(query.data.data).graph;
    const ids = [...nodeIds];
    if (around !== null) {
      ids.unshift(around);
      for (const l of graph.links) {
        if (l.a.node === around) ids.push(l.b.node);
        if (l.b.node === around) ids.push(l.a.node);
      }
    }
    const wanted = new Set(ids.slice(0, MINI_MAP_NODES));
    const nodes = graph.nodes.filter((n) => wanted.has(n.id));
    const kept = new Set(nodes.map((n) => n.id));
    const links = graph.links.filter((l) => kept.has(l.a.node) && kept.has(l.b.node));
    const dependencies = graph.dependencies.filter((d) => kept.has(d.from) && kept.has(d.to));
    const bundles = bundleLinks(links);
    const layout = autoLayout({
      nodes,
      links: bundles.map((b) => ({ a: b.a, b: b.b })),
      dependencies,
    });
    return {
      nodes,
      bundles,
      dependencies,
      positions: layout.positions,
      key: [...wanted].join(','),
      total: new Set(ids).size,
    };
  }, [query.data, nodeIds, around]);
  const fullHref = focusId === null ? TOPOLOGY_PATH : topologyNodePath(focusId);
  if (nodeIds.length === 0 && around === null) {
    return null;
  }
  return (
    <div className="netarea-minimap" data-testid={testId}>
      {view === null ? (
        <p className="ndm-muted" data-testid={`${testId}-loading`}>
          {query.isError ? t('network:area.mapUnavailable') : t('network:area.mapLoading')}
        </p>
      ) : view.nodes.length === 0 ? (
        <p className="ndm-muted" data-testid={`${testId}-empty`}>
          {t('network:area.mapEmpty')}
        </p>
      ) : (
        <div className="netarea-minimap__canvas" style={{ height }}>
          <TopologyCanvas
            nodes={view.nodes}
            bundles={view.bundles}
            dependencies={view.dependencies}
            positions={view.positions}
            selection={null}
            onSelect={(selection) => {
              if (selection?.kind === 'node') {
                const node = view.nodes.find((n) => n.id === selection.id);
                void navigate(
                  node?.kind === 'device' ? devicePath(node.id) : topologyNodePath(selection.id),
                );
              }
            }}
            labels="always"
            fitKey={view.key}
            focusId={focusId}
            compact
            label={t('network:area.mapLabel')}
            describeNode={words.describeNode}
            describeBundle={words.describeBundle}
            data-testid={`${testId}-canvas`}
          />
        </div>
      )}
      <p className="netarea-minimap__foot">
        {view !== null && view.total > MINI_MAP_NODES && (
          <span className="ndm-muted" data-testid={`${testId}-capped`}>
            {t('network:area.mapCapped', { count: MINI_MAP_NODES })}{' '}
          </span>
        )}
        <Link to={fullHref} data-testid={`${testId}-full`}>
          {t('network:area.mapFull')}
        </Link>
      </p>
    </div>
  );
}
