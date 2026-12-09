// SPDX-License-Identifier: Apache-2.0
//
// The legend of the topology map (docs/25 §5): every node state with its glyph, shape fill and word,
// every link state with its line (colour, dash, mid glyph), and the marks that are not states (a
// dependency arrow, a device not placed yet, stale neighbour data, the alert count). Each entry
// shows its count on the map so the legend doubles as the map's summary. Drawn with the same
// classes as the canvas, so both themes follow the tokens.
import { useTranslation } from 'react-i18next';

import { useTopologyWords } from './labels';
import { LINK_STATES, linkLook, nodeGlyph, type LinkState, type NodeState } from './model/graph';

const NODE_ORDER: readonly NodeState[] = [
  'down',
  'unresponsive',
  'unknown',
  'up',
  'disabled',
  'unmanaged',
];

const SWATCH = 18;

function NodeSwatch({ state }: { readonly state: NodeState }) {
  const glyph = nodeGlyph(state);
  const r = SWATCH / 2 - 2;
  return (
    <svg
      className={`topo-legend__swatch topo-node topo-node--${state}`}
      width={SWATCH}
      height={SWATCH}
      viewBox={`0 0 ${String(SWATCH)} ${String(SWATCH)}`}
      aria-hidden="true"
      focusable="false"
    >
      <circle
        className="topo-node__shape"
        cx={SWATCH / 2}
        cy={SWATCH / 2}
        r={r}
        strokeDasharray={state === 'unmanaged' ? '3 2' : undefined}
      />
      {glyph === null ? null : (
        <text
          className="topo-node__glyph"
          x={SWATCH / 2}
          y={SWATCH / 2}
          textAnchor="middle"
          dominantBaseline="central"
        >
          {glyph}
        </text>
      )}
    </svg>
  );
}

function LinkSwatch({ state }: { readonly state: LinkState }) {
  const look = linkLook({ state, speedBps: null, stale: false });
  return (
    <svg
      className="topo-legend__swatch"
      width={36}
      height={SWATCH}
      viewBox={`0 0 36 ${String(SWATCH)}`}
      aria-hidden="true"
      focusable="false"
    >
      <line
        className={`topo-link ${look.className}`}
        x1={2}
        y1={SWATCH / 2}
        x2={34}
        y2={SWATCH / 2}
        strokeWidth={2.5}
        strokeDasharray={look.dash ?? undefined}
      />
      {look.glyph === null ? null : (
        <text className="topo-legend__glyph" x={18} y={SWATCH / 2 - 3} textAnchor="middle">
          {look.glyph}
        </text>
      )}
    </svg>
  );
}

export interface TopologyLegendProps {
  readonly nodeCounts: Readonly<Record<NodeState, number>>;
  readonly linkCounts: Readonly<Record<LinkState, number>>;
  /** Show the "not placed yet" entry (a manual map with new devices). */
  readonly showFresh?: boolean;
  readonly showDependencies?: boolean;
}

export function TopologyLegend({
  nodeCounts,
  linkCounts,
  showFresh = false,
  showDependencies = false,
}: TopologyLegendProps) {
  const { t } = useTranslation(['common', 'topology']);
  const words = useTopologyWords();
  return (
    <div className="topo-legend" data-testid="topo-legend">
      <span className="topo-legend__title" id="topo-legend-nodes">
        {t('topology:legend.nodes')}
      </span>
      <ul className="topo-legend__list" aria-labelledby="topo-legend-nodes">
        {NODE_ORDER.map((state) => (
          <li
            key={state}
            className="topo-legend__item"
            data-testid="topo-legend-node"
            data-state={state}
          >
            <NodeSwatch state={state} />
            <span>{words.nodeState(state)}</span>
            <span className="topo-legend__count">{nodeCounts[state]}</span>
          </li>
        ))}
      </ul>
      <span className="topo-legend__title" id="topo-legend-links">
        {t('topology:legend.links')}
      </span>
      <ul className="topo-legend__list" aria-labelledby="topo-legend-links">
        {LINK_STATES.map((state) => (
          <li
            key={state}
            className="topo-legend__item"
            data-testid="topo-legend-link"
            data-state={state}
          >
            <LinkSwatch state={state} />
            <span>{words.linkState(state)}</span>
            <span className="topo-legend__count">{linkCounts[state]}</span>
          </li>
        ))}
      </ul>
      <ul className="topo-legend__list topo-legend__notes">
        {showDependencies ? (
          <li className="topo-legend__item">{t('topology:legend.dependency')}</li>
        ) : null}
        {showFresh ? <li className="topo-legend__item">{t('topology:legend.fresh')}</li> : null}
        <li className="topo-legend__item">{t('topology:legend.stale')}</li>
        <li className="topo-legend__item">{t('topology:legend.alerts')}</li>
      </ul>
    </div>
  );
}
