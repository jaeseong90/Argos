// SPDX-License-Identifier: Apache-2.0
//
// The topology map screen without its data source (docs/25 §2, §5, ADR-0011 C-322): the map choice
// (every visible device, or a saved map), the device search that centres the map on the best match
// (Enter opens it, "next" walks the matches), "problems only", the refresh time with a stale band
// when the last refresh failed, the canvas with its legend, and the side panel of the selected
// device or link. Operators and administrators arrange a saved map: drag a device (or Shift +
// arrows), "Automatic layout" puts every device back, "Save layout" writes the positions with the
// map's version; a version conflict keeps the screen as it is and offers a reload.
//
// The positions come from the automatic layout of the whole graph (so "problems only" keeps every
// device where it was) merged with the map's saved positions on a manual map; devices without a
// saved place are marked "new".
import { useCallback, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../api/untrusted';
import { EmptyState } from '../../components/EmptyState';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { useFormat } from '../../i18n/format';

import { useTopologyWords } from './labels';
import {
  bundleLinks,
  graphCounts,
  nodeHasProblem,
  linkHasProblem,
  problemsOnly,
  searchNodes,
  type LinkBundle,
  type TopoGraph,
  type TopoNode,
} from './model/graph';
import { autoLayout, layoutToSave, mergePositions, type Point } from './model/layout';
import { TopologyCanvas, type TopoSelection } from './TopologyCanvas';
import { TopologyLegend } from './TopologyLegend';
import { TopologyPanel, type LinkDetailRead } from './TopologyPanel';

import './topology.css';

/** A saved map as the screen uses it. */
export interface TopologyMapInfo {
  readonly id: string;
  readonly name: Untrusted;
  readonly layoutMode: 'auto' | 'manual';
  readonly layout: ReadonlyMap<string, Point>;
  readonly version: number;
}

/** A saved map in the map choice. */
export interface TopologyMapChoice {
  readonly id: string;
  readonly name: Untrusted;
}

export interface LayoutSave {
  readonly layoutMode: 'auto' | 'manual';
  readonly layout: Record<string, [number, number]>;
  readonly version: number;
}

export type SaveOutcome = 'saved' | 'conflict' | 'failed';

/** The value of the map choice for "every device". */
export const ALL_DEVICES = '';

export interface TopologyViewProps {
  readonly graph: TopoGraph;
  readonly map: TopologyMapInfo | null;
  readonly maps: readonly TopologyMapChoice[];
  readonly onMapChange: (mapId: string | null) => void;
  readonly q: string;
  readonly onQuery: (q: string) => void;
  readonly problems: boolean;
  readonly onProblems: (on: boolean) => void;
  readonly selection: TopoSelection | null;
  readonly onSelect: (selection: TopoSelection | null) => void;
  readonly linkDetail: LinkDetailRead | null;
  /** When the shown data was read (ms), null before the first answer. */
  readonly updatedAt: number | null;
  /** The last refresh failed: the map shows the last data under a stale band. */
  readonly refreshFailed: boolean;
  readonly canEdit: boolean;
  readonly canRegister: boolean;
  readonly onSaveLayout: (save: LayoutSave) => Promise<SaveOutcome>;
  readonly onReload: () => void;
  /** Buttons at the right of the toolbar (map settings). */
  readonly actions?: ReactNode;
}

interface Draft {
  readonly mode: 'auto' | 'manual';
  readonly positions: Map<string, Point>;
}

export function TopologyView(props: TopologyViewProps) {
  const { t } = useTranslation(['common', 'topology']);
  const format = useFormat();
  const words = useTopologyWords();
  const { graph, map, selection, onSelect } = props;

  // Layout of the whole graph (stable under "problems only" and the search).
  const allBundles = useMemo(() => bundleLinks(graph.links), [graph.links]);
  const auto = useMemo(
    () =>
      autoLayout({
        nodes: graph.nodes,
        links: allBundles.map((b) => ({ a: b.a, b: b.b })),
        dependencies: graph.dependencies,
      }),
    [graph.nodes, graph.dependencies, allBundles],
  );
  const merged = useMemo(() => {
    if (map === null || map.layoutMode === 'auto') {
      return { positions: auto.positions, fresh: new Set<string>(), blocks: auto.blocks };
    }
    const m = mergePositions(auto.positions, map.layout);
    return { positions: m.positions, fresh: m.fresh, blocks: [] };
  }, [auto, map]);

  // Edit mode.
  const [draft, setDraft] = useState<Draft | null>(null);
  const [saving, setSaving] = useState(false);
  const [outcome, setOutcome] = useState<SaveOutcome | null>(null);
  const [resetCount, setResetCount] = useState(0);
  const editing = draft !== null;
  const positions = draft?.positions ?? merged.positions;
  const startEdit = useCallback(() => {
    setOutcome(null);
    setDraft({ mode: 'manual', positions: new Map(merged.positions) });
  }, [merged.positions]);
  const onMove = useCallback((id: string, point: Point) => {
    setDraft((d) => {
      if (d === null) return d;
      const next = new Map(d.positions);
      next.set(id, point);
      return { mode: 'manual', positions: next };
    });
  }, []);
  const resetAuto = useCallback(() => {
    setDraft({ mode: 'auto', positions: new Map(auto.positions) });
    setResetCount((n) => n + 1);
  }, [auto.positions]);
  const save = useCallback(async () => {
    if (draft === null || map === null) return;
    setSaving(true);
    const result = await props.onSaveLayout({
      layoutMode: draft.mode,
      layout: draft.mode === 'auto' ? {} : layoutToSave(draft.positions),
      version: map.version,
    });
    setSaving(false);
    setOutcome(result);
    if (result === 'saved') {
      setDraft(null);
    }
  }, [draft, map, props]);

  // What is drawn.
  const shown = useMemo(
    () => (props.problems && !editing ? problemsOnly(graph) : graph),
    [graph, props.problems, editing],
  );
  const bundles = useMemo(() => bundleLinks(shown.links), [shown.links]);
  const allBundleMap = useMemo(() => new Map(allBundles.map((b) => [b.key, b])), [allBundles]);
  const nodeMap = useMemo(() => new Map(graph.nodes.map((n) => [n.id, n])), [graph.nodes]);
  const counts = useMemo(() => graphCounts(graph), [graph]);
  const problemCount = useMemo(
    () =>
      graph.nodes.filter(nodeHasProblem).length +
      graph.links.filter((l) => linkHasProblem(l.state)).length,
    [graph],
  );

  // Search: centre on the best match; Enter opens it, "next" walks the matches.
  const matches = useMemo(() => searchNodes(shown.nodes, props.q), [shown.nodes, props.q]);
  const [matchIndex, setMatchIndex] = useState(0);
  const [focusKey, setFocusKey] = useState(0);
  const current: TopoNode | null =
    matches.length === 0 ? null : (matches[matchIndex % matches.length] ?? null);
  const onQuery = (q: string) => {
    setMatchIndex(0);
    setFocusKey((n) => n + 1);
    props.onQuery(q);
  };
  const nextMatch = () => {
    setMatchIndex((i) => i + 1);
    setFocusKey((n) => n + 1);
  };

  const fitKey = `${map?.id ?? 'all'}|${props.problems ? 'p' : 'a'}|${String(resetCount)}`;
  const selectedBundle: LinkBundle | undefined =
    selection?.kind === 'link' ? allBundleMap.get(selection.key) : undefined;
  const panelOpen =
    selection !== null &&
    (selection.kind === 'node' ? nodeMap.has(selection.id) : selectedBundle !== undefined);

  const mapOptions = [
    {
      value: ALL_DEVICES,
      label: t('topology:page.allDevices'),
      search: t('topology:page.allDevices').toLowerCase(),
      'data-testid': 'topo-map-option-all',
    },
    ...props.maps.map((m) => ({
      value: m.id,
      label: <SafeText value={m.name} />,
      search: String(m.name).toLowerCase(),
      'data-testid': `topo-map-option-${m.id}`,
    })),
  ];

  const updated = props.updatedAt === null ? null : format.time(props.updatedAt);

  return (
    <div className="topo-view" data-testid="topo-view">
      <div className="topo-toolbar" role="toolbar" aria-label={t('topology:page.label')}>
        <Select<string>
          ariaLabel={t('topology:page.map')}
          value={map?.id ?? ALL_DEVICES}
          options={mapOptions}
          searchable
          width="md"
          disabled={editing}
          onChange={(value) => {
            props.onMapChange(value === ALL_DEVICES ? null : value);
          }}
          data-testid="topo-map-select"
        />
        <span className="topo-toolbar__search">
          <input
            type="search"
            className="ndm-input"
            value={props.q}
            maxLength={200}
            aria-label={t('topology:page.search')}
            placeholder={t('topology:page.searchPlaceholder')}
            onChange={(event) => {
              onQuery(event.target.value);
            }}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && current !== null) {
                event.preventDefault();
                onSelect({ kind: 'node', id: current.id });
              }
            }}
            data-testid="topo-search"
          />
        </span>
        {props.q.trim() === '' ? null : matches.length === 0 ? (
          <span className="topo-toolbar__meta" role="status" data-testid="topo-search-none">
            {t('topology:page.noMatch')}
          </span>
        ) : (
          <>
            <span className="topo-toolbar__meta" role="status" data-testid="topo-search-count">
              {t('topology:page.match', {
                position: (matchIndex % matches.length) + 1,
                count: matches.length,
              })}
            </span>
            {matches.length > 1 ? (
              <button
                type="button"
                className="control-button"
                onClick={nextMatch}
                data-testid="topo-search-next"
              >
                {t('topology:page.nextMatch')}
              </button>
            ) : null}
          </>
        )}
        <label className="topo-toolbar__check">
          <input
            type="checkbox"
            checked={props.problems}
            disabled={editing}
            onChange={(event) => {
              props.onProblems(event.target.checked);
            }}
            data-testid="topo-problems"
          />{' '}
          {t('topology:page.problemsOnly')}
        </label>
        <span className="topo-toolbar__spacer" />
        <span className="topo-toolbar__meta" data-testid="topo-counts">
          {t('topology:page.counts', { devices: graph.nodes.length, links: graph.links.length })}
          {' · '}
          {problemCount === 0
            ? t('topology:page.noProblems')
            : t('topology:page.problems', { count: problemCount })}
        </span>
        {updated === null ? null : (
          <span className="topo-toolbar__meta" data-testid="topo-updated">
            {t('topology:page.updated', { time: updated })}
          </span>
        )}
        {editing ? (
          <>
            <button
              type="button"
              className="control-button"
              onClick={resetAuto}
              disabled={saving}
              data-testid="topo-edit-reset"
            >
              {t('topology:edit.resetAuto')}
            </button>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setDraft(null);
                setOutcome(null);
                setResetCount((n) => n + 1);
              }}
              disabled={saving}
              data-testid="topo-edit-cancel"
            >
              {t('topology:edit.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              onClick={() => {
                void save();
              }}
              disabled={saving}
              data-testid="topo-edit-save"
            >
              {t('topology:edit.save')}
            </button>
          </>
        ) : props.canEdit && map !== null ? (
          <button
            type="button"
            className="control-button"
            onClick={startEdit}
            data-testid="topo-edit"
          >
            {t('topology:edit.start')}
          </button>
        ) : null}
        {props.actions}
      </div>
      {editing ? (
        <Notice tone="info" data-testid="topo-edit-hint">
          {t('topology:edit.hint')}
        </Notice>
      ) : null}
      {outcome === 'saved' ? (
        <Notice tone="success" live="polite" data-testid="topo-edit-saved">
          {t('topology:edit.saved')}
        </Notice>
      ) : outcome === 'conflict' ? (
        <Notice
          tone="error"
          live="assertive"
          data-testid="topo-edit-conflict"
          actions={
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setDraft(null);
                setOutcome(null);
                props.onReload();
              }}
              data-testid="topo-edit-reload"
            >
              {t('topology:edit.reload')}
            </button>
          }
        >
          {t('topology:edit.conflict')}
        </Notice>
      ) : outcome === 'failed' ? (
        <Notice tone="error" live="assertive" data-testid="topo-edit-failed">
          {t('topology:edit.failed')}
        </Notice>
      ) : null}
      {graph.hiddenDevices > 0 ? (
        <Notice tone="muted" data-testid="topo-hidden">
          {t('topology:page.hidden', { count: graph.hiddenDevices })}
        </Notice>
      ) : null}
      {graph.truncated ? (
        <Notice tone="warn" data-testid="topo-truncated">
          {t('topology:page.truncated')}
        </Notice>
      ) : null}
      {graph.nodes.length === 0 ? (
        <EmptyState
          title={t('topology:page.empty.title')}
          description={t('topology:page.empty.description')}
          data-testid="topo-empty"
        />
      ) : (
        <div className={`topo-body${panelOpen ? ' topo-body--panel' : ''}`}>
          <section className="topo-card topo-card--canvas" aria-label={t('topology:page.label')}>
            {props.refreshFailed ? (
              <p className="topo-stale" role="status" data-testid="topo-stale">
                <span aria-hidden="true">!</span>{' '}
                {t('topology:page.stale', { time: updated ?? '—' })}
              </p>
            ) : null}
            <TopologyCanvas
              nodes={shown.nodes}
              bundles={bundles}
              dependencies={shown.dependencies}
              positions={positions}
              blocks={editing || (map !== null && map.layoutMode === 'manual') ? [] : merged.blocks}
              fresh={editing ? undefined : merged.fresh}
              selection={selection}
              onSelect={onSelect}
              labels="auto"
              editable={editing}
              onMove={onMove}
              fitKey={fitKey}
              focusId={current?.id ?? null}
              focusKey={focusKey}
              label={t('topology:page.label')}
              describeNode={words.describeNode}
              describeBundle={words.describeBundle}
              data-testid="topo-canvas"
            />
            <TopologyLegend
              nodeCounts={counts.nodes}
              linkCounts={counts.links}
              showFresh={merged.fresh.size > 0}
              showDependencies={graph.dependencies.length > 0}
            />
          </section>
          {panelOpen ? (
            <TopologyPanel
              selection={selection}
              nodes={nodeMap}
              links={graph.links}
              bundles={allBundleMap}
              linkDetail={props.linkDetail}
              canRegister={props.canRegister}
              onSelect={onSelect}
            />
          ) : null}
        </div>
      )}
    </div>
  );
}

/** The bundle a link selection stands for (for the container's link-detail read). */
export function selectedLinkIds(
  selection: TopoSelection | null,
  links: TopoGraph['links'],
): readonly string[] {
  if (selection?.kind !== 'link') return [];
  return bundleLinks(links)
    .filter((b) => b.key === selection.key)
    .flatMap((b) => b.members.map((m) => m.id));
}
