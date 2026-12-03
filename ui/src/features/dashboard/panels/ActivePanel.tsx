// SPDX-License-Identifier: Apache-2.0
//
// Active transactions panel of the application dashboard (docs/15 §9.13 "액티브 패널", ADR-0010
// C-264 (2), 05 §2.6): the running count, one bar per instance split into the four elapsed bands
// (the active screen's model and thresholds: the viewer's, else the operator default, else
// 1/3/8 s) and the four longest running requests with their state. Data: the active screen's
// snapshot (`GET /apps/{appId}/active`, the same cache entry) and, while the dashboard is realtime,
// the `active` topic every 5 s (a newer snapshot replaces the shown one as a whole, docs/15 §10;
// REST polling after 30 s of silence). Without realtime nothing is subscribed: on a range that ends
// now the snapshot is asked again once a minute; on a past range the panel says that running
// requests exist only now and links to the active screen. Bars and rows open the active screen
// (filtered to the instance). Names and SQL are collected strings (SafeText).
import { useQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  ACTIVE_REFRESH_MS,
  activeKey,
  getActive,
  parseActivePush,
  type ActiveInstance,
  type ActiveItem,
  type ActiveState,
} from '../../../api/active';
import { errorInfo } from '../../../api/errors';
import { ErrorState } from '../../../components/ErrorState';
import { SafeText } from '../../../components/SafeText';
import { ValueText } from '../../../components/ValueText';
import { useFormat } from '../../../i18n/format';
import type { PushFrame } from '../../../realtime/frames';
import { usePollingFallback, useTopic } from '../../../realtime/hooks';
import type { Kind } from '../../../state/urlState';
import {
  BANDS,
  bandOf,
  DEFAULT_THRESHOLDS,
  instanceBands,
  newerSnapshot,
  receiveSnapshot,
  summarize,
  type Band,
  type ReceivedSnapshot,
  type Thresholds,
} from '../../active/model';
import { operatorThresholds, readStoredThresholds } from '../../active/thresholdPreference';

/** Longest running requests listed (docs/15 §9.13 "가장 오래 걸리는 진행 중 요청 4건"). */
export const ACTIVE_PANEL_ROWS = 4;
/** Instances drawn before "+N more" (the panel keeps the XLog panel's height). */
export const ACTIVE_PANEL_INSTANCES = 6;
/** Refresh of the snapshot without realtime, on a range that ends now. */
const STATIC_REFRESH_MS = 60_000;

const STATE_KEYS = {
  SQL: 'dashboard:activePanel.state.SQL',
  HTTP: 'dashboard:activePanel.state.HTTP',
  DBC: 'dashboard:activePanel.state.DBC',
  METHOD: 'dashboard:activePanel.state.METHOD',
  ASYNC: 'dashboard:activePanel.state.ASYNC',
} as const satisfies Record<ActiveState, string>;

const KNOWN_STATES: ReadonlySet<string> = new Set(Object.keys(STATE_KEYS));

/** The state of an item as one of the five, or null for a value this UI does not know. */
function stateOf(value: string): ActiveState | null {
  const upper = value.trim().toUpperCase();
  return KNOWN_STATES.has(upper) ? (upper as ActiveState) : null;
}

/** The longest running items, longest first (ties: newest start last, then tx id). */
export function longestItems(items: readonly ActiveItem[], limit: number): ActiveItem[] {
  return [...items]
    .sort(
      (a, b) =>
        b.elapsed_ms - a.elapsed_ms ||
        a.instance_id - b.instance_id ||
        (a.tx_id < b.tx_id ? -1 : a.tx_id > b.tx_id ? 1 : 0),
    )
    .slice(0, Math.max(0, limit));
}

interface Received {
  readonly appId: number;
  readonly ws: ReceivedSnapshot | null;
}

export interface ActivePanelProps {
  readonly appId: number;
  /** Live (or kiosk) on a range that ends now: the `active` topic. */
  readonly realtime: boolean;
  /** The dashboard's range ends now (a snapshot of "now" belongs to it). */
  readonly endsNow: boolean;
  /** The dashboard's transaction kind: the longest requests of that kind (ALL: every kind). */
  readonly kind: Kind;
  /** The active transactions screen, optionally filtered to an instance (global keys carried). */
  readonly activeHref: (instanceId: number | null) => string;
}

export function ActivePanel({ appId, realtime, endsNow, kind, activeHref }: ActivePanelProps) {
  const { t } = useTranslation(['common', 'dashboard']);
  const format = useFormat();
  const polling = usePollingFallback();

  const query = useQuery({
    queryKey: activeKey(appId),
    queryFn: ({ signal }) => getActive(appId, signal),
    enabled: endsNow,
    refetchInterval: realtime ? (polling ? ACTIVE_REFRESH_MS : false) : STATIC_REFRESH_MS,
    refetchIntervalInBackground: false,
    refetchOnWindowFocus: false,
    retry: false,
  });
  const restData = query.data;
  const restAt = query.dataUpdatedAt;
  const rest = useMemo(
    () =>
      restData === undefined
        ? null
        : receiveSnapshot(restData.data, restData.meta.generated_at, restAt, 'rest'),
    [restData, restAt],
  );

  const [received, setReceived] = useState<Received>({ appId, ws: null });
  const ws = received.appId === appId && realtime ? received.ws : null;
  const refetch = query.refetch;
  useTopic('active', realtime ? { app: appId, kind: 'ALL' } : null, {
    onData: (frame: PushFrame) => {
      const data = parseActivePush(frame.data);
      const snapshot = data === null ? null : receiveSnapshot(data, frame.t, Date.now(), 'ws');
      if (snapshot === null) {
        return;
      }
      setReceived((previous) => ({
        appId,
        ws: newerSnapshot(previous.appId === appId ? previous.ws : null, snapshot),
      }));
    },
    onResync: () => {
      void refetch();
    },
  });
  const shown = rest === null ? ws : ws === null ? rest : newerSnapshot(ws, rest);

  // The viewer's thresholds (this browser), else the operator default, else 1/3/8 s (C-225 (3)).
  const thresholds: Thresholds = useMemo(
    () => readStoredThresholds() ?? operatorThresholds(restData?.data) ?? DEFAULT_THRESHOLDS,
    [restData],
  );
  const data = shown?.data;
  const instances: readonly ActiveInstance[] = useMemo(() => data?.per_instance ?? [], [data]);
  const items: readonly ActiveItem[] = useMemo(() => data?.items ?? [], [data]);
  const bands = useMemo(
    () =>
      [...instances]
        .sort((a, b) => b.count - a.count || a.instance_id - b.instance_id)
        .map((instance) => ({ instance, bands: instanceBands(instance, items, thresholds) })),
    [instances, items, thresholds],
  );
  const summary = useMemo(() => summarize(bands.map((entry) => entry.bands)), [bands]);
  const longest = useMemo(
    () =>
      longestItems(
        kind === 'ALL' ? items : items.filter((item) => item.kind === kind),
        ACTIVE_PANEL_ROWS,
      ),
    [items, kind],
  );
  const names = useMemo(
    () => new Map(instances.map((instance) => [instance.instance_id, instance.name] as const)),
    [instances],
  );
  const busiest = Math.max(1, ...bands.map((entry) => entry.bands.count));
  const shownBands = bands.slice(0, ACTIVE_PANEL_INSTANCES);
  const moreInstances = bands.length - shownBands.length;
  const bandLabel = (band: Band): string => {
    const [t1, t2, t3] = thresholds.map((value) => format.number(value, 1)) as [
      string,
      string,
      string,
    ];
    switch (band) {
      case 0:
        return t('dashboard:activePanel.band.first', { to: t1 });
      case 1:
        return t('dashboard:activePanel.band.middle', { from: t1, to: t2 });
      case 2:
        return t('dashboard:activePanel.band.middle', { from: t2, to: t3 });
      case 3:
        return t('dashboard:activePanel.band.last', { from: t3 });
    }
  };

  let state: 'past' | 'loading' | 'error' | 'empty' | 'ready';
  if (!endsNow) {
    state = 'past';
  } else if (shown === null) {
    state = query.isError ? 'error' : 'loading';
  } else {
    state = summary.total === 0 ? 'empty' : 'ready';
  }

  let body;
  switch (state) {
    case 'past':
      body = (
        <p className="dashboard-panel__note" data-testid="dashboard-active-past">
          {t('dashboard:activePanel.past')}
        </p>
      );
      break;
    case 'loading':
      body = (
        <div className="dashboard-skeleton dashboard-skeleton--active" aria-hidden="true">
          {[0, 1, 2, 3].map((index) => (
            <span key={index} className="dashboard-skeleton__bar" />
          ))}
        </div>
      );
      break;
    case 'error':
      body = (
        <ErrorState
          compact
          error={errorInfo(query.error)}
          onRetry={() => {
            void refetch();
          }}
          data-testid="dashboard-active-error"
        />
      );
      break;
    case 'empty':
      body = (
        <p className="dashboard-panel__note" data-testid="dashboard-active-empty">
          {t('dashboard:activePanel.empty')}
        </p>
      );
      break;
    case 'ready':
      body = (
        <>
          <ul
            className="dashboard-active__legend"
            aria-label={t('dashboard:activePanel.band.legend')}
          >
            {BANDS.map((band) => (
              <li key={band} className="dashboard-active__legend-item">
                <span
                  className={`dashboard-active__swatch dashboard-active__swatch--${String(band)}`}
                  aria-hidden="true"
                />
                {bandLabel(band)}
              </li>
            ))}
          </ul>
          <ul className="dashboard-active__bars" aria-label={t('dashboard:activePanel.bars')}>
            {shownBands.map(({ instance, bands: entry }) => (
              <li key={instance.instance_id}>
                <Link
                  to={activeHref(instance.instance_id)}
                  className="dashboard-active__bar"
                  data-testid={`dashboard-active-bar-${String(instance.instance_id)}`}
                  data-count={entry.count}
                  data-buckets={entry.bands.join(',')}
                >
                  <span className="dashboard-active__name">
                    {instance.name === null ? (
                      t('dashboard:activePanel.unnamed', { id: instance.instance_id })
                    ) : (
                      <SafeText value={instance.name} showTitle={false} />
                    )}
                  </span>
                  <span className="dashboard-active__track" aria-hidden="true">
                    {BANDS.map((band) =>
                      entry.bands[band] > 0 ? (
                        <span
                          key={band}
                          className={`dashboard-active__segment dashboard-active__swatch--${String(band)}`}
                          style={{ width: `${String((entry.bands[band] / busiest) * 100)}%` }}
                        />
                      ) : null,
                    )}
                  </span>
                  <span className="dashboard-active__count">{format.number(entry.count)}</span>
                  <span className="visually-hidden">
                    {BANDS.map(
                      (band) => `${bandLabel(band)}: ${format.number(entry.bands[band])}`,
                    ).join(', ')}
                  </span>
                </Link>
              </li>
            ))}
            {moreInstances > 0 ? (
              <li className="dashboard-panel__note" data-testid="dashboard-active-more">
                {t('dashboard:activePanel.moreInstances', { count: moreInstances })}
              </li>
            ) : null}
          </ul>
          <ol
            className="dashboard-active__longest"
            aria-label={t('dashboard:activePanel.longest')}
            data-testid="dashboard-active-longest"
          >
            {longest.map((item) => {
              const known = stateOf(item.state);
              const band = bandOf(item.elapsed_ms, thresholds);
              return (
                <li
                  key={`${String(item.instance_id)}:${item.tx_id}`}
                  className="dashboard-active__row"
                  data-testid="dashboard-active-row"
                  data-elapsed={item.elapsed_ms}
                  data-state={known ?? 'UNKNOWN'}
                >
                  <span
                    className={`dashboard-active__elapsed dashboard-active__elapsed--${String(band)}`}
                  >
                    <ValueText value={item.elapsed_ms} unit="ms" />
                  </span>
                  <span className="dashboard-active__service">
                    {item.service === null ? (
                      <span className="dashboard-panel__muted">
                        {t('dashboard:activePanel.noService')}
                      </span>
                    ) : (
                      <SafeText value={item.service} mono showTitle={false} />
                    )}
                  </span>
                  <span className="dashboard-active__state">
                    {known === null
                      ? t('dashboard:activePanel.state.unknown')
                      : t(STATE_KEYS[known])}
                  </span>
                  {/* The instance for assistive technology (the bars above show it visually). */}
                  {(names.get(item.instance_id) ?? null) === null ? null : (
                    <span className="visually-hidden">
                      {' · '}
                      <SafeText value={names.get(item.instance_id) ?? ''} showTitle={false} />
                    </span>
                  )}
                </li>
              );
            })}
          </ol>
        </>
      );
      break;
  }

  return (
    <section
      className="dashboard-panel dashboard-active-panel"
      aria-labelledby="dashboard-active-title"
      data-testid="dashboard-active-panel"
      data-state={state}
      data-live={realtime ? 'true' : 'false'}
      data-total={state === 'ready' || state === 'empty' ? summary.total : undefined}
    >
      <div className="dashboard-panel__head">
        <h2 id="dashboard-active-title" className="dashboard-panel__title">
          {t('dashboard:activePanel.title')}
        </h2>
        {state === 'ready' || state === 'empty' ? (
          <span className="dashboard-active__total" data-testid="dashboard-active-total">
            {format.number(summary.total)}
          </span>
        ) : null}
        {state === 'ready' && summary.slow > 0 ? (
          <span className="dashboard-active__slow" data-testid="dashboard-active-slow">
            {t('dashboard:activePanel.slow', {
              count: summary.slow,
              threshold: format.number(thresholds[2], 1),
            })}
          </span>
        ) : null}
        <span className="dashboard-panel__spacer" />
        <Link
          to={activeHref(null)}
          className="dashboard-panel__link"
          data-testid="dashboard-active-open"
        >
          {t('dashboard:activePanel.open')}
        </Link>
      </div>
      {body}
    </section>
  );
}
