// SPDX-License-Identifier: Apache-2.0
//
// The application map screen (docs/15 §9.15, F-U11, ADR-0010 C-266), shared by the map of one
// application (/apps/:appId/map, 1 hop, expandable to 2) and the map of an environment (/map):
// the layered drawing (callers left, callees right), the side panel of the selected node or edge,
// the legend, the notices of a partial answer (200-node cap, the trace window of the application
// edges, raw retention), a skeleton in the shape of the map while it loads and an empty state with
// the next action. Range, kind and environment are the global URL state (docs/15 §4.2); the depth,
// the selection and the zoom are page state; dragged positions are a per-viewer preference.
import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../api/errors';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { browserTimeZone, resolveForQuery } from '../../state/timeRange';
import { CommonQ, carriedState, type TimeRange } from '../../state/urlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { MapCanvas, type MapSelection } from './components/MapCanvas';
import { MapPanel } from './components/MapPanel';
import { MapLegend } from './components/MapParts';
import type { MapRange, MapScope } from './data/mapApi';
import { useMap } from './data/useMap';
import { layeredLayout, type Point } from './model/layout';
import { layoutNode } from './model/mapModel';
import { readPositions, writePositions } from './model/positions';

import './map.css';

/** Relative ranges are re-resolved this often (the statistics behind the map are per minute). */
export const MAP_REFRESH_MS = 60_000;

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
  // Another map (scope): its own remembered positions and no selection.
  const [shownKey, setShownKey] = useState(key);
  if (shownKey !== key) {
    setShownKey(key);
    setSelection(null);
    setMoved({ key, positions: new Map(readPositions(key)) });
  }

  const nodes = useMemo(() => map?.nodes ?? [], [map]);
  const edges = useMemo(() => map?.edges ?? [], [map]);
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
  const layout = useMemo(
    () =>
      layeredLayout(
        nodes.map(layoutNode),
        edges.map((e) => ({ from: e.from, to: e.to })),
      ),
    [nodes, edges],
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

  const centerApp = map === null ? null : map.center_app_id;
  const centerId = centerApp === null ? null : `app:${String(centerApp)}`;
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

  let body: ReactNode;
  if (status === 'loading') {
    body = <MapSkeleton />;
  } else if (status === 'error') {
    body = <ErrorState error={errorInfo(error)} onRetry={retry} data-testid="map-error" />;
  } else if (empty || lonely) {
    body = (
      <>
        {lonely ? (
          <MapCanvas
            nodes={nodes}
            edges={edges}
            positions={positions}
            centerId={centerId}
            selection={selection}
            onSelect={setSelection}
            onMove={onMove}
            onMoveEnd={onMoveEnd}
            fitKey={`${key}:${String(resets)}`}
          />
        ) : null}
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
    body = (
      <MapCanvas
        nodes={nodes}
        edges={edges}
        positions={positions}
        centerId={centerId}
        selection={selection}
        onSelect={setSelection}
        onMove={onMove}
        onMoveEnd={onMoveEnd}
        fitKey={`${key}:${String(resets)}`}
      />
    );
  }

  return (
    <section
      className="map-page"
      aria-labelledby={`${testId}-title`}
      aria-busy={status === 'loading' || refreshing || undefined}
      data-testid={testId}
      data-state={dataState}
      data-range-from={range.from}
      data-range-to={range.to}
    >
      <header className="map-page__header">
        <div className="map-page__heading">
          <h1 id={`${testId}-title`} className="map-page__title" data-testid={`${testId}-title`}>
            {title}
          </h1>
          <p className="map-page__subtitle">{subtitle}</p>
        </div>
        <div className="map-page__toolbar">
          {controls}
          <button
            type="button"
            className="map-button"
            title={t('map:controls.resetLayoutHint')}
            disabled={moved.positions.size === 0}
            onClick={resetLayout}
            data-testid="map-reset-layout"
          >
            {t('map:controls.resetLayout')}
          </button>
        </div>
      </header>
      {status === 'ready' && meta?.truncated === true && map !== null ? (
        <p className="map-notice" role="note" data-testid="map-notice-truncated">
          {t('map:notice.truncated', { shown: map.nodes.length, total: map.nodes_total })}
        </p>
      ) : null}
      {status === 'ready' && map !== null && !empty && traceMinutes === null ? (
        <p className="map-notice" role="note" data-testid="map-notice-trace">
          {t('map:notice.noTraceWindow')}
        </p>
      ) : null}
      {status === 'ready' && traceMinutes !== null && traceMinutes < Math.floor(rangeMinutes) ? (
        <p className="map-notice" role="note" data-testid="map-notice-trace">
          {t('map:notice.traceWindow', { minutes: traceMinutes })}
        </p>
      ) : null}
      {status === 'ready' && meta?.retention_exceeded === true ? (
        <p className="map-notice" role="note" data-testid="map-notice-retention">
          {t('map:notice.retention')}
        </p>
      ) : null}
      {refreshing ? (
        <span className="visually-hidden" role="status">
          {t('map:notice.refreshing')}
        </span>
      ) : null}
      <div className={`map-page__body${selection === null ? '' : ' map-page__body--panel'}`}>
        <div className="map-card map-card--canvas">{body}</div>
        {selection !== null && map !== null ? (
          <MapPanel
            selection={selection}
            nodes={nodes}
            edges={edges}
            centerId={centerId}
            carried={carried}
            onSelect={setSelection}
          />
        ) : null}
      </div>
      <MapLegend />
    </section>
  );
}
