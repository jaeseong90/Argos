// SPDX-License-Identifier: Apache-2.0
//
// The dashboard screen in the whole app (router, URL loader, transport, generated client; only the
// HTTP boundary is stubbed and the WebSocket is a fake socket): the request of the URL state and
// the tile basis (one or two requests), tiles with null apart from 0 (T-UI-007), the nine charts
// with markers (alert= emphasised), outage shading and legend on every chart (T-ACC-18 display),
// collected strings as text (T-UI-005), drag → absolute URL with live off and point click → XLog
// (T-UI-002 path, 05 §2.0-5), the `counter` push on tiles and the live timestamp with an invalid
// frame ignored and the shell's subscription shared (docs/14 §5.2, docs/15 §10), and the error and
// empty states.
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { getI18n } from 'react-i18next';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import type { FakeSockets } from '../../../test/fakeWebSocket';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { untrusted } from '../../api/untrusted';
import { findInjectedMarkup, xssFired } from '../../components/testing/xssPayloads';
import enDashboard from '../../locales/en/dashboard.json';
import koDashboard from '../../locales/ko/dashboard.json';
import { DashboardQ, parseUrl, XLogQ } from '../../state/urlState';
import { activeInstance, activeSnapshot, scenario } from '../active/testing/fixtures';

import { PANEL_IDS } from './charts/panels';
import { xlogSelectionUrl } from './panels/XLogPanel';
import {
  dashboardBody,
  dashboardMeta,
  XSS_EVENT_TITLE,
  XSS_POOL,
  type DashboardFixture,
} from './testing/fixtures';

// uPlot reads matchMedia when it is imported and draws on a 2D context: install the jsdom
// stand-ins before the lazily loaded dashboard chunk imports it.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U01' };
export const REQ_BASELINE = { type: 'req', description: 'F-U19' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const MIN = 60_000;
const FROM_ISO = '2026-11-20T03:00:00.000Z';
const TO_ISO = '2026-11-20T03:10:00.000Z';
const FROM = Date.parse(FROM_ISO);
const RANGE_QUERY = `from=${FROM_ISO}&to=${TO_ISO}`;
const FIND = { timeout: 5000 };
const DASHBOARD = 'GET /api/v1/apps/1/dashboard';

let stub: ApiStub;
let sockets: FakeSockets;

/**
 * The dashboard catalogs on the app's i18next instance, whichever way the app loads them (bundled
 * or per screen, ADR-0010 C-209): added before the lazily loaded screen renders.
 */
function addDashboardCatalogs(): void {
  const i18n = getI18n();
  i18n.addResourceBundle('en', 'dashboard', enDashboard, true, true);
  i18n.addResourceBundle('ko', 'dashboard', koDashboard, true, true);
}

/** Answers every dashboard request with the fixture of its baseline parameter. */
function answerDashboard(fixture: Partial<DashboardFixture> = {}, from = FROM): void {
  stub.on(DASHBOARD, (request) => {
    const baseline = request.query.get('baseline');
    const body = dashboardBody({
      from,
      ...fixture,
      baseline: baseline === '1d' || baseline === '7d' ? baseline : null,
    });
    return envelope(body, dashboardMeta(from));
  });
}

async function openDashboard(query: string, language: 'en' | 'ko' = 'en') {
  signedIn(stub);
  const app = renderApp(`/apps/1/dashboard?${query}`, { language });
  addDashboardCatalogs();
  await screen.findByTestId('dashboard-page', {}, FIND);
  return app;
}

async function ready(): Promise<HTMLElement> {
  const page = screen.getByTestId('dashboard-page');
  await waitFor(() => {
    expect(['ready', 'empty']).toContain(page.getAttribute('data-state'));
  }, FIND);
  // uPlot reports `ready` after the first commit; the overlay portals mount then.
  await act(async () => {
    await Promise.resolve();
  });
  return page;
}

function plotOver(chart: HTMLElement): HTMLElement {
  const over = chart.querySelector<HTMLElement>('.u-over');
  if (over === null) {
    throw new Error('uPlot overlay not rendered');
  }
  return over;
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  sockets = resetShellState();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe('dashboard: request and tiles (docs/14 §4.4, 05 §2.3-1)', () => {
  it('T-UI-007 asks once for the URL range and shows the tiles; null is the dash, 0 a value', async () => {
    answerDashboard();
    await openDashboard(RANGE_QUERY);
    const page = await ready();
    const calls = stub.calls(DASHBOARD);
    expect(calls).toHaveLength(1);
    expect(calls[0]?.query.get('from')).toBe(FROM_ISO);
    expect(calls[0]?.query.get('to')).toBe(TO_ISO);
    expect(calls[0]?.query.has('baseline')).toBe(false);
    expect(calls[0]?.query.has('kind')).toBe(false);
    expect(page).toHaveAttribute('data-request-count', '1');
    expect(screen.getByTestId('dashboard-tile-tps')).toHaveAttribute('data-value', '12.5');
    const p99 = screen.getByTestId('dashboard-tile-p99');
    expect(p99).toHaveAttribute('data-value', 'null');
    expect(within(p99).getByTestId('dashboard-tile-p99-stat')).toHaveTextContent('—');
    const errorRate = screen.getByTestId('dashboard-tile-error-rate');
    expect(errorRate).toHaveAttribute('data-value', '0');
    expect(within(errorRate).getByTestId('dashboard-tile-error-rate-stat')).toHaveTextContent('0%');
    expect(screen.getByTestId('dashboard-tile-tps-delta')).toHaveAttribute('data-basis', 'prev');
    expect(screen.getByTestId('dashboard-tile-tps-delta')).toHaveAttribute('data-value', '0.1');
    expect(screen.getByTestId('dashboard-tile-error-rate-delta')).toHaveAttribute(
      'data-value',
      '0.002',
    );
    // C-212 (1): average, p99 and active carry their relative change; p99 has none here.
    expect(screen.getByTestId('dashboard-tile-avg-delta')).toHaveAttribute('data-value', '0.08');
    expect(screen.getByTestId('dashboard-tile-p99-delta')).toHaveAttribute('data-value', 'null');
    expect(screen.getByTestId('dashboard-tile-active-delta')).toHaveAttribute('data-value', '0.4');
    expect(screen.getByTestId('dashboard-tile-active-delta')).toHaveAttribute('data-basis', 'prev');
    expect(within(p99).getByTestId('dashboard-tile-p99-stat')).toHaveTextContent(
      'No comparison data',
    );
    // No active-transaction gauge samples in the range (C-178): the panel says so.
    expect(screen.getByTestId('dashboard-chart-active-note')).toHaveTextContent(
      'No active-transaction samples in this range.',
    );
  });

  it('T-UI-007 tileRef=7d with no baseline asks a second time with baseline=7d for the tiles', async () => {
    answerDashboard();
    const user = userEvent.setup();
    const app = await openDashboard(RANGE_QUERY);
    await ready();
    await user.click(screen.getByTestId('dashboard-tile-ref-7d'));
    await waitFor(() => {
      expect(screen.getByTestId('dashboard-tile-tps-delta')).toHaveAttribute('data-basis', '7d');
    }, FIND);
    expect(parseUrl(DashboardQ, app.router.state.location.search).state.tileRef).toBe('7d');
    expect(screen.getByTestId('dashboard-tile-tps-delta')).toHaveAttribute('data-value', '0.25');
    expect(screen.getByTestId('dashboard-page')).toHaveAttribute('data-request-count', '2');
    const baselines = stub.calls(DASHBOARD).map((call) => call.query.get('baseline'));
    expect(baselines).toEqual([null, '7d']);
    // The charts keep no baseline (only the tiles' request has one).
    expect(
      within(screen.getByTestId('dashboard-chart-response'))
        .getAllByTestId('chart-legend-item')
        .map((item) => item.getAttribute('data-series')),
    ).toEqual(['avg', 'p95', 'p99']);
  });

  it('T-UI-007 baseline=7d with tileRef=7d is one request; with tileRef=prev two', async () => {
    answerDashboard();
    await openDashboard(`${RANGE_QUERY}&baseline=7d&tileRef=7d`);
    await ready();
    expect(stub.calls(DASHBOARD).map((call) => call.query.get('baseline'))).toEqual(['7d']);
    expect(screen.getByTestId('dashboard-tile-tps-delta')).toHaveAttribute('data-basis', '7d');
    const user = userEvent.setup();
    await user.click(screen.getByTestId('dashboard-tile-ref-prev'));
    await waitFor(() => {
      expect(screen.getByTestId('dashboard-tile-tps-delta')).toHaveAttribute('data-basis', 'prev');
    }, FIND);
    expect(stub.calls(DASHBOARD).map((call) => call.query.get('baseline'))).toEqual(['7d', null]);
  });

  it('T-UI-002 the baseline toggle adds the dashed baseline series to the transaction charts', async () => {
    answerDashboard();
    const user = userEvent.setup();
    const app = await openDashboard(RANGE_QUERY);
    await ready();
    await user.click(screen.getByTestId('dashboard-baseline-1d'));
    await waitFor(() => {
      expect(
        within(screen.getByTestId('dashboard-chart-response'))
          .getAllByTestId('chart-legend-item')
          .map((item) => item.getAttribute('data-series')),
      ).toEqual(['avg', 'p95', 'p99', 'avg:baseline', 'p95:baseline', 'p99:baseline']);
    }, FIND);
    expect(parseUrl(DashboardQ, app.router.state.location.search).state.baseline).toBe('1d');
    expect(stub.calls(DASHBOARD).at(-1)?.query.get('baseline')).toBe('1d');
    // The CPU chart has no baseline: process and system CPU only.
    expect(
      within(screen.getByTestId('dashboard-chart-cpu'))
        .getAllByTestId('chart-legend-item')
        .map((item) => item.getAttribute('data-series')),
    ).toEqual(['cpu', 'system_cpu']);
  });

  it('applies f.instance as instance[], f.instance=! as exclude_instance[] (C-212 (1)) and lists filters the dashboard cannot apply', async () => {
    answerDashboard();
    await openDashboard(
      `${RANGE_QUERY}&f.instance=12&f.instance=!13&f.instance=!12&f.service=17&kind=BATCH`,
    );
    await ready();
    const [call] = stub.calls(DASHBOARD);
    expect(call?.query.getAll('instance')).toEqual(['12']);
    expect(call?.query.getAll('exclude_instance')).toEqual(['13']);
    expect(call?.query.get('kind')).toBe('BATCH');
    const unapplied = screen.getByTestId('dashboard-unapplied');
    expect(unapplied).toHaveTextContent('12');
    expect(unapplied).toHaveTextContent('17');
    expect(unapplied).not.toHaveTextContent('13');
  });

  it('applies an exclusion alone without listing it as not applied', async () => {
    answerDashboard();
    await openDashboard(`${RANGE_QUERY}&f.instance=!13`);
    await ready();
    const [call] = stub.calls(DASHBOARD);
    expect(call?.query.getAll('instance')).toEqual([]);
    expect(call?.query.getAll('exclude_instance')).toEqual(['13']);
    expect(screen.queryByTestId('dashboard-unapplied')).toBeNull();
  });
});

describe('dashboard: charts (05 §2.3-2, docs/15 §6.1)', () => {
  it('draws the nine panels with their series and markers; CPU has process and system series', async () => {
    answerDashboard();
    await openDashboard(RANGE_QUERY);
    await ready();
    const counts = PANEL_IDS.map(
      (id) =>
        within(screen.getByTestId(`dashboard-chart-${id}`)).queryAllByTestId('chart-legend-item')
          .length,
    );
    expect(counts).toEqual([1, 3, 1, 1, 3, 2, 1, 2, 2]);
    for (const id of PANEL_IDS) {
      const markers = within(screen.getByTestId(`dashboard-chart-${id}`)).getAllByTestId(
        'chart-marker',
      );
      expect(markers.map((m) => m.getAttribute('data-marker-id'))).toEqual([
        'ev-deploy',
        'ev-alert',
      ]);
    }
    // C-212 (1): the system CPU series replaced the "process CPU only" note.
    expect(screen.queryByTestId('dashboard-chart-cpu-note')).toBeNull();
  });

  it('T-UI-472 the charts open with one section bar: the group name and the event legend, not a loose line', async () => {
    answerDashboard();
    await openDashboard(RANGE_QUERY);
    await ready();
    const legend = screen.getByTestId('dashboard-chart-markers');
    const bar = legend.closest('.dashboard-charts__head');
    expect(bar).not.toBeNull();
    // The bar is the first row of the chart group, before the nine panels.
    const group = screen.getByRole('group', { name: 'Time series' });
    expect(group.firstElementChild).toBe(bar);
    // Its name repeats the group's accessible name for sighted users only.
    const heading = bar?.querySelector('.dashboard-charts__heading');
    expect(heading).toHaveTextContent('Time series');
    expect(heading).toHaveAttribute('aria-hidden', 'true');
  });

  it('T-ACC-18 shades the outage on all nine charts with the "1 collection gap" legend', async () => {
    answerDashboard();
    await openDashboard(RANGE_QUERY);
    await ready();
    for (const id of PANEL_IDS) {
      const chart = screen.getByTestId(`dashboard-chart-${id}`);
      expect(within(chart).getByTestId('chart-outage-legend')).toHaveTextContent(
        '1 collection gap',
      );
      expect(within(chart).getAllByTestId('chart-outage')).toHaveLength(1);
    }
  });

  it('T-ACC-18 no outage: no shading and no legend (a gap is not drawn as 0)', async () => {
    answerDashboard({ withOutage: false });
    await openDashboard(RANGE_QUERY);
    await ready();
    expect(screen.queryAllByTestId('chart-outage')).toHaveLength(0);
    expect(screen.queryAllByTestId('chart-outage-legend')).toHaveLength(0);
  });

  it('emphasises the event of the alert= deep link on every chart (deep link 4)', async () => {
    answerDashboard();
    await openDashboard(`${RANGE_QUERY}&alert=ev-alert`);
    await ready();
    const emphasized = screen
      .getAllByTestId('chart-marker')
      .filter((marker) => marker.getAttribute('data-emphasized') === 'true');
    expect(emphasized).toHaveLength(PANEL_IDS.length);
    expect(emphasized.every((m) => m.getAttribute('data-marker-id') === 'ev-alert')).toBe(true);
  });

  it('adds the alert transitions of the range and emphasises and summarises the alert= one (C-226 (8))', async () => {
    answerDashboard();
    stub.on('GET /api/v1/alerts/events', () =>
      envelope([
        {
          event_id: 'ae-1',
          ts: '2026-11-20T03:09:00.000Z',
          app: { id: 1, name: 'order-api' },
          env: 'prod',
          target: { type: 'app', id: null, name: null },
          rule: { id: 'r-1', name: 'Error rate', metric: 'error_rate', unit: 'ratio' },
          severity: 'critical',
          from_state: 'PENDING',
          state: 'FIRING',
          reason: 'condition',
          value: 0.071,
          threshold: 0.05,
          duration_s: null,
          acked_by: null,
          acked_at: null,
          note: null,
          deliveries: [],
          deeplink: '/apps/1/dashboard?alert=ae-1',
        },
      ]),
    );
    await openDashboard(`${RANGE_QUERY}&alert=ae-1`);
    await ready();
    await waitFor(() => {
      const markers = within(screen.getByTestId(`dashboard-chart-${PANEL_IDS[0]}`)).getAllByTestId(
        'chart-marker',
      );
      expect(markers.map((m) => m.getAttribute('data-marker-id'))).toEqual([
        'ev-deploy',
        'ev-alert',
        'ae-1',
      ]);
    }, FIND);
    const query = stub.calls('GET /api/v1/alerts/events')[0]?.query;
    expect(query?.get('app')).toBe('1');
    expect(query?.get('limit')).toBe('500');
    const emphasized = screen
      .getAllByTestId('chart-marker')
      .filter((marker) => marker.getAttribute('data-emphasized') === 'true');
    expect(emphasized).toHaveLength(PANEL_IDS.length);
    expect(emphasized.every((m) => m.getAttribute('data-marker-id') === 'ae-1')).toBe(true);
    expect(emphasized.every((m) => m.getAttribute('data-marker-type') === 'alert')).toBe(true);
    const banner = screen.getByTestId('alert-banner');
    expect(banner).toHaveAttribute('data-state', 'ready');
    expect(within(banner).getByTestId('alert-banner-value')).toHaveTextContent('7.1% / 5%');
  });

  it('T-UI-005 renders pool names and event titles as text', async () => {
    answerDashboard();
    await openDashboard(RANGE_QUERY);
    await ready();
    const pool = screen.getByTestId('dashboard-chart-pool');
    expect(within(pool).getAllByTestId('chart-legend-item')[1]).toHaveTextContent(XSS_POOL);
    const marker = within(pool).getAllByTestId('chart-marker')[0];
    expect(marker?.getAttribute('aria-label')).toContain(XSS_EVENT_TITLE);
    expect(findInjectedMarkup(screen.getByTestId('dashboard-page'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-002 a drag sets the global absolute range and turns live off', async () => {
    answerDashboard({}, Math.floor(Date.now() / MIN) * MIN - 15 * MIN);
    const app = await openDashboard('live=1');
    await ready();
    expect(screen.getByTestId('dashboard-page')).toHaveAttribute('data-live', 'true');
    const over = plotOver(screen.getByTestId('dashboard-chart-tps'));
    fireEvent.mouseDown(over, { clientX: 50, clientY: 40, button: 0 });
    fireEvent.mouseMove(over, { clientX: 150, clientY: 40, button: 0, buttons: 1, movementX: 100 });
    fireEvent.mouseUp(document, { clientX: 150, clientY: 40, button: 0 });
    await waitFor(() => {
      expect(parseUrl(DashboardQ, app.router.state.location.search).state.live).toBe(false);
    }, FIND);
    const state = parseUrl(DashboardQ, app.router.state.location.search).state;
    expect(state.time.kind).toBe('absolute');
    await waitFor(() => {
      expect(screen.getByTestId('dashboard-page')).toHaveAttribute('data-live', 'false');
    }, FIND);
    if (state.time.kind === 'absolute') {
      const last = stub.calls(DASHBOARD).at(-1);
      expect(last?.query.get('from')).toBe(new Date(state.time.from).toISOString());
      expect(last?.query.get('to')).toBe(new Date(state.time.to).toISOString());
    }
  });

  it('opens the XLog at a chart point ± range/60 (min 1 minute), keeping kind', async () => {
    answerDashboard();
    const user = userEvent.setup();
    const app = await openDashboard(`${RANGE_QUERY}&kind=BATCH`);
    await ready();
    const over = plotOver(screen.getByTestId('dashboard-chart-tps'));
    fireEvent.mouseEnter(over, { clientX: 100, clientY: 40 });
    fireEvent.mouseMove(over, { clientX: 100, clientY: 40, movementX: 1 });
    fireEvent.mouseDown(over, { clientX: 100, clientY: 40, button: 0 });
    fireEvent.mouseUp(document, { clientX: 100, clientY: 40, button: 0 });
    fireEvent.click(over, { clientX: 100, clientY: 40, button: 0 });
    await user.click(await screen.findByTestId('chart-menu-xlog', {}, FIND));
    await waitFor(() => {
      expect(app.router.state.location.pathname).toBe('/apps/1/xlog');
    }, FIND);
    const state = parseUrl(XLogQ, app.router.state.location.search).state;
    expect(state.kind).toBe('BATCH');
    expect(state.live).toBe(false);
    if (state.time.kind !== 'absolute') {
      throw new Error('not absolute');
    }
    // A 10-minute range: range/60 is 10 s, so the window is the 1-minute minimum on each side.
    expect(state.time.to - state.time.from).toBe(2 * MIN);
    expect((state.time.from + state.time.to) / 2 - FROM).toBeGreaterThanOrEqual(0);
  });
});

describe('dashboard: live (docs/14 §5.2 counter, docs/15 §10)', () => {
  it('T-UI-002 applies counter pushes to the tiles, ignores an invalid frame and shares the shell subscription', async () => {
    const lastBucket = Math.floor(Date.now() / MIN) * MIN - MIN;
    answerDashboard({}, lastBucket - 9 * MIN);
    await openDashboard('live=1');
    const page = await ready();
    const socket = sockets.last();
    act(() => {
      socket.serverOpen();
    });
    await waitFor(() => {
      expect(socket.framesOf('subscribe').some((f) => f.topic === 'counter')).toBe(true);
    }, FIND);
    const counter = socket.framesOf('subscribe').filter((f) => f.topic === 'counter');
    // The page and the shell share one server subscription with the shell's parameters.
    expect(counter).toHaveLength(1);
    expect(counter[0]?.params).toEqual({ app: 1 });
    act(() => {
      socket.ackAll();
    });
    const id = counter[0]?.id;
    const t1 = new Date(lastBucket + 20_000).toISOString();
    act(() => {
      socket.serverSend({ op: 'push', id, topic: 'counter', t: t1, data: { tps: 'broken' } });
    });
    expect(page).not.toHaveAttribute('data-live-ts');
    expect(screen.getByTestId('dashboard-tile-tps')).toHaveAttribute('data-value', '12.5');
    act(() => {
      socket.serverSend({
        op: 'push',
        id,
        topic: 'counter',
        t: t1,
        data: { tps: 41.5, avg_ms: 90, p95_ms: 410, p99_ms: 1200, error_rate: 0.012, active: 37 },
      });
    });
    await waitFor(() => {
      expect(page).toHaveAttribute('data-live-ts', t1);
    }, FIND);
    expect(screen.getByTestId('dashboard-tile-tps')).toHaveAttribute('data-value', '41.5');
    expect(screen.getByTestId('dashboard-tile-p99')).toHaveAttribute('data-value', '1200');
    expect(screen.getByTestId('dashboard-tile-active')).toHaveAttribute('data-value', '37');
    // The REST delta basis stays (the push has no basis).
    expect(screen.getByTestId('dashboard-tile-tps-delta')).toHaveAttribute('data-basis', 'prev');
  });

  it('asks the REST API again after a reconnect (WsManager onResync, docs/14 §5.3)', async () => {
    answerDashboard({}, Math.floor(Date.now() / MIN) * MIN - 10 * MIN);
    await openDashboard('live=1');
    await ready();
    const first = sockets.last();
    act(() => {
      first.serverOpen();
    });
    await waitFor(() => {
      expect(first.framesOf('subscribe').some((f) => f.topic === 'counter')).toBe(true);
    }, FIND);
    const before = stub.calls(DASHBOARD).length;
    act(() => {
      first.serverClose(1012);
    });
    // Disconnected: REST polling every 5 s fills in until the socket is back (docs/15 §10).
    expect(screen.getByTestId('dashboard-polling')).toBeInTheDocument();
    // Reconnect after the first backoff step (1 s ± 20 %).
    await waitFor(() => {
      expect(sockets.sockets.length).toBe(2);
    }, FIND);
    act(() => {
      sockets.last().serverOpen();
    });
    await waitFor(() => {
      expect(stub.calls(DASHBOARD).length).toBeGreaterThan(before);
    }, FIND);
  });

  it('subscribes nothing for a past range and applies no push', async () => {
    answerDashboard();
    await openDashboard(RANGE_QUERY);
    const page = await ready();
    expect(page).toHaveAttribute('data-live', 'false');
    expect(sockets.sockets).toHaveLength(0);
  });
});

describe('dashboard: header, key metrics card and second row (docs/15 §9.13, C-264 (2))', () => {
  const INSTANCES = 'GET /api/v1/apps/1/instances';
  const EVENTS = 'GET /api/v1/apps/1/events';
  const XLOG = 'GET /api/v1/apps/1/xlog';
  const ACTIVE = 'GET /api/v1/apps/1/active';

  function instance(id: number, state: string, version: string | null) {
    return { instance_id: id, name: `web-${String(id)}`, state, version, archived_at: null };
  }

  it('T-UI-007 the header names the application and states its status with the reason, instances up, version and last deploy', async () => {
    const deployTs = new Date(Math.floor(Date.now() / MIN) * MIN - 2 * 60 * MIN).toISOString();
    answerDashboard();
    stub.on(INSTANCES, () =>
      envelope([
        instance(12, 'UP', '1.4.2'),
        instance(13, 'DOWN', '1.4.2'),
        instance(14, 'UP', '1.5.0-rc1'),
        { ...instance(15, 'UP', '0.9'), archived_at: '2026-11-01T00:00:00.000Z' },
      ]),
    );
    stub.on(EVENTS, () =>
      envelope([
        {
          event_id: 'ev-cfg',
          ts: new Date(Date.now() - 30 * MIN).toISOString(),
          type: 'config',
          title: null,
          version: null,
          detail: null,
          detail_truncated: false,
          instance_id: null,
          actor: null,
        },
        {
          event_id: 'ev-dep',
          ts: deployTs,
          type: 'deploy',
          title: null,
          version: '1.4.2',
          detail: null,
          detail_truncated: false,
          instance_id: null,
          actor: null,
        },
      ]),
    );
    await openDashboard(RANGE_QUERY);
    await ready();
    const header = screen.getByTestId('dashboard-header');
    const title = within(header).getByRole('heading', { level: 1 });
    expect(title).toHaveTextContent('order-api');
    expect(title).toHaveTextContent('Dashboard');
    // The overview's rule on the application's instance list (audit A-03): web-12 UP, web-13 DOWN,
    // web-14 UP live (web-15 archived) → the worst is DOWN, 2 of 3 up.
    const status = await within(header).findByTestId('dashboard-header-status', {}, FIND);
    expect(status).toHaveAttribute('data-value', 'DOWN');
    expect(status).toHaveTextContent('Down');
    // Said once (round 3): the instances fact, not again as the pill's reason.
    expect(status).not.toHaveTextContent('not up');
    expect(within(header).getByTestId('dashboard-header-instances')).toHaveTextContent(
      'Instances 2/3 up',
    );
    // The running version most instances report, the other running one counted, archived ignored.
    await waitFor(() => {
      expect(within(header).getByTestId('dashboard-header-version')).toHaveTextContent(
        '1.4.2 (+1 other version)',
      );
    }, FIND);
    await waitFor(() => {
      expect(within(header).getByTestId('dashboard-header-deploy')).toHaveAttribute(
        'data-value',
        deployTs,
      );
    }, FIND);
    expect(within(header).getByTestId('dashboard-header-deploy')).toHaveTextContent('Deployed');
    // The last deploy is asked over the last 30 days through the events API.
    const call = stub.calls(EVENTS).at(-1);
    const from = Date.parse(call?.query.get('from') ?? '');
    const to = Date.parse(call?.query.get('to') ?? '');
    expect(to - from).toBe(30 * 24 * 60 * MIN);
    // The page's controls stay in the header.
    expect(within(header).getByTestId('dashboard-tile-ref')).toBeInTheDocument();
    expect(within(header).getByTestId('dashboard-baseline')).toBeInTheDocument();
  });

  it("T-UI-095d the header's state is the overview's: the application's live instances, not the range's", async () => {
    // The dashboard's own instances (fixture: web-01 UP, web-02 DOWN) differ from the live list:
    // the header follows the list like GET /overview does (worst of the live instances).
    answerDashboard();
    stub.on(INSTANCES, () =>
      envelope([
        instance(21, 'UP', '2.0.0'),
        instance(22, 'STALE', '2.0.0'),
        { ...instance(23, 'DOWN', '2.0.0'), archived_at: '2026-11-01T00:00:00.000Z' },
      ]),
    );
    await openDashboard(RANGE_QUERY);
    await ready();
    const header = screen.getByTestId('dashboard-header');
    const status = await within(header).findByTestId('dashboard-header-status', {}, FIND);
    expect(status).toHaveAttribute('data-value', 'STALE');
    expect(status).toHaveTextContent('Suspected down');
    const instances = within(header).getByTestId('dashboard-header-instances');
    expect(instances).toHaveTextContent('Instances 1/2 up');
    // One click to the answer: the fact focuses the first instance tile that is not up.
    expect(instances.tagName).toBe('BUTTON');
    const notUp = (await screen.findAllByTestId('dashboard-instance-tile', {}, FIND)).find(
      (tile) => tile.getAttribute('data-state') === 'DOWN',
    );
    expect(notUp).toBeDefined();
    fireEvent.click(instances);
    expect(document.activeElement).toBe(notUp);
  });

  it('T-UI-095d without the instance list the header falls back to the dashboard instances', async () => {
    answerDashboard();
    stub.on(INSTANCES, () => errorBody(500, 'internal'));
    await openDashboard(RANGE_QUERY);
    await ready();
    const header = screen.getByTestId('dashboard-header');
    const status = await within(header).findByTestId('dashboard-header-status', {}, FIND);
    // Fixture dashboard instances: web-01 UP, web-02 DOWN.
    expect(status).toHaveAttribute('data-value', 'DOWN');
    expect(within(header).getByTestId('dashboard-header-instances')).toHaveTextContent(
      'Instances 1/2 up',
    );
  });

  it('T-UI-007 the six key metrics are the cells of one card; the baseline draws dashed behind the transaction metrics', async () => {
    answerDashboard();
    await openDashboard(`${RANGE_QUERY}&baseline=7d`);
    await ready();
    const card = document.querySelector('.dashboard-kpis');
    expect(card).not.toBeNull();
    const cells = [...(card?.querySelectorAll(':scope > [data-testid^="dashboard-tile-"]') ?? [])];
    expect(cells.map((cell) => cell.getAttribute('data-testid'))).toEqual([
      'dashboard-tile-tps',
      'dashboard-tile-avg',
      'dashboard-tile-p95',
      'dashboard-tile-p99',
      'dashboard-tile-error-rate',
      'dashboard-tile-active',
    ]);
    for (const id of ['tps', 'avg', 'p95', 'p99', 'error-rate']) {
      expect(
        within(screen.getByTestId(`dashboard-tile-${id}`)).getByTestId('dashboard-kpi-baseline'),
      ).toBeInTheDocument();
    }
    // The active count has no baseline series (docs/14 §4.4).
    expect(
      within(screen.getByTestId('dashboard-tile-active')).queryByTestId('dashboard-kpi-baseline'),
    ).not.toBeInTheDocument();
  });

  it('T-UI-002 past range: the XLog panel shows the last five minutes of the range, the active panel subscribes nothing', async () => {
    answerDashboard();
    stub.on(XLOG, () =>
      envelope(
        {
          tx_id: ['733415239876543210', '733415239876543211'],
          ts: [Date.parse(TO_ISO) - 120_000, Date.parse(TO_ISO) - 30_000],
          elapsed_ms: [120, 2400],
          status: [0, 1],
          instance_id: [12, 13],
          service_id: ['17', '17'],
          kind: [1, 1],
          dictionary: { service: { '17': 'GET /orders' }, instance: { '12': 'web-01' } },
        },
        { from: FROM_ISO, to: TO_ISO, shown: 2, total: 2, slow_threshold_ms: 1000 },
      ),
    );
    await openDashboard(RANGE_QUERY);
    await ready();
    const panel = await screen.findByTestId('dashboard-xlog-panel', {}, FIND);
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(panel).toHaveAttribute('data-live', 'false');
    expect(panel).toHaveAttribute('data-point-count', '2');
    const [request] = stub.calls(XLOG);
    expect(request?.query.get('to')).toBe(TO_ISO);
    expect(request?.query.get('from')).toBe(new Date(Date.parse(TO_ISO) - 5 * MIN).toISOString());
    // The header link opens the XLog of that window, live off.
    const open = within(panel).getByTestId('dashboard-xlog-open').getAttribute('href') ?? '';
    const state = parseUrl(XLogQ, open.slice(open.indexOf('?'))).state;
    expect(open.startsWith('/apps/1/xlog?')).toBe(true);
    expect(state.time).toEqual({
      kind: 'absolute',
      from: Date.parse(TO_ISO) - 5 * MIN,
      to: Date.parse(TO_ISO),
    });
    expect(state.live).toBe(false);
    // Running requests exist only now: the active panel says so and asks nothing.
    expect(screen.getByTestId('dashboard-active-panel')).toHaveAttribute('data-state', 'past');
    expect(stub.calls(ACTIVE)).toHaveLength(0);
    expect(sockets.sockets).toHaveLength(0);
  });

  it('live: both panels subscribe on the shared socket; the active panel draws the bars and the 4 longest requests of the kind', async () => {
    answerDashboard({}, Math.floor(Date.now() / MIN) * MIN - 10 * MIN);
    stub.on(ACTIVE, () => envelope(scenario(), { generated_at: new Date().toISOString() }));
    await openDashboard('live=1');
    await ready();
    const socket = sockets.last();
    act(() => {
      socket.serverOpen();
    });
    await waitFor(() => {
      const topics = socket.framesOf('subscribe').map((frame) => frame.topic);
      expect(topics).toContain('xlog');
      expect(topics).toContain('active');
    }, FIND);
    const subscriptions = socket.framesOf('subscribe');
    expect(subscriptions.find((frame) => frame.topic === 'active')?.params).toEqual({
      app: 1,
      kind: 'ALL',
    });
    expect(subscriptions.find((frame) => frame.topic === 'xlog')?.params).toMatchObject({
      app: 1,
      kind: 'HTTP',
    });
    const panel = screen.getByTestId('dashboard-active-panel');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(panel).toHaveAttribute('data-live', 'true');
    expect(within(panel).getByTestId('dashboard-active-total')).toHaveTextContent('6');
    expect(within(panel).getByTestId('dashboard-active-bar-1')).toHaveAttribute(
      'data-buckets',
      '1,1,1,1',
    );
    expect(within(panel).getByTestId('dashboard-active-bar-1').getAttribute('href')).toMatch(
      /^\/apps\/1\/active\?.*f\.instance=1/,
    );
    // HTTP kind (the dashboard's): the BATCH request is not listed; longest first.
    const rows = within(panel).getAllByTestId('dashboard-active-row');
    expect(rows.map((row) => row.getAttribute('data-elapsed'))).toEqual([
      '12500',
      '9000',
      '5000',
      '2000',
    ]);
    expect(rows[0]).toHaveTextContent('/api/orders');
    expect(rows[0]).toHaveTextContent('Running SQL');
    expect(rows[0]).toHaveAttribute('data-state', 'SQL');
  });

  it('quiet application (ADR-0010 C-271): draws a bar per instance with zeros and the DOWN state, says that empty is normal and shows the busiest minute', async () => {
    answerDashboard({ active: true }, Math.floor(Date.now() / MIN) * MIN - 10 * MIN);
    // The snapshot lists instance 12 (nothing running); instance 13 (DOWN) has no live session.
    stub.on(ACTIVE, () =>
      envelope(activeSnapshot([activeInstance(12, 'web-01')], []), {
        generated_at: new Date().toISOString(),
      }),
    );
    await openDashboard('live=1');
    await ready();
    const panel = screen.getByTestId('dashboard-active-panel');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(within(panel).getByTestId('dashboard-active-bar-12')).toHaveAttribute('data-count', '0');
    const down = within(panel).getByTestId('dashboard-active-bar-13');
    expect(down).toHaveAttribute('data-count', '0');
    expect(down).toHaveAttribute('data-state', 'DOWN');
    expect(within(down).getByTestId('dashboard-active-bar-status-13')).toHaveTextContent('Down');
    expect(within(panel).getByTestId('dashboard-active-empty')).toHaveTextContent(
      'Nothing is running right now. That is normal when requests finish quickly.',
    );
    // series.active of the fixture rises 0, 1, 2, …: the busiest minute is its last bucket.
    expect(within(panel).getByTestId('dashboard-active-peak')).toHaveTextContent(
      /^Busiest minute in this range: \d+ running on average\.$/,
    );
  });
});

describe('dashboard: XLog panel links (docs/15 §9.13)', () => {
  it('T-UI-002 a drag opens the XLog of the window with the selection, live off, kind, env and filters kept', () => {
    const url = xlogSelectionUrl(
      1,
      { from: FROM + 0.4, to: FROM + 5 * MIN + 0.6 },
      { msMin: 100, msMax: 2000, tsFrom: FROM + MIN, tsTo: FROM + 2 * MIN },
      {
        kind: 'BATCH',
        env: 'prod',
        filters: [{ field: 'instance', op: 'eq', value: untrusted('12') }],
      },
    );
    expect(url.startsWith('/apps/1/xlog?')).toBe(true);
    const { state } = parseUrl(XLogQ, url.slice(url.indexOf('?')));
    expect(state.time).toEqual({ kind: 'absolute', from: FROM, to: FROM + 5 * MIN + 1 });
    expect(state.live).toBe(false);
    expect(state.sel).toEqual({
      msMin: 100,
      msMax: 2000,
      tsFrom: FROM + MIN,
      tsTo: FROM + 2 * MIN,
    });
    expect(state.kind).toBe('BATCH');
    expect(state.env).toBe('prod');
    expect(state.filters).toEqual([{ field: 'instance', op: 'eq', value: '12' }]);
  });
});

describe('dashboard: states (docs/15 §7, 05 §2.0-8)', () => {
  it('shows the error with its request id and retries', async () => {
    let fail = true;
    stub.on(DASHBOARD, () =>
      fail
        ? errorBody(500, 'internal', { requestId: 'req-500' })
        : envelope(dashboardBody({ from: FROM }), dashboardMeta(FROM)),
    );
    await openDashboard(RANGE_QUERY);
    const error = await screen.findByTestId('dashboard-error', {}, FIND);
    expect(screen.getByTestId('dashboard-page')).toHaveAttribute('data-state', 'error');
    expect(error).toHaveTextContent('req-500');
    fail = false;
    await userEvent.setup().click(within(error).getByRole('button', { name: /retry/i }));
    await ready();
    expect(screen.getByTestId('dashboard-page')).toHaveAttribute('data-state', 'ready');
  });

  it('T-UI-007 empty range: the next action and the excluded requests, the charts stay', async () => {
    answerDashboard({ count: 0 });
    await openDashboard(RANGE_QUERY);
    const page = await ready();
    expect(page).toHaveAttribute('data-state', 'empty');
    expect(screen.getByTestId('dashboard-empty')).toHaveTextContent('Widen the range');
    expect(screen.getByTestId('dashboard-empty-excluded')).toHaveTextContent(
      '1,204 requests excluded in this range',
    );
    expect(screen.getByTestId('dashboard-tile-tps')).toHaveAttribute('data-value', 'null');
    expect(screen.getByTestId('dashboard-chart-heap-gc')).toBeInTheDocument();
    // Viewers cannot open the instance administration: the note stays text (C-211 (2)).
    expect(screen.queryByTestId('dashboard-empty-excluded-link')).toBeNull();
  });

  it('C-211 (2) the "N excluded" note links operators to the collection ranking with the same range', async () => {
    answerDashboard({ count: 0 });
    signedIn(stub, { roles: ['operator'] });
    const app = renderApp(`/apps/1/dashboard?${RANGE_QUERY}&env=prod`);
    addDashboardCatalogs();
    await screen.findByTestId('dashboard-page', {}, FIND);
    await ready();
    const link = await screen.findByTestId('dashboard-empty-excluded-link', {}, FIND);
    expect(link).toHaveTextContent('1,204 requests excluded in this range');
    const href = new URL(link.getAttribute('href') ?? '', 'http://localhost');
    expect(href.pathname).toBe('/admin/instances');
    expect(href.searchParams.get('tab')).toBe('collection');
    expect(href.searchParams.get('app')).toBe('1');
    expect(href.searchParams.get('from')).toBe(FROM_ISO);
    expect(href.searchParams.get('to')).toBe(TO_ISO);
    expect(href.searchParams.get('env')).toBe('prod');
    expect(app.url()).toContain('/apps/1/dashboard');
  });

  it('T-UI-006 renders in Korean from the dashboard catalog', async () => {
    answerDashboard();
    await openDashboard(RANGE_QUERY, 'ko');
    await ready();
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('대시보드');
    expect(screen.getByTestId('dashboard-tile-error-rate')).toHaveTextContent('에러율');
    expect(screen.getByTestId('dashboard-chart-active-note')).toHaveTextContent(
      '액티브 트랜잭션 표본이 없습니다',
    );
  });
});
