// SPDX-License-Identifier: Apache-2.0
//
// XLog panel of the application dashboard (docs/15 §9.13 "XLog 실시간 패널", ADR-0010 C-264 (2)):
// the last five minutes of requests on the XLog canvas of the XLog screen (src/xlog), one point
// per request. While the dashboard is realtime (live or kiosk on a range that ends now) the points
// come from the `xlog` topic with the XLog screen's live session (useXLogLive: REST fill of the
// 5-minute window, then pushes; nothing is subscribed otherwise); else they are the five minutes
// that end at the dashboard's range end (`GET /apps/{appId}/xlog`, useXLogPoints), refreshed when
// the dashboard's range moves. The dashboard's instance filters apply where the points API can
// apply them. A drag opens the XLog screen on that window with the selection (`sel=`, live off), a
// point click the transaction detail, and the header link the XLog of the window.
//
// The module is loaded lazily by the dashboard (the canvas engine is not on its first path).
import { useCallback, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo } from '../../../api/errors';
import { toXlogPointFilters } from '../../../api/transactionSearch';
import { untrusted } from '../../../api/untrusted';
import { ErrorState } from '../../../components/ErrorState';
import {
  buildUrl,
  carriedState,
  defaultState,
  XLogQ,
  type Filter,
  type Kind,
  type Selection,
} from '../../../state/urlState';
import type { SamplingInfo } from '../../../xlog/sampling';
import { DEFAULT_CAPACITY, XLogBuffer } from '../../../xlog/XLogBuffer';
import { XLogCanvas, type XLogSelection } from '../../../xlog/XLogCanvas';
import type { XLogLoadTiming } from '../../xlog/data/loadTiming';
import { selectionFromRect } from '../../xlog/data/selection';
import { formatU64 } from '../../xlog/data/u64';
import { useXLogPoints } from '../../xlog/data/useXLogPoints';
import { xlogRequest } from '../../xlog/data/xlogQuery';
import { transactionDetailUrl } from '../../xlog/list/detailLink';
import { useXLogLive } from '../../xlog/live/useXLogLive';
import { LIVE_WINDOW_MS } from '../../xlog/live/XLogLiveController';

/** Height of the panel's chart, CSS px (the second row starts on the first screen at 1366×768). */
export const XLOG_PANEL_HEIGHT_PX = 260;
/** The panel's window: the XLog screen's live window (docs/15 §7.5). */
export const XLOG_PANEL_WINDOW_MS = LIVE_WINDOW_MS;

export interface XLogPanelProps {
  readonly appId: number;
  /** Live (or kiosk) on a range that ends now: the `xlog` topic. */
  readonly realtime: boolean;
  /** End of the dashboard's query range (epoch ms): the static window ends there. */
  readonly rangeTo: number;
  /** The environment filter (a topic and query parameter, never rendered). */
  readonly env: string | undefined;
  readonly kind: Kind;
  /** The dashboard's URL filters (the instance filters apply to the points). */
  readonly filters: readonly Filter[];
}

/** The XLog screen of a window with a selection (absolute range, live off, kind, env, filters). */
export function xlogSelectionUrl(
  appId: number,
  range: { readonly from: number; readonly to: number },
  sel: Selection | undefined,
  current: {
    readonly kind: Kind;
    readonly env: string | undefined;
    readonly filters: readonly Filter[];
  },
): string {
  return buildUrl(`/apps/${String(appId)}/xlog`, XLogQ, {
    ...defaultState(XLogQ),
    ...carriedState({
      kind: current.kind,
      env: current.env === undefined ? undefined : untrusted(current.env),
    }),
    filters: [...current.filters],
    time: { kind: 'absolute', from: Math.floor(range.from), to: Math.ceil(range.to) },
    live: false,
    sel,
  });
}

export function XLogPanel({ appId, realtime, rangeTo, env, kind, filters }: XLogPanelProps) {
  const { t } = useTranslation(['common', 'dashboard']);
  const navigate = useNavigate();
  const [liveBuffer] = useState(() => new XLogBuffer(DEFAULT_CAPACITY));
  const [staticBuffer] = useState(() => new XLogBuffer(DEFAULT_CAPACITY));
  const [attempt, setAttempt] = useState(0);
  const buffer = realtime ? liveBuffer : staticBuffer;

  const filtersKey = JSON.stringify(filters);
  const pointFilters = useMemo(
    () => toXlogPointFilters(JSON.parse(filtersKey) as Filter[]),
    [filtersKey],
  );

  const live = useXLogLive({
    enabled: realtime,
    appId,
    env,
    kind,
    filters: pointFilters,
    buffer: liveBuffer,
    attempt,
  });
  const staticRange = useMemo(
    () => ({ from: rangeTo - XLOG_PANEL_WINDOW_MS, to: rangeTo }),
    [rangeTo],
  );
  const query = useMemo(
    () => (realtime || pointFilters.empty ? null : xlogRequest(staticRange, kind, pointFilters)),
    [realtime, pointFilters, staticRange, kind],
  );
  // The points reach the buffer in the commit after the answer (useXLogPoints): their count comes
  // back through onLoaded, so the panel renders again with it.
  const [loaded, setLoaded] = useState<{ readonly key: string; readonly points: number } | null>(
    null,
  );
  const queryKey = query === null ? null : JSON.stringify([appId, query, attempt]);
  const onLoaded = useCallback(
    (load: XLogLoadTiming) => {
      setLoaded({ key: queryKey ?? '', points: load.points });
    },
    [queryKey],
  );
  const points = useXLogPoints({ appId, query, buffer: staticBuffer, attempt, onLoaded });
  const staticCount = loaded !== null && loaded.key === queryKey ? loaded.points : null;

  const status = realtime ? live.status : points.status;
  const error = realtime ? live.error : points.error;
  const meta = realtime ? live.meta : points.meta;
  const dictionary = realtime ? live.dictionary : points.dictionary;
  const shown = realtime ? (live.window ?? staticRange) : (points.range ?? staticRange);

  const sampling = useMemo<SamplingInfo | null>(
    () =>
      typeof meta?.shown === 'number' && typeof meta.total === 'number'
        ? { shown: meta.shown, total: meta.total }
        : null,
    [meta],
  );
  const threshold = typeof meta?.slow_threshold_ms === 'number' ? meta.slow_threshold_ms : null;

  const current = useMemo(() => ({ kind, env, filters }), [kind, env, filters]);
  const windowFrom = shown.from;
  const windowTo = shown.to;
  const onSelect = useCallback(
    (selection: XLogSelection) => {
      const sel = selectionFromRect(selection.rect);
      if (sel === null) {
        return;
      }
      void navigate(xlogSelectionUrl(appId, { from: windowFrom, to: windowTo }, sel, current));
    },
    [appId, windowFrom, windowTo, current, navigate],
  );
  const onPointClick = useCallback(
    (index: number) => {
      const txId = formatU64(buffer.txIdHi[index] ?? 0, buffer.txIdLo[index] ?? 0);
      const ts = buffer.ts[index] ?? 0;
      const back = xlogSelectionUrl(appId, { from: windowFrom, to: windowTo }, undefined, current);
      void navigate(transactionDetailUrl(appId, txId, ts, back));
    },
    [appId, buffer, windowFrom, windowTo, current, navigate],
  );

  const pointCount = realtime ? live.size : (staticCount ?? 0);
  const counted = realtime ? status === 'ready' : staticCount !== null;
  const hasPoints = buffer.size > 0 || pointCount > 0;
  let body;
  if (pointFilters.empty) {
    body = (
      <p className="dashboard-panel__note" data-testid="dashboard-xlog-impossible">
        {t('dashboard:xlogPanel.impossible')}
      </p>
    );
  } else if (status === 'error' && !hasPoints) {
    body = (
      <ErrorState
        compact
        error={errorInfo(error)}
        onRetry={() => {
          setAttempt((n) => n + 1);
        }}
        data-testid="dashboard-xlog-error"
      />
    );
  } else if (status !== 'ready' && !hasPoints) {
    body = (
      <div className="dashboard-skeleton dashboard-skeleton--xlog" aria-hidden="true">
        <span className="dashboard-skeleton__bar" />
      </div>
    );
  } else {
    body = (
      <>
        <XLogCanvas
          buffer={buffer}
          dictionary={dictionary}
          from={shown.from}
          to={shown.to}
          threshold={threshold}
          sampling={sampling}
          incremental={realtime}
          height={XLOG_PANEL_HEIGHT_PX}
          framed={false}
          onSelect={onSelect}
          onPointClick={onPointClick}
        />
        {status === 'ready' && counted && pointCount === 0 ? (
          <p className="dashboard-panel__overlay-note" data-testid="dashboard-xlog-empty">
            {t('dashboard:xlogPanel.empty')}
          </p>
        ) : null}
      </>
    );
  }

  return (
    <section
      className="dashboard-panel dashboard-xlog-panel"
      aria-labelledby="dashboard-xlog-title"
      data-testid="dashboard-xlog-panel"
      data-state={pointFilters.empty ? 'empty' : status}
      data-live={realtime ? 'true' : 'false'}
      data-point-count={pointCount}
      data-range-from={Math.round(shown.from)}
      data-range-to={Math.round(shown.to)}
    >
      <div className="dashboard-panel__head">
        <h2 id="dashboard-xlog-title" className="dashboard-panel__title">
          {t('dashboard:xlogPanel.title')}
        </h2>
        <span className="dashboard-panel__hint">
          {realtime ? t('dashboard:xlogPanel.hintLive') : t('dashboard:xlogPanel.hintRange')}
        </span>
        <span className="dashboard-panel__spacer" />
        <Link
          to={xlogSelectionUrl(appId, { from: shown.from, to: shown.to }, undefined, current)}
          className="dashboard-panel__link"
          data-testid="dashboard-xlog-open"
        >
          {t('dashboard:xlogPanel.open')}
        </Link>
      </div>
      <div className="dashboard-xlog-panel__chart">{body}</div>
    </section>
  );
}

export default XLogPanel;
