// SPDX-License-Identifier: Apache-2.0
//
// The application map screen (docs/15 §9.15, F-U11, ADR-0010 C-266), shared by the map of one
// application (/apps/:appId/map, 1 hop, expandable to 2) and the map of an environment (/map):
// the layered drawing (callers left, callees right), the side panel of the selected node or edge,
// the legend, the notices of a partial answer (200-node cap, the trace window of the application
// edges, raw retention), a skeleton in the shape of the map while it loads and an empty state with
// the next action. Range, kind and environment are the global URL state (docs/15 §4.2); the depth,
// the selection and the zoom are page state; dragged positions are a per-viewer preference.
// On the environment map (and the two-hop map of an application) the databases and hosts of each
// application are grouped into one node by default (model/grouping.ts, ADR-0010 C-271): a group
// opens on click, "Show all" draws every node of the answer; the side panel reads the answer as
// it is. The legend sits at the foot of the map card, the notices above it.
import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../api/errors';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { Segmented } from '../../components/Segmented';
import { browserTimeZone, resolveForQuery } from '../../state/timeRange';
import { CommonQ, carriedState, type TimeRange } from '../../state/urlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { MapCanvas, type MapSelection } from './components/MapCanvas';
import { MapPanel } from './components/MapPanel';
import { MapLegend } from './components/MapParts';
import type { MapRange, MapScope } from './data/mapApi';
import { useMap } from './data/useMap';
import { groupDependencies, groupOwner, isGroup, type MapView } from './model/grouping';
import { layeredLayout, type Point } from './model/layout';
import { layoutNode } from './model/mapModel';
import { readPositions, writePositions } from './model/positions';

import './map.css';

/** Relative ranges are re-resolved this often (the statistics behind the map are per minute). */

/**
 * Width to height ratio of the map canvas the layout is made for (bands, layout.ts) until the
 * canvas is measured (round 4: the layout follows the measured drawing area).
 */
const MAP_VIEW_ASPECT = 2.4;

/** A measured aspect, rounded so that a few pixels of resize do not lay the map out again. */
function roundedAspect(width: number, height: number): number {
  return Math.round((width / height) * 10) / 10;
}
export const MAP_REFRESH_MS = 60_000;

/** Databases and hosts: one node per application ('grouped') or every node ('all'). */
export type DependencyMode = 'grouped' | 'all';

export interface MapScreenProps {
  readonly scope: MapScope;
  /** Root test id. */
  readonly testId: string;
  readonly title: string;
  readonly subtitle: ReactNode;
  /** Controls next to the title (the depth of an application map). */
  readonly controls?: ReactNode;
}

function scopeKey(scope: MapScope): string {
  return scope.kind === 'app'
    ? `app:${String(scope.appId)}:${String(scope.depth)}`
    : `env:${scope.env ?? '*'}`;
}

/** Skeleton in the shape of the map: a few node boxes in three columns. */
function MapSkeleton() {
  const { t } = useTranslation(['map', 'common']);
  return (
    <div
      className="map-skeleton"
      role="status"
      aria-label={t('map:loading.label')}
      data-testid="map-loading"
    >
      {[0, 1, 2].map((column) => (
        <div key={column} className="map-skeleton__column">
          {Array.from({ length: column === 1 ? 1 : 2 }, (_, i) => (
            <span
              key={i}
              className={`map-skeleton__node${column === 1 ? ' map-skeleton__node--wide' : ''}`}
            />
          ))}
        </div>
      ))}
    </div>
  );
}

export function MapScreen({ scope, testId, title, subtitle, controls }: MapScreenProps) {
  const { t } = useTranslation(['map', 'common']);
  const { state: url } = useUrlState(CommonQ);
  const { dispatch } = useTimeRange(CommonQ);
  const now = useClock(MAP_REFRESH_MS);
  const timeZone = useMemo(() => browserTimeZone(), []);
  const timeKey = JSON.stringify(url.time);
  const range = useMemo<MapRange>(() => {
    // The key, not url.time: the URL parser builds a new object on every render.
    const resolved = resolveForQuery(JSON.parse(timeKey) as TimeRange, now, timeZone);
    return { from: resolved.from, to: resolved.to };
  }, [timeKey, now, timeZone]);
  const enabled = scope.kind === 'env' || scope.appId > 0;
  const { status, map, meta, error, refreshing, retry } = useMap(scope, range, url.kind, enabled);

  const key = scopeKey(scope);
  const [chosen, setSelection] = useState<MapSelection | null>(null);
  const [moved, setMoved] = useState<{ key: string; positions: Map<string, Point> }>(() => ({
    key,
    positions: new Map(readPositions(key)),
  }));
  const [resets, setResets] = useState(0);
  // Bumped at the end of a move: the effect below saves the positions of that render.
  const [saves, setSaves] = useState(0);
  // Databases and hosts grouped per application where many applications are drawn.
  const groupable = scope.kind === 'env' || scope.depth === 2;
  const [mode, setMode] = useState<DependencyMode>('grouped');
  const [expanded, setExpanded] = useState<ReadonlySet<string>>(() => new Set());
  // Another map (scope): its own remembered positions, no selection, groups closed again.
  const [shownKey, setShownKey] = useState(key);
  if (shownKey !== key) {
    setShownKey(key);
    setSelection(null);
    setMoved({ key, positions: new Map(readPositions(key)) });
    setMode('grouped');
    setExpanded(new Set());
  }

  const nodes = useMemo(() => map?.nodes ?? [], [map]);
  const edges = useMemo(() => map?.edges ?? [], [map]);
  const centerApp = map === null ? null : map.center_app_id;
  const centerId = centerApp === null ? null : `app:${String(centerApp)}`;
  const view = useMemo<MapView>(() => {
    if (!groupable || mode === 'all') {
      return { nodes, edges, groups: 0 };
    }
    // The centre of an application map always shows its own databases and hosts.
    const open = new Set(expanded);
    if (centerId !== null) {
      open.add(centerId);
    }
    return groupDependencies(nodes, edges, { expanded: open });
  }, [groupable, mode, nodes, edges, expanded, centerId]);
  // After a group opens, the keyboard focus moves to its application (the group node is gone).
  const focusAfter = useRef<string | null>(null);
  const expand = useCallback((owner: string) => {
    focusAfter.current = owner;
    setExpanded((open) => new Set(open).add(owner));
  }, []);
  useEffect(() => {
    const id = focusAfter.current;
    if (id === null) {
      return;
    }
    focusAfter.current = null;
    const target = [...document.querySelectorAll<HTMLElement>('[data-testid="map-node"]')].find(
      (element) => element.getAttribute('data-node') === id,
    );
    target?.focus();
  }, [view]);
  // A selection that the current answer no longer has shows nothing (and is replaced by the next).
  const selection = useMemo<MapSelection | null>(() => {
    if (chosen === null) {
      return null;
    }
    const present =
      chosen.kind === 'node'
        ? nodes.some((n) => n.id === chosen.id)
        : edges.some((e) => `${e.from}>${e.to}` === chosen.key);
    return present ? chosen : null;
  }, [chosen, nodes, edges]);
  // The measured drawing area: a long chain of applications wraps into bands that fit it.
  const [aspect, setAspect] = useState(MAP_VIEW_ASPECT);
  const onViewport = useCallback((width: number, height: number) => {
    setAspect(roundedAspect(width, height));
  }, []);
  const layout = useMemo(
    () =>
      layeredLayout(
        view.nodes.map(layoutNode),
        view.edges.map((e) => ({ from: e.from, to: e.to })),
        {
          aspect,
          // A group of an application's databases and hosts sits right under the application, in
          // its column (round 4): half the layers, so an environment fits one band.
          attach: new Map(view.nodes.filter(isGroup).map((group) => [group.id, group.owner])),
        },
      ),
    [view, aspect],
  );
  // A click on a group opens it; an edge or node the grouped view hides opens its group first.
  const viewEdges = view.edges;
  const select = useCallback(
    (next: MapSelection | null) => {
      if (next !== null && next.kind === 'node') {
        const owner = groupOwner(next.id);
        if (owner !== null) {
          expand(owner);
          return;
        }
      }
      if (next !== null && next.kind === 'edge') {
        const cut = next.key.indexOf('>');
        const from = cut === -1 ? '' : next.key.slice(0, cut);
        const owner = groupOwner(cut === -1 ? '' : next.key.slice(cut + 1));
        if (owner !== null) {
          expand(owner);
          return;
        }
        if (from !== '' && !viewEdges.some((e) => `${e.from}>${e.to}` === next.key)) {
          expand(from);
        }
      }
      setSelection(next);
    },
    [expand, viewEdges],
  );
  const positions = useMemo(() => {
    const out = new Map<string, Point>(layout.positions);
    for (const [id, p] of moved.positions) {
      if (out.has(id)) {
        out.set(id, p);
      }
    }
    return out;
  }, [layout, moved]);

  const onMove = useCallback((id: string, point: Point) => {
    setMoved((m) => {
      const next = new Map(m.positions);
      next.set(id, point);
      return { key: m.key, positions: next };
    });
  }, []);
  const onMoveEnd = useCallback(() => {
    setSaves((n) => n + 1);
  }, []);
  const savedAt = useRef(0);
  useEffect(() => {
    // Only a finished move saves (not every pointer move); its render has the final positions.
    if (saves > savedAt.current) {
      savedAt.current = saves;
      writePositions(moved.key, moved.positions);
    }
  }, [saves, moved]);
  const resetLayout = (): void => {
    writePositions(key, new Map());
    setMoved({ key, positions: new Map() });
    setResets((r) => r + 1);
  };

  // Esc closes the details (docs/15 §13 shortcuts).
  useEffect(() => {
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        setSelection(null);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => {
      window.removeEventListener('keydown', onKey);
    };
  }, []);

  const empty = status === 'ready' && nodes.length === 0;
  const lonely =
    status === 'ready' &&
    nodes.length > 0 &&
    edges.length === 0 &&
    nodes.every((n) => n.type === 'app' && n.calls === 0);
  const dataState = status === 'ready' ? (empty ? 'empty' : 'ready') : status;
  const rangeMinutes = (range.to - range.from) / 60_000;
  const traceWindow = map === null ? null : map.trace_window;
  const traceMinutes =
    traceWindow === null
      ? null
      : Math.round((Date.parse(traceWindow.to) - Date.parse(traceWindow.from)) / 60_000);
  const carried = carriedState(url);

  const fitKey = `${key}:${String(resets)}:${groupable ? mode : 'all'}:${String(expanded.size)}:${String(aspect)}`;
  const canvas = (
    <MapCanvas
      nodes={view.nodes}
      edges={view.edges}
      positions={positions}
      centerId={centerId}
      selection={selection}
      onSelect={select}
      onMove={onMove}
      onMoveEnd={onMoveEnd}
      fitKey={fitKey}
      bandOf={layout.bandOf}
      onViewport={onViewport}
    />
  );

  let body: ReactNode;
  if (status === 'loading') {
    body = <MapSkeleton />;
  } else if (status === 'error') {
    body = <ErrorState error={errorInfo(error)} onRetry={retry} data-testid="map-error" />;
  } else if (empty || lonely) {
    body = (
      <>
        {lonely ? canvas : null}
        <EmptyState
          compact={lonely}
          title={empty && scope.kind === 'env' ? t('map:empty.titleNoApps') : t('map:empty.title')}
          description={
            empty && scope.kind === 'env'
              ? t('map:empty.descriptionNoApps')
              : t('map:empty.description')
          }
          onWidenRange={() => {
            dispatch({ type: 'zoomOut' });
          }}
          data-testid="map-empty"
        />
      </>
    );
  } else {
    body = canvas;
  }

  const groupControl = groupable ? (
    <Segmented<DependencyMode>
      ariaLabel={t('map:deps.label')}
      value={mode}
      onChange={(next) => {
        setMode(next);
        setExpanded(new Set());
      }}
      options={[
        { value: 'grouped', label: t('map:deps.grouped'), 'data-testid': 'map-deps-grouped' },
        { value: 'all', label: t('map:deps.all'), 'data-testid': 'map-deps-all' },
      ]}
      data-testid="map-deps"
    />
  ) : null;

  return (
    <section
      className="map-page"
      aria-labelledby={`${testId}-title`}
      aria-busy={status === 'loading' || refreshing || undefined}
      data-testid={testId}
      data-state={dataState}
      data-range-from={range.from}
      data-range-to={range.to}
      data-groups={view.groups}
    >
      <PageHeader
        titleId={`${testId}-title`}
        className="map-page__header"
        title={<span data-testid={`${testId}-title`}>{title}</span>}
        description={<span className="map-page__subtitle">{subtitle}</span>}
        actions={
          <>
            {controls}
            {groupControl}
            <button
              type="button"
              className="control-button"
              title={t('map:controls.resetLayoutHint')}
              disabled={moved.positions.size === 0}
              onClick={resetLayout}
              data-testid="map-reset-layout"
            >
              {t('map:controls.resetLayout')}
            </button>
          </>
        }
      />
      {status === 'ready' && meta?.truncated === true && map !== null ? (
        <Notice tone="warn" data-testid="map-notice-truncated">
          {t('map:notice.truncated', { shown: map.nodes.length, total: map.nodes_total })}
        </Notice>
      ) : null}
      {status === 'ready' && map !== null && !empty && traceMinutes === null ? (
        <Notice tone="info" data-testid="map-notice-trace">
          {t('map:notice.noTraceWindow')}
        </Notice>
      ) : null}
      {status === 'ready' && traceMinutes !== null && traceMinutes < Math.floor(rangeMinutes) ? (
        <Notice tone="info" data-testid="map-notice-trace">
          {t('map:notice.traceWindow', { minutes: traceMinutes })}
        </Notice>
      ) : null}
      {status === 'ready' && meta?.retention_exceeded === true ? (
        <Notice tone="warn" data-testid="map-notice-retention">
          {t('map:notice.retention')}
        </Notice>
      ) : null}
      {refreshing ? (
        <span className="visually-hidden" role="status">
          {t('map:notice.refreshing')}
        </span>
      ) : null}
      <div className={`map-page__body${selection === null ? '' : ' map-page__body--panel'}`}>
        <div className="map-card map-card--canvas">
          {body}
          <div className="map-card__footer">
            {view.groups > 0 ? (
              <p className="map-card__hint" data-testid="map-groups-hint">
                {t('map:deps.hint', { count: view.groups })}
              </p>
            ) : null}
            <MapLegend grouped={view.groups > 0} />
          </div>
        </div>
        {selection !== null && map !== null ? (
          <MapPanel
            selection={selection}
            nodes={nodes}
            edges={edges}
            centerId={centerId}
            carried={carried}
            onSelect={select}
          />
        ) : null}
      </div>
    </section>
  );
}
