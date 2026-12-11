// SPDX-License-Identifier: Apache-2.0
//
// The merged realtime XLog of several applications (live console, ADR-0011 C-329 (2), docs/15
// live console section): one canvas over one shared buffer, filled by one XLogLiveController and
// one `xlog` subscription per application (at most 12; the WS client allows 20 in all), each
// writing its application's index into the points' `source` column. Dots keep the response time
// status colours, or, with `appColors`, the colour of their application (stable by its place in
// `appIds`, named in the legend). The y perspective (C-331 (1)) is honoured: only its extra column
// is asked for, points without a value are not drawn and are counted.
//
// A drag (or the keyboard band selection) reports the selection with the points per application
// to `onAnalyze`; `liveAnalysisHref` turns it into the XLog screen of one application with the
// frozen window, the selection and the perspective (the C-331 drag analysis).
//
// Application names come from the caller (collected text, SafeText/text nodes only: the legend
// and the tooltip render them as text, SEC-137).
import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import type { XlogPointFilters } from '../../../api/transactionSearch';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { getWsManager } from '../../../realtime/hooks';
import { buildUrl, defaultState, XLogQ, type Kind, type Selection } from '../../../state/urlState';
import type { YField } from '../../../xlog/perspective';
import { DEFAULT_CAPACITY, XLogBuffer, type XLogDictionary } from '../../../xlog/XLogBuffer';
import { XLogCanvas, type XLogSelection } from '../../../xlog/XLogCanvas';
import { LocalDictionary } from '../data/dictionary';
import { rectFromSelection, SEL_UNBOUNDED_MS, selectionFromRect } from '../data/selection';
import { fetchXLogPoints } from '../data/xlogApi';
import { xlogRequest, xlogTopicParams } from '../data/xlogQuery';

import { XLogLiveController, type LiveWindow } from './XLogLiveController';

import './liveXLogPanel.css';

/** Most applications of one panel (C-329 (2): subscriptions ≤ 12). */
export const LIVE_XLOG_MAX_APPS = 12;

/** No point filter: the console shows every transaction of the kind. */
const NO_FILTERS: XlogPointFilters = { service: [], instance: [], unapplied: [], empty: false };

export interface LiveXLogPanelProps {
  /** Applications to merge, in display order (the first 12 distinct ids are used). */
  readonly appIds: readonly number[];
  /** Colour the dots by application instead of the response time status. */
  readonly appColors: boolean;
  /** Plot height in CSS pixels (default 280). */
  readonly height?: number;
  /** The y perspective (C-331 (1)); response time by default. */
  readonly yField?: YField;
  /** Transaction kind (default HTTP, like the XLog screen). */
  readonly kind?: Kind;
  /** Environment of the subscriptions (the global environment), if any. */
  readonly env?: string;
  /** Names of the applications by id (collected text) for the legend and the tooltip. */
  readonly appNames?: Readonly<Record<number, string>>;
  /** A drag or keyboard band selection: the selection and the points per application. */
  readonly onAnalyze?: (analysis: LiveXLogAnalysis) => void;
}

/** What a selection on the merged chart holds. */
export interface LiveXLogAnalysis {
  /** The selection in the XLog URL form (y bounds in the perspective's unit). */
  readonly selection: Selection;
  readonly yField: YField;
  /** The window the chart showed (whole milliseconds), to open the XLog screen on it. */
  readonly window: LiveWindow;
  /** Points per application inside the selection, most first (applications without any left out). */
  readonly apps: readonly { readonly appId: number; readonly count: number }[];
}

/** The distinct ids of a selection, in order, at most LIVE_XLOG_MAX_APPS. */
export function liveAppIds(appIds: readonly number[]): number[] {
  const out: number[] = [];
  for (const id of appIds) {
    if (Number.isInteger(id) && id > 0 && !out.includes(id)) {
      out.push(id);
      if (out.length === LIVE_XLOG_MAX_APPS) {
        break;
      }
    }
  }
  return out;
}

/**
 * Points of each source inside a selection (inclusive bounds, the perspective's column; a point
 * without a value is never inside), as `[appId, count]` most first. O(points).
 */
export function countBySource(
  buffer: XLogBuffer,
  sel: Selection,
  appIds: readonly number[],
  field: YField = 'elapsed',
): { appId: number; count: number }[] {
  const counts = new Uint32Array(appIds.length);
  const values = buffer.column(field);
  const upper = sel.msMax >= SEL_UNBOUNDED_MS ? Number.POSITIVE_INFINITY : sel.msMax;
  for (let logical = 0; logical < buffer.size; logical += 1) {
    const p = buffer.physical(logical);
    const ts = buffer.ts[p] ?? 0;
    const y = values[p] ?? -1;
    if (ts >= sel.tsFrom && ts <= sel.tsTo && y >= 0 && y >= sel.msMin && y <= upper) {
      const source = buffer.source[p] ?? 0;
      if (source < counts.length) {
        counts[source] = (counts[source] ?? 0) + 1;
      }
    }
  }
  const out: { appId: number; count: number }[] = [];
  appIds.forEach((appId, index) => {
    const count = counts[index] ?? 0;
    if (count > 0) {
      out.push({ appId, count });
    }
  });
  return out.sort((a, b) => b.count - a.count);
}

/**
 * The XLog screen of one application on an analysis: the frozen window as an absolute range, the
 * selection, the perspective and the environment (live off, like a drag on the XLog screen).
 */
export function liveAnalysisHref(
  appId: number,
  analysis: Pick<LiveXLogAnalysis, 'selection' | 'yField' | 'window'>,
): string {
  const state = {
    ...defaultState(XLogQ),
    time: {
      kind: 'absolute' as const,
      from: Math.floor(analysis.window.from),
      to: Math.ceil(analysis.window.to),
    },
    live: false,
    sel: analysis.selection,
    y: analysis.yField,
  };
  return buildUrl(`/apps/${String(appId)}/xlog`, XLogQ, state);
}

/** The applications' load states of one merged session (`key`). */
interface LoadView {
  readonly key: string;
  readonly loaded: number;
  readonly failed: readonly unknown[];
}

export function LiveXLogPanel({
  appIds,
  appColors,
  height = 280,
  yField = 'elapsed',
  kind = 'HTTP',
  env,
  appNames,
  onAnalyze,
}: LiveXLogPanelProps) {
  const { t } = useTranslation(['common', 'xlog']);
  const [buffer] = useState(() => new XLogBuffer(DEFAULT_CAPACITY));
  const idsKey = JSON.stringify(liveAppIds(appIds));
  const ids = useMemo(() => JSON.parse(idsKey) as number[], [idsKey]);
  const sessionKey = JSON.stringify({ ids, yField, kind, env: env ?? null });
  const [attempt, setAttempt] = useState(0);
  const key = `${sessionKey}#${String(attempt)}`;
  // One dictionary per session, shared by its controllers (names of services and instances).
  const sessionDictionary = useMemo(() => ({ key, dictionary: new LocalDictionary() }), [key]);
  const shared = sessionDictionary.dictionary;
  const [loads, setLoads] = useState<LoadView | null>(null);
  const [liveWindow, setLiveWindow] = useState<LiveWindow | null>(null);
  // A selection belongs to the session it was made in.
  const [selected, setSelected] = useState<{ key: string; sel: Selection } | null>(null);
  const selection = selected?.key === key ? selected.sel : null;
  const onAnalyzeRef = useRef(onAnalyze);
  useEffect(() => {
    onAnalyzeRef.current = onAnalyze;
  });

  useEffect(() => {
    const params = JSON.parse(sessionKey) as {
      ids: number[];
      yField: YField;
      kind: Kind;
      env: string | null;
    };
    const { key: sessionId, dictionary } = sessionDictionary;
    buffer.clear();
    const update = (change: (view: LoadView) => LoadView): void => {
      setLoads((current) =>
        change(current?.key === sessionId ? current : { key: sessionId, loaded: 0, failed: [] }),
      );
    };
    const stops: (() => void)[] = [];
    params.ids.forEach((appId, source) => {
      const controller = new XLogLiveController({
        buffer,
        shared: { dictionary, source },
        fetchPoints: (range, signal) =>
          fetchXLogPoints(
            appId,
            xlogRequest(range, params.kind, NO_FILTERS, params.yField),
            signal,
          ),
        // Every controller moves the same 5-minute window; the first one reports it.
        onWindow: source === 0 ? setLiveWindow : () => undefined,
        onLoad: () => {
          update((view) => ({ ...view, loaded: view.loaded + 1 }));
        },
        onError: (error) => {
          update((view) => ({ ...view, failed: [...view.failed, error] }));
        },
      });
      controller.start();
      const unsubscribe = getWsManager().subscribe(
        'xlog',
        xlogTopicParams(appId, params.env ?? undefined, params.kind, NO_FILTERS, params.yField),
        {
          onData: (frame) => {
            controller.onPush(frame);
          },
          onResync: (lastTs) => {
            controller.resync(lastTs);
          },
        },
      );
      stops.push(() => {
        unsubscribe();
        controller.stop();
      });
    });
    return () => {
      for (const stop of stops) {
        stop();
      }
    };
  }, [sessionKey, sessionDictionary, buffer]);

  // The names by `source` index for the legend and the tooltip (no data reload when they change).
  const names = useMemo(
    () => ids.map((id) => appNames?.[id] ?? t('xlog:live.appFallback', { id })),
    [ids, appNames, t],
  );
  const dictionary = useMemo<XLogDictionary>(
    () => ({
      get services() {
        return shared.services;
      },
      get instances() {
        return shared.instances;
      },
      errorClasses: null,
      sources: names,
    }),
    [shared, names],
  );

  const onSelect = (next: XLogSelection): void => {
    const sel = selectionFromRect(next.rect);
    if (sel === null || liveWindow === null) {
      return;
    }
    setSelected({ key, sel });
    onAnalyzeRef.current?.({
      selection: sel,
      yField,
      window: { from: Math.floor(liveWindow.from), to: Math.ceil(liveWindow.to) },
      apps: countBySource(buffer, sel, ids, yField),
    });
  };

  const session = loads?.key === key ? loads : null;
  const failed = session?.failed.length ?? 0;
  const loaded = session?.loaded ?? 0;
  const state =
    ids.length === 0
      ? 'empty'
      : failed >= ids.length
        ? 'error'
        : loaded + failed < ids.length && buffer.size === 0
          ? 'loading'
          : 'ready';

  let body;
  if (state === 'empty') {
    body = <p className="xlog-live-panel__note">{t('xlog:live.noApps')}</p>;
  } else if (state === 'error') {
    body = (
      <ErrorState
        compact
        error={errorInfo(session?.failed[0])}
        onRetry={() => {
          setAttempt((n) => n + 1);
        }}
        data-testid="live-xlog-error"
      />
    );
  } else if (state === 'loading' || liveWindow === null) {
    body = <LoadingState variant="chart" data-testid="live-xlog-loading" />;
  } else {
    body = (
      <XLogCanvas
        buffer={buffer}
        dictionary={dictionary}
        from={liveWindow.from}
        to={liveWindow.to}
        colorBy={appColors ? 'source' : 'status'}
        yField={yField}
        selection={selection === null ? null : rectFromSelection(selection)}
        incremental
        height={height}
        keyboardSelection
        onSelect={onSelect}
      />
    );
  }

  return (
    <div
      className="xlog-live-panel"
      data-testid="live-xlog"
      data-state={state}
      data-apps={ids.join(',')}
      data-y-field={yField}
      data-point-count={buffer.size}
    >
      {failed > 0 && state !== 'error' ? (
        <p className="xlog-live-panel__note" role="status" data-testid="live-xlog-partial">
          {t('xlog:live.someFailed', { count: failed, total: ids.length })}
        </p>
      ) : null}
      {body}
    </div>
  );
}
