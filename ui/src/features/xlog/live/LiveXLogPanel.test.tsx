// SPDX-License-Identifier: Apache-2.0
//
// T-UI-577: the merged realtime XLog of the live console (ADR-0011 C-329 (2), C-331): one buffer
// filled by one controller and one `xlog` subscription per application (at most 12), every point
// tagged with its application, colours by application named in the legend, the perspective's
// column asked for, and a selection reported with the points per application and an XLog link.
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }
import { act, render, screen, waitFor } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { installCanvasMock, mockLayout } from '../../../../test/canvasMock';
import { fakeSockets } from '../../../../test/fakeWebSocket';
import type { ResponseMeta } from '../../../api/client';
import { createI18n } from '../../../i18n';
import { INITIAL_CONNECTION_STATE, useConnectionStore } from '../../../realtime/connectionStore';
import type { PushFrame } from '../../../realtime/frames';
import { setWsManager } from '../../../realtime/hooks';
import { WsManager } from '../../../realtime/WsManager';
import { parseUrl, XLogQ } from '../../../state/urlState';
import { XLogBuffer } from '../../../xlog/XLogBuffer';
import { LocalDictionary } from '../data/dictionary';
import type { XLogPoints } from '../data/xlogApi';

import {
  countBySource,
  LIVE_XLOG_MAX_APPS,
  liveAnalysisHref,
  liveAppIds,
  LiveXLogPanel,
} from './LiveXLogPanel';
import { XLogLiveController } from './XLogLiveController';

const api = vi.hoisted(() => ({
  requests: [] as {
    readonly appId: number;
    readonly query: Readonly<Record<string, unknown>>;
    resolve(value: unknown): void;
  }[],
}));
vi.mock('../data/xlogApi', async (importOriginal) => ({
  ...(await importOriginal<Record<string, unknown>>()),
  fetchXLogPoints: (appId: number, query: Record<string, unknown>) =>
    new Promise((resolve) => {
      api.requests.push({ appId, query, resolve });
    }),
}));

const META: ResponseMeta = { request_id: 'r', generated_at: '2026-12-11T00:00:00Z' };

function points(
  txIds: readonly string[],
  ts: number,
  extra: Record<string, unknown> = {},
  instance = 1,
): XLogPoints {
  return {
    data: {
      tx_id: [...txIds],
      ts: txIds.map((_, i) => ts + i * 1_000),
      elapsed_ms: txIds.map((_, i) => 100 + i),
      status: txIds.map(() => 0),
      instance_id: txIds.map(() => instance),
      service_id: txIds.map(() => '7'),
      kind: txIds.map(() => 1),
      dictionary: { service: { '7': 'GET /a' }, instance: { [String(instance)]: 'web' } },
      ...extra,
    },
    meta: META,
  } as unknown as XLogPoints;
}

describe('T-UI-577 merged live XLog of several applications (C-329 (2))', () => {
  it('T-UI-577 uses each application once, at most 12', () => {
    expect(liveAppIds([3, 1, 3, 0, -2, 1.5, 9])).toEqual([3, 1, 9]);
    const many = Array.from({ length: 20 }, (_, i) => i + 1);
    expect(liveAppIds(many)).toHaveLength(LIVE_XLOG_MAX_APPS);
    expect(liveAppIds(many)).toEqual(many.slice(0, 12));
  });

  it('T-UI-577 two controllers fill one buffer without clearing each other, each with its source', async () => {
    const buffer = new XLogBuffer(64);
    const dictionary = new LocalDictionary();
    const now = Date.now();
    const resolvers: ((value: XLogPoints) => void)[] = [];
    const make = (source: number) =>
      new XLogLiveController({
        buffer,
        shared: { dictionary, source },
        fetchPoints: () =>
          new Promise<XLogPoints>((resolve) => {
            resolvers.push(resolve);
          }),
        onWindow: () => undefined,
        onLoad: () => undefined,
        onError: () => undefined,
      });
    const first = make(0);
    const second = make(1);
    first.start();
    second.start();
    resolvers[0]?.(points(['1', '2'], now - 60_000));
    await Promise.resolve();
    resolvers[1]?.(points(['3', '4', '5'], now - 50_000, {}, 2));
    await Promise.resolve();
    // The second initial load kept the first application's points.
    expect(buffer.size).toBe(5);
    const sources = Array.from(
      { length: buffer.size },
      (_, i) => buffer.source[buffer.physical(i)],
    );
    expect(sources).toEqual([0, 0, 1, 1, 1]);
    // One dictionary for both: both instances are known.
    expect(dictionary.instanceCount).toBe(2);
    // A push of the second application is tagged with its source.
    const frame: PushFrame = {
      op: 'push',
      id: 's',
      topic: 'xlog',
      t: new Date(now).toISOString(),
      data: points(['6'], now - 1_000).data,
    };
    second.onPush(frame);
    expect(buffer.source[buffer.physical(buffer.size - 1)]).toBe(1);
    first.stop();
    second.stop();
  });

  it('T-UI-577 counts the selected points per application and links the XLog of one of them', () => {
    const buffer = new XLogBuffer(16);
    buffer.appendColumns({
      ts: [1_000, 2_000, 3_000, 4_000],
      elapsed: [10, 20, 30, 40],
      status: [0, 0, 0, 0],
      instance: [0, 0, 0, 0],
      service: [0, 0, 0, 0],
      txIdLo: [1, 2, 3, 4],
      txIdHi: [0, 0, 0, 0],
      kind: [1, 1, 1, 1],
      httpStatus: [0, 0, 0, 0],
      errorClass: [0, 0, 0, 0],
      source: [0, 1, 1, 1],
      extra: { cpu_time_ms: [5, 5, -1, 5] },
    });
    const sel = { msMin: 0, msMax: 100, tsFrom: 1_000, tsTo: 4_000 };
    expect(countBySource(buffer, sel, [21, 22])).toEqual([
      { appId: 22, count: 3 },
      { appId: 21, count: 1 },
    ]);
    // In the CPU perspective the unmeasured point is not selected.
    expect(countBySource(buffer, sel, [21, 22], 'cpu_time_ms')).toEqual([
      { appId: 22, count: 2 },
      { appId: 21, count: 1 },
    ]);
    const window = { from: 1_700_000_000_000, to: 1_700_000_300_000 };
    const selection = {
      msMin: 5,
      msMax: 50,
      tsFrom: window.from + 1_000,
      tsTo: window.from + 9_000,
    };
    const href = liveAnalysisHref(22, { selection, yField: 'sql_time_ms', window });
    expect(href.startsWith('/apps/22/xlog?')).toBe(true);
    const parsed = parseUrl(XLogQ, href.slice(href.indexOf('?')));
    expect(parsed.issues).toEqual([]);
    expect(parsed.state.time).toEqual({ kind: 'absolute', from: window.from, to: window.to });
    expect(parsed.state.live).toBe(false);
    expect(parsed.state.sel).toEqual(selection);
    expect(parsed.state.y).toBe('sql_time_ms');
  });
});

describe('T-UI-577 LiveXLogPanel', () => {
  let manager: WsManager;

  beforeEach(() => {
    api.requests.length = 0;
    useConnectionStore.setState(INITIAL_CONNECTION_STATE);
    const sockets = fakeSockets();
    manager = new WsManager({ createSocket: sockets.factory, visibility: null });
    setWsManager(manager);
    installCanvasMock();
    mockLayout(900, 300);
  });

  afterEach(() => {
    setWsManager(null);
    vi.restoreAllMocks();
  });

  it('T-UI-577 subscribes once per application with the perspective column and merges the points', async () => {
    const subscribe = vi.spyOn(manager, 'subscribe');
    const i18n = createI18n('en');
    const view = render(
      <I18nextProvider i18n={i18n}>
        <LiveXLogPanel
          appIds={[5, 6, 5]}
          appColors
          yField="sql_time_ms"
          appNames={{ 5: 'orders', 6: '<b>pay</b>' }}
        />
      </I18nextProvider>,
    );
    expect(subscribe.mock.calls.map((call) => [call[0], call[1]])).toEqual([
      ['xlog', { app: 5, kind: 'HTTP', service: [], instance: [], fields: ['sql_time_ms'] }],
      ['xlog', { app: 6, kind: 'HTTP', service: [], instance: [], fields: ['sql_time_ms'] }],
    ]);
    expect(api.requests.map((r) => [r.appId, r.query['fields']])).toEqual([
      [5, ['sql_time_ms']],
      [6, ['sql_time_ms']],
    ]);
    const panel = screen.getByTestId('live-xlog');
    expect(panel).toHaveAttribute('data-apps', '5,6');
    expect(panel).toHaveAttribute('data-state', 'loading');
    const now = Date.now();
    await act(async () => {
      api.requests[0]?.resolve(points(['1', '2'], now - 30_000, { sql_time_ms: [3, 4] }));
      api.requests[1]?.resolve(points(['3'], now - 20_000, { sql_time_ms: [9] }));
      await Promise.resolve();
    });
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    });
    expect(panel).toHaveAttribute('data-point-count', '3');
    // Colours by application: the legend names both, as text.
    const legend = await screen.findByTestId('xlog-legend');
    expect(legend).toHaveTextContent('orders');
    expect(legend).toHaveTextContent('<b>pay</b>');
    expect(legend.querySelector('b')).toBeNull();
    view.unmount();
    // Unmounting ends both subscriptions.
    expect(subscribe).toHaveBeenCalledTimes(2);
  });
});
