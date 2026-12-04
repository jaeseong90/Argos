// SPDX-License-Identifier: Apache-2.0
//
// T-UI-040 (docs/15 §9.16, F-U12, ADR-0010 C-266): the period comparison in the whole app against
// a stubbed API: each existing API asked once per period (the dashboard, the services, SQL,
// external host and error group lists) with the base range and the comparison range of the preset
// (yesterday by default, last week, the hour before the last deploy from the events, a custom
// range kept in the URL), the key figures of both periods with the change, the series with the
// comparison named in the legend, the services sorted by the largest p95 change, the SQL and host
// time changes, the error groups new and gone, the scale notice of periods of different lengths,
// the no-deploy and empty states with the next action, a card's error with retry, and collected
// names as text (T-UI-005).
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
  type StubRequest,
} from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { untrusted } from '../../api/untrusted';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import enCompare from '../../locales/en/compare.json';
import { CompareQ, parseUrl } from '../../state/urlState';
import { errorGroupRow } from '../stats/testing/fixtures';

import { DAY_MS, HOUR_MS } from './model';
import { dashboardAnswer, externalRow, serviceRow, sqlRow } from './testing/fixtures';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U12' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const BASE_FROM = '2026-12-02T09:00:00.000Z';
const BASE_TO = '2026-12-02T10:00:00.000Z';
const FROM_MS = Date.parse(BASE_FROM);
const TO_MS = Date.parse(BASE_TO);
const RANGE = `from=${BASE_FROM}&to=${BASE_TO}`;

const DASHBOARD = 'GET /api/v1/apps/1/dashboard';
const SERVICES = 'GET /api/v1/apps/1/services/stats';
const SQL = 'GET /api/v1/apps/1/sql/stats';
const EXTERNAL = 'GET /api/v1/apps/1/external/stats';
const ERRORS = 'GET /api/v1/apps/1/errors/groups';
const EVENTS = 'GET /api/v1/apps/1/events';

let stub: ApiStub;

function isBase(request: StubRequest): boolean {
  return request.query.get('from') === BASE_FROM;
}

/** Answers every list for both periods (base: the URL range, anything else: the comparison). */
function answer(
  options: {
    readonly empty?: boolean;
    readonly names?: readonly string[];
    /** The comparison period has no transaction at all. */
    readonly noComparison?: boolean;
  } = {},
) {
  const names = options.names;
  stub.on(DASHBOARD, (request) => {
    const from = Date.parse(request.query.get('from') ?? '');
    if (options.empty === true || (options.noComparison === true && !isBase(request))) {
      return envelope(dashboardAnswer(from, { count: 0, tps: 0 }, 3, 0));
    }
    return envelope(
      isBase(request)
        ? dashboardAnswer(from, { tps: 12, count: 720, p95_ms: 150, error_rate: 0.03 }, 3, 2)
        : dashboardAnswer(from, { tps: 10, count: 600, p95_ms: 100, error_rate: 0.01 }, 3, 1),
    );
  });
  stub.on(SERVICES, (request) =>
    envelope(
      isBase(request)
        ? [
            serviceRow('1', names?.[0] ?? 'GET /orders', { count: 100, p95_ms: 110 }),
            serviceRow('2', names?.[1] ?? 'POST /pay', { count: 50, p95_ms: 900 }),
          ]
        : [
            serviceRow('1', names?.[0] ?? 'GET /orders', { count: 100, p95_ms: 100 }),
            serviceRow('2', names?.[1] ?? 'POST /pay', { count: 50, p95_ms: 200 }),
          ],
    ),
  );
  stub.on(SQL, (request) =>
    envelope(
      isBase(request)
        ? [sqlRow('31', names?.[2] ?? 'select * from orders where id = ?', 5000)]
        : [sqlRow('31', names?.[2] ?? 'select * from orders where id = ?', 1000)],
    ),
  );
  stub.on(EXTERNAL, (request) =>
    envelope(
      isBase(request)
        ? [externalRow('41', names?.[3] ?? 'https://pay.example:443', 300)]
        : [externalRow('41', names?.[3] ?? 'https://pay.example:443', 900)],
    ),
  );
  stub.on(ERRORS, (request) =>
    envelope(
      isBase(request)
        ? [
            errorGroupRow({ group_id: '51', error_class: untrusted(names?.[4] ?? 'NewError') }),
            errorGroupRow({ group_id: '52', error_class: untrusted('Both') }),
          ]
        : [
            errorGroupRow({ group_id: '52', error_class: untrusted('Both') }),
            errorGroupRow({ group_id: '53', error_class: untrusted('GoneError') }),
          ],
    ),
  );
}

/** answer() with every list of the comparison period empty and its dashboard at zero. */
function answerWithoutComparison() {
  answer({ noComparison: true });
  const lists: readonly (readonly [string, unknown[]])[] = [
    [
      SERVICES,
      [
        serviceRow('1', 'GET /orders', { count: 100, p95_ms: 110 }),
        serviceRow('2', 'POST /pay', { count: 50, p95_ms: 900 }),
      ],
    ],
    [SQL, [sqlRow('31', 'select * from orders where id = ?', 5000)]],
    [EXTERNAL, [externalRow('41', 'https://pay.example:443', 300)]],
    [
      ERRORS,
      [
        errorGroupRow({ group_id: '51', error_class: untrusted('NewError') }),
        errorGroupRow({ group_id: '52', error_class: untrusted('Both') }),
      ],
    ],
  ];
  for (const [route, rows] of lists) {
    stub.on(route, (request) => envelope(isBase(request) ? rows : []));
  }
}

async function open(query: string) {
  signedIn(stub);
  const app = renderApp(`/apps/1/compare?${query}`);
  const page = await screen.findByTestId('compare-page', {}, FIND);
  return { app, page };
}

async function ready() {
  const body = await screen.findByTestId('compare-body', {}, FIND);
  await waitFor(() => {
    expect(body).toHaveAttribute('data-state', 'ready');
    expect(screen.getByTestId('compare-services')).toHaveAttribute('data-state', 'ready');
    expect(screen.getByTestId('compare-errors')).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return body;
}

function comparisonCalls(route: string): StubRequest[] {
  return stub.calls(route).filter((call) => !isBase(call));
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

describe('period comparison (T-UI-040)', () => {
  it('asks every API for both periods (yesterday by default) and shows figures and changes', async () => {
    answer();
    const { page } = await open(RANGE);
    await ready();
    expect(page).toHaveAttribute('data-period', '1d');
    expect(page).toHaveAttribute('data-cmp-from', String(FROM_MS - DAY_MS));
    for (const route of [DASHBOARD, SERVICES, SQL, EXTERNAL, ERRORS]) {
      expect(stub.calls(route).filter(isBase)).toHaveLength(1);
      const other = comparisonCalls(route);
      expect(other).toHaveLength(1);
      expect(other[0]?.query.get('from')).toBe(new Date(FROM_MS - DAY_MS).toISOString());
      expect(other[0]?.query.get('to')).toBe(new Date(TO_MS - DAY_MS).toISOString());
    }
    expect(stub.calls(EVENTS)).toHaveLength(0);

    const tps = screen.getByTestId('compare-kpi-tps');
    expect(tps).toHaveAttribute('data-base', '12');
    expect(tps).toHaveAttribute('data-comparison', '10');
    expect(Number(tps.getAttribute('data-change'))).toBeCloseTo(0.2);
    const p95 = screen.getByTestId('compare-kpi-change-p95_ms');
    expect(p95).toHaveAttribute('data-tone', 'bad');
    expect(p95).toHaveTextContent('+50');
    const errorRate = screen.getByTestId('compare-kpi-error_rate');
    expect(Number(errorRate.getAttribute('data-change'))).toBeCloseTo(0.02);

    // Services: the largest p95 change first (POST /pay +700 ms, then GET /orders +10 ms).
    const services = within(screen.getByTestId('compare-services'))
      .getAllByTestId('data-table-row')
      .map((row) => row.getAttribute('data-service-id'));
    expect(services).toEqual(['2', '1']);
    expect(
      within(screen.getByTestId('compare-services')).getAllByTestId(
        'compare-service-p95-change',
      )[0],
    ).toHaveTextContent('+700');

    const sql = screen.getByTestId('compare-sql-row');
    expect(sql).toHaveAttribute('data-time-change', '4000');
    expect(screen.getByTestId('compare-external-row')).toHaveAttribute('data-time-change', '-600');
    expect(screen.getByTestId('compare-errors-new')).toHaveAttribute('data-count', '1');
    expect(screen.getByTestId('compare-errors-new-row')).toHaveAttribute('data-group-id', '51');
    expect(screen.getByTestId('compare-errors-gone-row')).toHaveAttribute('data-group-id', '53');
    expect(
      screen.getByTestId('compare-errors-new-row').querySelector('a')?.getAttribute('href'),
    ).toMatch(/^\/apps\/1\/stats\/errors\/51\?/);

    // The series name the comparison period in the legend; no scale notice for equal lengths.
    const legend = within(screen.getByTestId('compare-trends')).getAllByText(
      enCompare.preset['1d'],
    );
    expect(legend.length).toBeGreaterThanOrEqual(3);
    expect(screen.queryByTestId('compare-scaled')).not.toBeInTheDocument();
    expect(screen.queryByTestId('compare-no-comparison')).not.toBeInTheDocument();
  });

  it('opens with what changed: the largest regressions and improvements over the thresholds', async () => {
    answer();
    await open(RANGE);
    await ready();
    const card = screen.getByTestId('compare-what-changed');
    await waitFor(() => {
      expect(card).toHaveAttribute('data-state', 'ready');
    }, FIND);
    // It comes first, above the key figures.
    const body = screen.getByTestId('compare-body');
    expect(body.firstElementChild).toBe(card);
    const items = within(card).getAllByTestId('compare-change-item');
    // SQL time ×5 (weight 4), POST /pay p95 200 → 900 ms (3.5), the new error group (1.04); GET
    // /orders p95 +10% (0.1) is the fourth regression; the external host's −600 ms is under 1 s.
    expect(
      items.map((item) => [item.dataset.kind, item.dataset.key, item.dataset.direction]),
    ).toEqual([
      ['sql_time', '31', 'worse'],
      ['service_p95', '2', 'worse'],
      ['new_error', '51', 'worse'],
      ['gone_error', '53', 'better'],
    ]);
    const p95 = items[1] as HTMLElement;
    expect(p95).toHaveTextContent('Response time (p95) up 350%');
    expect(p95).toHaveTextContent('200ms → 900ms');
    expect(p95.querySelector('a')?.getAttribute('href')).toMatch(
      /^\/apps\/1\/stats\/services\/2\?/,
    );
    expect(within(card).getByTestId('compare-what-better')).toHaveAttribute('data-count', '1');
  });

  it('says once that the comparison period has no data and shows the base period alone', async () => {
    answerWithoutComparison();
    const { app, page } = await open(RANGE);
    const notice = await screen.findByTestId('compare-no-comparison', {}, FIND);
    expect(notice).toHaveTextContent(
      enCompare.noComparison.title.replace('{{name}}', enCompare.presetInSentence['1d']),
    );
    expect(page).toHaveAttribute('data-no-comparison', 'true');
    await ready();
    await waitFor(() => {
      expect(screen.getByTestId('compare-sql')).toHaveAttribute('data-state', 'ready');
    }, FIND);
    // No "What changed", no change under a key figure, no "vs" line, no "No comparison data".
    expect(screen.queryByTestId('compare-what-changed')).not.toBeInTheDocument();
    const kpis = screen.getByTestId('compare-kpis');
    expect(within(kpis).queryByTestId('compare-kpi-change-p95_ms')).not.toBeInTheDocument();
    expect(kpis).not.toHaveTextContent(enCompare.kpi.versus);
    expect(screen.getByTestId('compare-page')).not.toHaveTextContent('No comparison data');
    // Services without change columns and without the table's own note (the page said it).
    expect(screen.queryByTestId('compare-services-no-comparison')).not.toBeInTheDocument();
    expect(screen.queryAllByTestId('compare-service-p95-change')).toHaveLength(0);
    // SQL and hosts: the base period's largest time, no change arrows.
    const sql = screen.getByTestId('compare-sql');
    expect(sql).toHaveTextContent(enCompare.sql.titleBase);
    expect(within(sql).queryByTestId('compare-sql-time-change')).not.toBeInTheDocument();
    expect(screen.getByTestId('compare-errors-base')).toHaveAttribute('data-count', '2');
    expect(screen.queryByTestId('compare-errors-gone')).not.toBeInTheDocument();
    // The notice offers the other periods.
    fireEvent.click(within(notice).getByTestId('compare-no-comparison-7d'));
    await waitFor(() => {
      expect(parseUrl(CompareQ, app.router.state.location.search).state.cmp).toBe('7d');
    }, FIND);
  });

  it('switches to last week and keeps the preset in the URL', async () => {
    answer();
    const { app } = await open(RANGE);
    await ready();
    fireEvent.click(screen.getByTestId('compare-preset-7d'));
    await waitFor(() => {
      expect(
        comparisonCalls(DASHBOARD).some(
          (call) => call.query.get('from') === new Date(FROM_MS - 7 * DAY_MS).toISOString(),
        ),
      ).toBe(true);
    }, FIND);
    expect(parseUrl(CompareQ, app.router.state.location.search).state.cmp).toBe('7d');
  });

  it('compares with the hour before the last deploy from the events', async () => {
    answer();
    const deploy = '2026-12-02T09:20:00.000Z';
    stub.on(EVENTS, () =>
      envelope([
        {
          event_id: 'e1',
          type: 'deploy',
          ts: deploy,
          title: untrusted('deploy'),
          version: untrusted('1.5.0'),
          detail: null,
          detail_truncated: false,
          instance_id: null,
          actor: null,
        },
      ]),
    );
    const { page } = await open(`${RANGE}&cmp=deploy`);
    await ready();
    expect(page).toHaveAttribute('data-cmp-to', String(Date.parse(deploy)));
    expect(page).toHaveAttribute('data-cmp-from', String(Date.parse(deploy) - HOUR_MS));
    expect(comparisonCalls(DASHBOARD)[0]?.query.get('to')).toBe(deploy);
  });

  it('says there is no deploy and offers yesterday instead', async () => {
    answer();
    stub.on(EVENTS, () => envelope([]));
    const { app } = await open(`${RANGE}&cmp=deploy`);
    expect(await screen.findByTestId('compare-no-deploy', {}, FIND)).toHaveTextContent(
      enCompare.noDeploy.title,
    );
    expect(comparisonCalls(DASHBOARD)).toHaveLength(0);
    fireEvent.click(screen.getByTestId('compare-no-deploy-yesterday'));
    await waitFor(() => {
      expect(parseUrl(CompareQ, app.router.state.location.search).state.cmp).toBe('1d');
    }, FIND);
  });

  it('applies a custom range of another length, writes it to the URL and says counts are scaled', async () => {
    answer();
    const { app } = await open(`${RANGE}&cmp=custom`);
    expect(await screen.findByTestId('compare-custom-needed', {}, FIND)).toBeVisible();
    fireEvent.change(screen.getByTestId('compare-custom-from'), {
      target: { value: '2026-11-30T10:00:00' },
    });
    fireEvent.change(screen.getByTestId('compare-custom-to'), {
      target: { value: '2026-11-30T10:15:00' },
    });
    fireEvent.click(screen.getByTestId('compare-custom-apply'));
    await waitFor(() => {
      const state = parseUrl(CompareQ, app.router.state.location.search).state;
      expect(state.cfrom).toBeDefined();
      expect((state.cto ?? 0) - (state.cfrom ?? 0)).toBe(15 * 60_000);
    }, FIND);
    expect(await screen.findByTestId('compare-scaled', {}, FIND)).toBeVisible();
    await ready();
  });

  it('shows the empty state with the next action when neither period has transactions', async () => {
    answer({ empty: true });
    await open(RANGE);
    expect(await screen.findByTestId('compare-empty', {}, FIND)).toHaveTextContent(
      enCompare.empty.title,
    );
  });

  it('shows a card error with retry while the other cards stay', async () => {
    answer();
    let fail = true;
    stub.on(SQL, (request) => {
      if (fail && !isBase(request)) {
        return errorBody(503, 'storage_unavailable', { requestId: 'req-sql' });
      }
      return envelope([sqlRow('31', 'select 1', 100)]);
    });
    await open(RANGE);
    const card = await screen.findByTestId('compare-sql-error', {}, FIND);
    expect(card).toHaveTextContent('req-sql');
    expect(screen.getByTestId('compare-services')).toBeInTheDocument();
    fail = false;
    fireEvent.click(within(card).getByRole('button'));
    await waitFor(() => {
      expect(screen.getByTestId('compare-sql')).toHaveAttribute('data-state', 'ready');
    }, FIND);
  });

  it('T-UI-005 renders XSS seeds in service, SQL, host and error class names as text', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    answer({ names: [payload, XSS_PAYLOADS[1] ?? payload, payload, payload, payload] });
    await open(RANGE);
    await ready();
    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 50));
    });
    expect(findInjectedMarkup(screen.getByTestId('compare-page'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
