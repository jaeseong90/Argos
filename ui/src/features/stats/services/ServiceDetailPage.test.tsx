// SPDX-License-Identifier: Apache-2.0
//
// The service detail in the whole app (05 §2.5-2, WO-36): the request of the URL range and kind,
// the trend with the range's event markers (deploy markers, T-ACPT-04) and outage shading, the
// per-version p95 table equal to `by_version`, the instance distribution with the raw window, the
// cross-view tabs as URL state with rows linking to the SQL, external and error group details,
// related transactions in the XLog with `f.service` (and per version `f.version`), a chart point
// opening the XLog with the filter, collected names as text (T-UI-005) and the error state.
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import type { TransactionSearchRow } from '../../../api/transactionSearch';
import { untrusted } from '../../../api/untrusted';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import { parseUrl, ServiceDetailQ, StatsListQ, XLogQ } from '../../../state/urlState';
import { instanceBody } from '../../instances/testing/fixtures';
import { transactionHref } from '../common/links';
import {
  breakdown,
  deployEvent,
  FROM,
  FROM_ISO,
  RANGE_QUERY,
  serviceDetail,
  serviceRow,
  sqlRow,
  TO,
  TO_ISO,
} from '../testing/fixtures';

// uPlot reads matchMedia when it is imported: install the jsdom stand-ins first.
await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U05' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const DETAIL = 'GET /api/v1/apps/1/services/11';
const EVENTS = 'GET /api/v1/apps/1/events';
const SERVICES = 'GET /api/v1/apps/1/services/stats';
const SQL_LIST = 'GET /api/v1/apps/1/sql/stats';
const XLOG = 'GET /api/v1/apps/1/xlog';
const SEARCH = 'POST /api/v1/apps/1/transactions/search';
const INSTANCES = 'GET /api/v1/apps/1/instances';

let stub: ApiStub;

function answer(detail = serviceDetail()): void {
  stub.on(DETAIL, () =>
    envelope(detail, {
      source: '1m',
      outages: [{ from: FROM_ISO, to: '2026-11-20T03:05:00.000Z', reason: 'session_lost' }],
    }),
  );
  stub.on(EVENTS, () =>
    envelope([
      deployEvent('ev-1', '2026-11-20T03:20:00.000Z', '1.5.0'),
      deployEvent('ev-2', '2026-11-20T03:40:00.000Z', '1.5.1'),
    ]),
  );
}

async function open(query: string) {
  signedIn(stub);
  const app = renderApp(`/apps/1/stats/services/11?${query}`);
  const page = await screen.findByTestId('stats-service-detail', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return app;
}

function tableOf(id: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(`[data-table-id="${id}"]`);
  if (element === null) {
    throw new Error(`table ${id} not rendered`);
  }
  return element;
}

function rowKeys(id: string): (string | null)[] {
  return within(tableOf(id))
    .getAllByTestId('data-table-row')
    .map((row) => row.getAttribute('data-row-key'));
}

function search(href: string | null): string {
  return (href ?? '').split('?')[1] ?? '';
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe('service detail (05 §2.5-2)', () => {
  it('asks for the URL range and kind and shows the service, source and raw window', async () => {
    answer();
    await open(`${RANGE_QUERY}&kind=BATCH`);
    expect(stub.calls(DETAIL)).toHaveLength(1);
    expect(Object.fromEntries(stub.calls(DETAIL)[0]?.query.entries() ?? [])).toEqual({
      from: FROM_ISO,
      to: TO_ISO,
      kind: 'BATCH',
    });
    expect(Object.fromEntries(stub.calls(EVENTS)[0]?.query.entries() ?? [])).toEqual({
      from: FROM_ISO,
      to: TO_ISO,
    });
    expect(screen.getByTestId('stats-service-name')).toHaveTextContent('GET /api/orders/{id}');
    expect(screen.getByTestId('stats-source')).toHaveAttribute('data-source', '1m');
    expect(screen.getByTestId('stats-raw-window')).toHaveAttribute('data-from', FROM_ISO);
    const page = screen.getByTestId('stats-service-detail');
    expect(page).toHaveAttribute('data-range-from', String(FROM));
    expect(page).toHaveAttribute('data-range-to', String(TO));
  });

  it('draws the deploy markers and the outage on the trend and compares p95 per version', async () => {
    answer();
    await open(RANGE_QUERY);
    const trend = screen.getByTestId('stats-trend');
    const markers = within(trend).getAllByTestId('chart-marker');
    expect(markers.map((marker) => marker.getAttribute('data-marker-type'))).toEqual([
      'deploy',
      'deploy',
    ]);
    expect(within(trend).getAllByTestId('chart-outage')).toHaveLength(1);
    expect(
      within(screen.getByTestId('stats-trend-latency'))
        .getAllByTestId('chart-legend-item')
        .map((item) => item.getAttribute('data-series')),
    ).toEqual(['avg_ms', 'p95_ms', 'p99_ms']);
    expect(rowKeys('stats-by-version')).toEqual(['41', '42']);
    const p95 = (key: string) =>
      tableOf('stats-by-version')
        .querySelector(`[data-row-key="${key}"] [data-column="p95_ms"] [data-testid="stats-value"]`)
        ?.getAttribute('data-value');
    expect(p95('41')).toBe('520');
    expect(p95('42')).toBe('310');
    expect(screen.queryByTestId('estimated-badge')).toBeNull();
    // A version opens the XLog of this service and version.
    const link = within(tableOf('stats-by-version')).getAllByRole('link')[1] as HTMLElement;
    expect(parseUrl(XLogQ, search(link.getAttribute('href'))).state.filters).toEqual([
      { field: 'service', op: 'eq', value: '11' },
      { field: 'version', op: 'eq', value: '42' },
    ]);
  });

  it('T-UI-007 shows the instance distribution with null p95 as the dash', async () => {
    answer(
      serviceDetail({
        by_instance: [breakdown('7', 'web-1'), breakdown('8', null, { p95_ms: null })],
      }),
    );
    stub.on(INSTANCES, () =>
      envelope([instanceBody({ instance_id: 8, name: untrusted('web-2-from-list') })]),
    );
    await open(`${RANGE_QUERY}&tab=instances`);
    await waitFor(() => {
      expect(rowKeys('stats-by-instance')).toEqual(['7', '8']);
    }, FIND);
    const missing = tableOf('stats-by-instance').querySelector(
      '[data-row-key="8"] [data-column="p95_ms"] [data-testid="stats-value"]',
    );
    expect(missing).toHaveAttribute('data-missing', 'true');
    expect(missing).toHaveTextContent('—');
    // A server row without a name takes the instance list's name; each opens the instance.
    await waitFor(() => {
      expect(tableOf('stats-by-instance')).toHaveTextContent('web-2-from-list');
    }, FIND);
    expect(
      within(tableOf('stats-by-instance'))
        .getAllByRole('link')
        .map((link) => link.getAttribute('href')?.split('?')[0]),
    ).toEqual(['/apps/1/instances/7', '/apps/1/instances/8']);
  });

  it('switches the cross view by URL tab and links each row to its detail with the range', async () => {
    answer();
    const user = userEvent.setup();
    const app = await open(RANGE_QUERY);
    expect(screen.getByTestId('stats-cross-tab-sql')).toHaveAttribute('aria-selected', 'true');
    const sqlLink = within(tableOf('stats-top-sql')).getByRole('link');
    expect(sqlLink.getAttribute('href')).toBe(`/apps/1/stats/sql/21?from=${FROM_ISO}&to=${TO_ISO}`);
    await user.click(screen.getByTestId('stats-cross-tab-external'));
    await waitFor(() => {
      expect(parseUrl(ServiceDetailQ, app.router.state.location.search).state.tab).toBe('external');
      expect(document.querySelector('[data-table-id="stats-top-external"]')).not.toBeNull();
    }, FIND);
    expect(screen.getByTestId('stats-cross-tab-external')).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByTestId('stats-cross-tab-sql')).toHaveAttribute('aria-selected', 'false');
    expect(within(tableOf('stats-top-external')).getByRole('link').getAttribute('href')).toBe(
      `/apps/1/stats/external/51?from=${FROM_ISO}&to=${TO_ISO}`,
    );
    await user.click(screen.getByTestId('stats-cross-tab-errors'));
    await waitFor(() => {
      expect(document.querySelector('[data-table-id="stats-top-errors"]')).not.toBeNull();
    }, FIND);
    expect(within(tableOf('stats-top-errors')).getByRole('link').getAttribute('href')).toBe(
      `/apps/1/stats/errors/61?from=${FROM_ISO}&to=${TO_ISO}`,
    );
    // The share of an error group is null: the dash, not 0 %.
    expect(
      tableOf('stats-top-errors').querySelector(
        '[data-column="share"] [data-testid="stats-value"]',
      ),
    ).toHaveAttribute('data-missing', 'true');
  });

  it('opens the related transactions in the XLog with f.service and the range', async () => {
    answer();
    const user = userEvent.setup();
    const app = await open(`${RANGE_QUERY}&kind=ALL`);
    const link = screen.getByTestId('stats-open-xlog');
    const state = parseUrl(XLogQ, search(link.getAttribute('href'))).state;
    expect(state.filters).toEqual([{ field: 'service', op: 'eq', value: '11' }]);
    expect(state.time).toEqual({ kind: 'absolute', from: FROM, to: TO });
    expect(state.kind).toBe('ALL');
    await user.click(link);
    await waitFor(() => {
      expect(app.router.state.location.pathname).toBe('/apps/1/xlog');
    }, FIND);
    expect(parseUrl(XLogQ, app.router.state.location.search).state.filters).toEqual([
      { field: 'service', op: 'eq', value: '11' },
    ]);
  });

  it('opens the XLog at a trend point with the service filter (05 §2.0-5)', async () => {
    answer();
    const user = userEvent.setup();
    const app = await open(RANGE_QUERY);
    const over = screen.getByTestId('stats-trend').querySelector<HTMLElement>('.u-over');
    if (over === null) {
      throw new Error('uPlot overlay not rendered');
    }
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
    expect(state.live).toBe(false);
    expect(state.time.kind).toBe('absolute');
    expect(state.filters).toEqual([{ field: 'service', op: 'eq', value: '11' }]);
  });

  it('T-UI-005 renders collected names of the detail as text', async () => {
    answer(
      serviceDetail({
        service: untrusted(XSS_PAYLOADS[0] ?? ''),
        by_version: XSS_PAYLOADS.map((payload, index) => breakdown(String(100 + index), payload)),
        top_sql: XSS_PAYLOADS.map((payload, index) => breakdown(String(300 + index), payload)),
        top_external: XSS_PAYLOADS.map((payload, index) => breakdown(String(500 + index), payload)),
      }),
    );
    await open(RANGE_QUERY);
    // The dependencies list five, the rest behind "Show all".
    const more = screen.queryByTestId('service-hub-deps-more');
    if (more !== null) {
      fireEvent.click(more);
    }
    // Collected strings as SafeText text nodes (never a title attribute, ADR-0010 C-283 (3)).
    const texts = (root: Element, payload: string) =>
      [...root.querySelectorAll('.safe-text')].filter((el) => el.textContent === payload);
    for (const payload of XSS_PAYLOADS) {
      expect(texts(tableOf('stats-by-version'), payload).length).toBeGreaterThan(0);
      expect(texts(tableOf('stats-top-sql'), payload).length).toBeGreaterThan(0);
      expect(texts(screen.getByTestId('service-hub-deps'), payload)).toHaveLength(1);
    }
    // The trail repeats the service name as text.
    expect(
      texts(screen.getByTestId('service-hub-trail'), XSS_PAYLOADS[0] ?? '').length,
    ).toBeGreaterThan(0);
    expect(findInjectedMarkup(screen.getByTestId('stats-service-detail'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('shows the error state of an unknown service and the empty state of an idle range', async () => {
    stub.on(DETAIL, () => errorBody(404, 'not_found', { requestId: 'req-404' }));
    stub.on(EVENTS, () => envelope([]));
    signedIn(stub);
    renderApp(`/apps/1/stats/services/11?${RANGE_QUERY}`);
    const error = await screen.findByTestId('stats-service-detail-error', {}, FIND);
    expect(within(error).getByTestId('error-state-request-id')).toHaveTextContent('req-404');
  });

  it('shows the empty state with the next action when the service has no calls in the range', async () => {
    const empty = serviceDetail();
    answer({ ...empty, series: { ...empty.series, count: empty.series.count.map(() => 0) } });
    signedIn(stub);
    renderApp(`/apps/1/stats/services/11?${RANGE_QUERY}`);
    const state = await screen.findByTestId('stats-service-detail-empty', {}, FIND);
    expect(state).toHaveTextContent('no calls in the selected range');
    expect(within(state).getByTestId('empty-state-widen')).toBeInTheDocument();
  });

  it('refuses a route key that is not a decimal key without asking the server', async () => {
    stub.on(EVENTS, () => envelope([]));
    signedIn(stub);
    renderApp(`/apps/1/stats/services/abc?${RANGE_QUERY}`);
    const state = await screen.findByTestId('stats-service-detail-empty', {}, FIND);
    expect(state).toHaveTextContent('does not name a valid item');
    expect(
      stub.requests.some((request) => request.path.startsWith('/api/v1/apps/1/services/')),
    ).toBe(false);
  });
});

/** XLog points of the service: 16 normal, 2 slow (1.5 s) and 2 failed (2.5 s). */
function points() {
  const elapsed = [
    ...Array.from({ length: 10 }, () => 100),
    ...Array.from({ length: 6 }, () => 300),
    1500,
    1500,
    2500,
    2500,
  ];
  const status = elapsed.map((ms) => (ms === 1500 ? 1 : ms === 2500 ? 2 : 0));
  return {
    dictionary: { service: { '11': 'GET /api/orders/{id}' }, instance: { '7': 'web-1' } },
    elapsed_ms: elapsed,
    status,
    instance_id: elapsed.map(() => 7),
    kind: elapsed.map(() => 0),
    service_id: elapsed.map(() => '11'),
    ts: elapsed.map((_, i) => FROM + i * 1000),
    tx_id: elapsed.map((_, i) => String(1000 + i)),
  };
}

function searchRow(txId: string, elapsed: number, overrides: Partial<TransactionSearchRow> = {}) {
  return {
    tx_id: txId,
    ts: '2026-11-20T03:30:00.000Z',
    elapsed_ms: elapsed,
    error: false,
    error_class: null,
    error_class_id: null,
    ext_count: 1,
    ext_time_ms: Math.round(elapsed / 4),
    has_profile: true,
    http_status: 200,
    instance: untrusted('web-1'),
    instance_id: 7,
    kind: 'HTTP',
    service: untrusted('GET /api/orders/{id}'),
    service_id: '11',
    sql_count: 3,
    sql_time_ms: Math.round(elapsed / 2),
    user_id: null,
    user_id_mode: null,
    version: null,
    version_id: null,
    ...overrides,
  };
}

/** The hub's side requests answered: the services row, the SQL list and the XLog points. */
function hubAnswers(xlogMeta: Record<string, unknown> = {}): void {
  stub.on(SERVICES, () => envelope([serviceRow({ service_id: '12' }), serviceRow()]));
  stub.on(SQL_LIST, () => envelope([sqlRow()]));
  stub.on(XLOG, () =>
    envelope(points(), { shown: 20, total: 20, slow_threshold_ms: 1000, ...xlogMeta }),
  );
}

function dataValue(testId: string, root: HTMLElement = document.body): number {
  return Number(within(root).getByTestId(testId).getAttribute('data-value'));
}

async function histogramShown(): Promise<HTMLElement> {
  return screen.findByTestId('service-hub-histogram', {}, FIND);
}

describe('T-UI-051 service hub (docs/15 §9.13, ADR-0010 C-265 (1))', () => {
  it('T-UI-051 asks the services row (Top 500), the SQL list and the XLog points of the raw window, no search yet', async () => {
    answer();
    hubAnswers();
    await open(RANGE_QUERY);
    await histogramShown();
    const services = Object.fromEntries(stub.calls(SERVICES)[0]?.query.entries() ?? []);
    expect(services).toMatchObject({
      from: FROM_ISO,
      to: TO_ISO,
      limit: '500',
      compare_prev: 'true',
    });
    expect(services.split_version).toBeUndefined();
    await waitFor(() => {
      expect(stub.calls(SQL_LIST)).toHaveLength(1);
    }, FIND);
    expect(Object.fromEntries(stub.calls(SQL_LIST)[0]?.query.entries() ?? [])).toMatchObject({
      from: FROM_ISO,
      to: TO_ISO,
      limit: '500',
    });
    const xlog = stub.calls(XLOG)[0]?.query;
    expect(xlog?.getAll('service')).toEqual(['11']);
    expect(xlog?.get('limit')).toBe('100000');
    expect(xlog?.get('from')).toBe(FROM_ISO);
    expect(xlog?.get('to')).toBe(TO_ISO);
    expect(stub.calls(SEARCH)).toHaveLength(0);
  });

  it('T-UI-051 shows the trail, the pills and the primary explore button with the service and ≥ 1 s', async () => {
    answer();
    hubAnswers();
    await open(RANGE_QUERY);
    const trail = screen.getByTestId('service-hub-trail');
    await waitFor(() => {
      expect(within(trail).getByTestId('service-hub-trail-app')).toHaveTextContent('order-api');
    }, FIND);
    expect(within(trail).getByTestId('service-hub-trail-app').getAttribute('href')).toBe(
      `/apps/1/dashboard?from=${FROM_ISO}&to=${TO_ISO}`,
    );
    expect(within(trail).getByTestId('service-hub-trail-list').getAttribute('href')).toBe(
      `/apps/1/stats/services?from=${FROM_ISO}&to=${TO_ISO}`,
    );
    const rate = await screen.findByTestId('service-hub-pill-error-rate', {}, FIND);
    await waitFor(() => {
      expect(rate).toHaveAttribute('data-value', '0.01');
    }, FIND);
    expect(rate).toHaveAttribute('data-tone', 'warn');
    expect(rate).toHaveTextContent('Error rate 1.00%');
    const apdex = screen.getByTestId('service-hub-pill-apdex');
    expect(apdex).toHaveAttribute('data-tone', 'neutral');
    expect(apdex).toHaveTextContent('Apdex 0.93');
    const version = screen.getByTestId('service-hub-pill-version');
    expect(version).toHaveTextContent('1.5.1');
    expect(version).toHaveAttribute('data-value', String(Date.parse('2026-11-20T03:40:00.000Z')));
    const explore = screen.getByTestId('service-hub-explore');
    const href = explore.getAttribute('href') ?? '';
    expect(href.split('?')[0]).toBe('/apps/1/explore');
    const state = parseUrl(XLogQ, search(href)).state;
    expect(state.filters).toEqual([
      { field: 'service', op: 'eq', value: '11' },
      { field: 'elapsed_ms', op: 'gte', value: '1000' },
    ]);
    expect(state.time).toEqual({ kind: 'absolute', from: FROM, to: TO });
  });

  it('T-UI-051 shows the four key signals with their changes and the deploys as dashed lines', async () => {
    answer();
    hubAnswers();
    await open(RANGE_QUERY);
    await waitFor(() => {
      expect(screen.getByTestId('service-hub-p95')).toHaveAttribute('data-value', '450');
    }, FIND);
    // Series count 100 + 101 + 103 + 104 + 105 (one bucket null) over one hour.
    expect(screen.getByTestId('service-hub-count')).toHaveAttribute('data-value', '513');
    expect(dataValue('service-hub-rate')).toBeCloseTo(513 / 3600);
    expect(dataValue('service-hub-error-rate')).toBe(0.01);
    expect(dataValue('service-hub-p50')).toBe(80);
    expect(dataValue('service-hub-p99')).toBe(900);
    // The fourth card is Apdex (the composition reads in "Where the time went").
    expect(dataValue('service-hub-apdex')).toBe(0.93);
    expect(screen.getByTestId('service-hub-apdex-rating')).toHaveTextContent('Good');
    const requests = screen.getByTestId('service-hub-signal-requests');
    expect(within(requests).getByTestId('stats-delta-count')).toHaveAttribute('data-value', '0.12');
    expect(
      within(screen.getByTestId('service-hub-signal-errors')).getByTestId('stats-delta-error_rate'),
    ).toHaveAttribute('data-value', '0.004');
    expect(
      within(screen.getByTestId('service-hub-signal-latency')).getByTestId('stats-delta-p95_ms'),
    ).toHaveAttribute('data-value', '-0.05');
    for (const spark of ['requests', 'errors', 'latency']) {
      const svg = screen.getByTestId(`service-hub-spark-${spark}`);
      expect(within(svg).getAllByTestId('service-hub-spark-deploy')).toHaveLength(2);
    }
    expect(requests).toHaveTextContent('Dashed lines: 2 deploys');
  });

  it('T-UI-051 splits the average request into SQL, external and rest and compares the newest version', async () => {
    answer();
    hubAnswers();
    await open(RANGE_QUERY);
    await waitFor(() => {
      expect(screen.queryByTestId('service-hub-time-bar')).not.toBeNull();
    }, FIND);
    const part = (key: string, selector: string): number =>
      Number(
        screen
          .getByTestId(`service-hub-time-${key}`)
          .querySelector(selector)
          ?.getAttribute('data-value'),
      );
    expect(part('sql', '.hub-breakdown__ms')).toBeCloseTo(48);
    expect(part('sql', '.hub-breakdown__share')).toBeCloseTo(0.4);
    expect(part('ext', '.hub-breakdown__ms')).toBeCloseTo(12);
    expect(part('rest', '.hub-breakdown__share')).toBeCloseTo(0.5);
    expect(screen.getByTestId('service-hub-time-avg')).toHaveAttribute('data-value', '120');
    // 1.4.0 ran before the range, 1.5.0 was deployed at 03:20: the newest is compared with it.
    const newest = tableOf('stats-by-version').querySelector('[data-row-key="42"]');
    expect(newest).toHaveAttribute('data-newest', 'true');
    expect(
      Number(
        newest?.querySelector('[data-testid="stats-delta-p95_ms"]')?.getAttribute('data-value'),
      ),
    ).toBeCloseTo(310 / 520 - 1);
    expect(
      Number(
        newest?.querySelector('[data-testid="stats-delta-error_rate"]')?.getAttribute('data-value'),
      ),
    ).toBeCloseTo(1 / 800 - 1 / 400);
    // A version without a deploy in the 30 days looked up says before which date it ran (the
    // lookback start), not a relative time capped at 30 days (round 4 review).
    expect(
      tableOf('stats-by-version').querySelector('[data-row-key="41"] [data-column="deployed"]'),
    ).toHaveTextContent(/^Before [A-Z][a-z]{2} \d{1,2}$/);
  });

  it('shows the deploy time of a version deployed before the range (30 days of deploys)', async () => {
    answer();
    hubAnswers();
    stub.on(EVENTS, (request) =>
      envelope(
        request.query.get('from') === FROM_ISO
          ? [deployEvent('ev-1', '2026-11-20T03:20:00.000Z', '1.5.0')]
          : [
              deployEvent('ev-1', '2026-11-20T03:20:00.000Z', '1.5.0'),
              deployEvent('ev-0', '2026-11-18T09:15:00.000Z', '1.4.0'),
            ],
      ),
    );
    await open(RANGE_QUERY);
    const lookback = stub
      .calls(EVENTS)
      .map((call) => call.query.get('from'))
      .filter((from) => from !== FROM_ISO);
    expect(lookback).toContain(new Date(TO - 30 * 86_400_000).toISOString());
    await waitFor(() => {
      expect(
        tableOf('stats-by-version').querySelector('[data-row-key="41"] [data-column="deployed"]'),
      ).toHaveTextContent('2026-11-18');
    }, FIND);
  });

  it('T-UI-051 draws the latency histogram of the XLog points with p50, p95 and the ≥ 1 s link', async () => {
    answer();
    hubAnswers();
    await open(RANGE_QUERY);
    const histogram = await histogramShown();
    const bins = within(histogram).getAllByTestId('service-hub-histogram-bin');
    expect(bins).toHaveLength(25);
    expect(bins.reduce((sum, bin) => sum + Number(bin.getAttribute('data-count')), 0)).toBe(20);
    expect(bins.reduce((sum, bin) => sum + Number(bin.getAttribute('data-errors')), 0)).toBe(2);
    // The points cover the whole range: the lines are the header's p50 / p95 (the services row),
    // so the histogram and the header never disagree; the legend says where they come from.
    expect(histogram).toHaveAttribute('data-percentiles', 'server');
    expect(histogram).toHaveAttribute('data-scale', 'log');
    expect(screen.getByTestId('service-hub-histogram-p50')).toHaveAttribute('data-value', '80');
    expect(screen.getByTestId('service-hub-histogram-p95')).toHaveAttribute('data-value', '450');
    expect(screen.getByTestId('service-hub-histogram-source')).toHaveTextContent(
      'p50 and p95 of the service',
    );
    expect(screen.getByTestId('service-hub-slow-count')).toHaveAttribute('data-value', '4');
    const link = screen.getByTestId('service-hub-slow-link');
    expect(link).toHaveTextContent('1s or slower: 4');
    const state = parseUrl(XLogQ, search(link.getAttribute('href'))).state;
    expect(state.filters).toContainEqual({ field: 'elapsed_ms', op: 'gte', value: '1000' });
    expect(screen.queryByTestId('service-hub-histogram-sampled')).toBeNull();
    // The hidden table names every bin for assistive technology.
    expect(
      within(screen.getByTestId('service-hub-histogram-table')).getAllByRole('row'),
    ).toHaveLength(26);
  });

  it('C-271 heads the hub with one line: p95 and its change, errors and the biggest cost', async () => {
    answer();
    hubAnswers();
    await open(RANGE_QUERY);
    const headline = await screen.findByTestId('service-hub-headline', {}, FIND);
    const part = (key: string): Element | null => headline.querySelector(`[data-part="${key}"]`);
    // The services row: p95 450 ms, 5 % lower than the previous range (a good change).
    expect(part('p95')).toHaveTextContent('p95 450ms');
    expect(part('p95')?.querySelector('[data-tone="good"]')).toHaveTextContent('vs the previous');
    // Error rate up 0.4 pp: a bad change.
    expect(part('errors')?.querySelector('[data-tone="bad"]')).toHaveTextContent('+0.4');
    expect(part('cost')).toHaveTextContent('biggest cost');
  });

  it('T-UI-051 weights a sampled answer and says the figures are estimates', async () => {
    answer();
    // 250,000 matching points for a limit of 100,000: a normal point stands for 3 requests.
    hubAnswers({ sampling: { applied: true, rule: 'A-5' }, total: 250_000 });
    await open(RANGE_QUERY);
    await histogramShown();
    const bins = screen.getAllByTestId('service-hub-histogram-bin');
    expect(bins.reduce((sum, bin) => sum + Number(bin.getAttribute('data-count')), 0)).toBe(52);
    expect(screen.getByTestId('service-hub-slow-link')).toHaveTextContent('≈4');
    expect(screen.getByTestId('service-hub-histogram-sampled')).toBeInTheDocument();
  });

  it('T-UI-051 lists the statements with their database and per-execution figures, and the dependencies', async () => {
    answer();
    hubAnswers();
    await open(RANGE_QUERY);
    await waitFor(() => {
      expect(
        tableOf('stats-top-sql').querySelector('[data-row-key="21"] [data-column="db"]'),
      ).toHaveTextContent('shop');
    }, FIND);
    const value = (column: string): string | null | undefined =>
      tableOf('stats-top-sql')
        .querySelector(`[data-row-key="21"] [data-column="${column}"] [data-testid="stats-value"]`)
        ?.getAttribute('data-value');
    expect(value('share')).toBe('0.5');
    expect(value('count')).toBe('100');
    expect(value('avg_ms')).toBe('5');
    expect(value('rows')).toBe('1');
    expect(screen.queryByTestId('estimated-badge')).toBeNull();
    const deps = screen.getByTestId('service-hub-deps');
    const db = within(deps).getByTestId('service-hub-dep-db');
    expect(db).toHaveTextContent('shop');
    expect(db).toHaveTextContent('postgresql');
    // The only database and the only host: their time shares are exact.
    expect(db).toHaveTextContent('SQL time 40.0%');
    // One form for every error figure: the rate first, the count after it.
    expect(db).toHaveTextContent('Errors 0.06% (3)');
    expect(parseUrl(StatsListQ, search(db.getAttribute('href'))).state.filters).toEqual([
      { field: 'db', op: 'eq', value: '31' },
    ]);
    const host = within(deps).getByTestId('service-hub-dep-host');
    expect(host).toHaveTextContent('payments.example:443');
    expect(host).toHaveTextContent('External time 10.0%');
    // The same form for a host: the rate and the failed calls (round 4 review).
    expect(host).toHaveTextContent(/Errors 1\.00% \(\d[\d,]*\)/);
    expect(host.getAttribute('href')?.split('?')[0]).toBe('/apps/1/stats/external/51');
    expect(within(deps).getByTestId('service-hub-callers')).toHaveTextContent(
      'Callers are not recorded per service.',
    );
    expect(within(deps).getByTestId('service-hub-map-link').getAttribute('href')).toBe(
      `/apps/1/map?from=${FROM_ISO}&to=${TO_ISO}`,
    );
  });

  it('T-UI-051 asks the representative transactions only when their tab opens and links each to its detail', async () => {
    answer();
    hubAnswers();
    stub.on(SEARCH, (request) => {
      const body = request.body as { sort: string; filters: { error?: boolean } };
      if (body.filters.error === true) {
        return envelope([searchRow('901', 2100, { error: true, http_status: 500 })]);
      }
      return envelope(
        body.sort === 'elapsed_ms:desc' ? [searchRow('900', 4800)] : [searchRow('902', 80)],
      );
    });
    const user = userEvent.setup();
    const app = await open(RANGE_QUERY);
    expect(stub.calls(SEARCH)).toHaveLength(0);
    await user.click(screen.getByTestId('stats-cross-tab-transactions'));
    await waitFor(() => {
      expect(rowKeys('stats-representative-tx')).toEqual([
        'slowest:900',
        'error:901',
        'typical:902',
      ]);
    }, FIND);
    expect(parseUrl(ServiceDetailQ, app.router.state.location.search).state.tab).toBe(
      'transactions',
    );
    const bodies = stub.calls(SEARCH).map((call) => call.body as Record<string, unknown>);
    expect(bodies).toHaveLength(3);
    expect(bodies[0]).toMatchObject({
      from: FROM_ISO,
      to: TO_ISO,
      kind: 'HTTP',
      limit: 3,
      sort: 'elapsed_ms:desc',
      filters: { service_id: ['11'] },
    });
    expect(bodies[1]).toMatchObject({
      sort: 'ts:desc',
      filters: { service_id: ['11'], error: true },
    });
    // p50 80 ms of the services row → 72..88 ms.
    expect(bodies[2]).toMatchObject({
      filters: { service_id: ['11'], error: false, min_ms: 72, max_ms: 88 },
    });
    const link = within(tableOf('stats-representative-tx')).getAllByRole('link')[0];
    expect(link?.getAttribute('href')).toBe(transactionHref(1, '900', '2026-11-20T03:30:00.000Z'));
    expect(
      within(tableOf('stats-representative-tx')).getAllByTestId('service-hub-tx-composition'),
    ).toHaveLength(3);
  });

  it('T-UI-051 a failed side request leaves its card at the dash and the page ready', async () => {
    answer();
    stub.on(SERVICES, () => errorBody(500, 'internal'));
    stub.on(SQL_LIST, () => errorBody(500, 'internal'));
    stub.on(XLOG, () => errorBody(500, 'internal', { requestId: 'req-xlog' }));
    await open(RANGE_QUERY);
    await screen.findByTestId('service-hub-histogram-error', {}, FIND);
    expect(screen.getByTestId('stats-service-detail')).toHaveAttribute('data-state', 'ready');
    // Without the services row the error rate comes from the series (6 failed of 513).
    expect(dataValue('service-hub-pill-error-rate')).toBeCloseTo(6 / 513);
    expect(screen.getByTestId('service-hub-pill-apdex')).toHaveTextContent('Apdex —');
    expect(screen.getByTestId('service-hub-p95')).toHaveAttribute('data-value', '');
    await screen.findByTestId('service-hub-time-unknown', {}, FIND);
    await waitFor(() => {
      expect(screen.getByTestId('service-hub-sql-note')).toHaveTextContent('could not be loaded');
    }, FIND);
    expect(
      tableOf('stats-top-sql').querySelector(
        '[data-row-key="21"] [data-column="avg_ms"] [data-testid="stats-value"]',
      ),
    ).toHaveAttribute('data-missing', 'true');
    expect(
      within(screen.getByTestId('service-hub-deps')).getByTestId('service-hub-dep-host'),
    ).toBeInTheDocument();
  });

  it('T-UI-051 shows a skeleton in the shape of the hub while the detail loads', async () => {
    stub.on(DETAIL, () => new Promise<Response>(() => undefined));
    stub.on(EVENTS, () => envelope([]));
    signedIn(stub);
    renderApp(`/apps/1/stats/services/11?${RANGE_QUERY}`);
    const loading = await screen.findByTestId('stats-service-detail-loading', {}, FIND);
    expect(loading).toHaveAttribute('aria-busy', 'true');
    expect(loading.querySelectorAll('.hub-signal')).toHaveLength(4);
    expect(loading.querySelectorAll('.hub-skeleton__bar').length).toBeGreaterThan(10);
    expect(loading).toHaveTextContent('Loading the service');
  });
});
