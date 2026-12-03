// SPDX-License-Identifier: Apache-2.0
//
// T-UI-031 / T-UI-032 (F-U11, docs/15 §9.15, §13.1): the application map in the whole app against a
// stubbed API: the request (range, kind, depth), nodes and edges drawn from the answer (status,
// numbers, error bands, dashed trace edges, the centre), the side panel of a node (numbers and the
// carried links) and of an edge (the call's numbers and where they come from), the keyboard (Tab,
// Enter, Escape, Shift + arrow moves a node and the page remembers it, reset layout), the notices
// of a partial answer, the skeleton, empty and error states, the environment map, and collected
// names as text (T-UI-005).
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';

import { appMap, DB_ID, FROM_ISO, HOST_ID, mapNode, RANGE_QUERY, TO_ISO } from './testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U11' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const APP_MAP = 'GET /api/v1/apps/1/map';
const ENV_MAP = 'GET /api/v1/map';

let stub: ApiStub;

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

async function open(path: string, testId = 'map-page') {
  signedIn(stub);
  const app = renderApp(path);
  const page = await screen.findByTestId(testId, {}, FIND);
  await waitFor(() => {
    expect(['ready', 'empty', 'error']).toContain(page.getAttribute('data-state'));
  }, FIND);
  return { app, page };
}

function node(id: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(
    `[data-testid="map-node"][data-node="${id}"]`,
  );
  if (element === null) {
    throw new Error(`node ${id} not drawn`);
  }
  return element;
}

function edge(key: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(
    `[data-testid="map-edge"][data-edge="${key}"]`,
  );
  if (element === null) {
    throw new Error(`edge ${key} not drawn`);
  }
  return element;
}

function lastQuery(route: string): Record<string, string> {
  return Object.fromEntries(stub.calls(route).at(-1)?.query.entries() ?? []);
}

describe('application map (docs/15 §9.15)', () => {
  it('T-UI-031 asks for the range and kind and draws every node and edge of the answer', async () => {
    stub.on(APP_MAP, () => envelope(appMap(), { source: 'raw', truncated: false }));
    await open(`/apps/1/map?${RANGE_QUERY}&kind=ALL`);
    expect(lastQuery(APP_MAP)).toEqual({ from: FROM_ISO, to: TO_ISO, kind: 'ALL' });
    expect(screen.getAllByTestId('map-node')).toHaveLength(5);
    expect(screen.getAllByTestId('map-edge')).toHaveLength(4);

    const centre = node('app:1');
    expect(centre).toHaveAttribute('data-center', 'true');
    expect(centre).toHaveTextContent('order-api');
    expect(centre).toHaveTextContent('prod');
    expect(within(centre).getByTestId('map-status')).toHaveTextContent('UP');
    expect(centre).toHaveTextContent('1/s');
    expect(centre).toHaveTextContent('120ms');
    expect(centre).toHaveTextContent('0.2%');
    expect(node('app:3')).toHaveAttribute('data-status', 'DOWN');
    expect(node('app:3').className).toContain('map-node--down');
    expect(node('app:5').className).toContain('map-node--warn');
    expect(node(`db:${DB_ID}`)).toHaveTextContent('postgresql://db-x:5432/orders');
    expect(node(`db:${DB_ID}`)).toHaveTextContent('12s');
    expect(node(`ext:${HOST_ID}`)).toHaveTextContent('https://psp.example:443');
    expect(node(`ext:${HOST_ID}`)).toHaveTextContent('Not instrumented');

    expect(edge(`app:1>db:${DB_ID}`)).toHaveAttribute('data-band', 'ok');
    expect(edge('app:1>app:3')).toHaveAttribute('data-band', 'warn');
    expect(edge(`app:1>ext:${HOST_ID}`)).toHaveAttribute('data-band', 'critical');
    expect(edge('app:5>app:1')).toHaveAttribute('data-basis', 'trace');
    expect(edge('app:5>app:1').getAttribute('class')).toContain('map-edge--trace');
    // Thicker for more calls per minute.
    const width = (key: string) =>
      Number(edge(key).querySelector('.map-edge__line')?.getAttribute('stroke-width'));
    expect(width(`app:1>db:${DB_ID}`)).toBeGreaterThan(width(`app:1>ext:${HOST_ID}`));

    // Callers left of the centre, callees right of it.
    const left = (id: string) => Number.parseFloat(node(id).style.left);
    expect(left('app:5')).toBeLessThan(left('app:1'));
    expect(left('app:3')).toBeGreaterThan(left('app:1'));
    expect(screen.getByTestId('map-legend')).toBeInTheDocument();
    expect(screen.queryByTestId('map-notice-truncated')).toBeNull();
    expect(screen.queryByTestId('map-notice-trace')).toBeNull();
  });

  it('T-UI-031 asks for two hops with the depth switch', async () => {
    stub.on(APP_MAP, () => envelope(appMap()));
    const user = userEvent.setup();
    await open(`/apps/1/map?${RANGE_QUERY}`);
    expect(lastQuery(APP_MAP).depth).toBeUndefined();
    expect(screen.getByTestId('map-depth-1')).toHaveAttribute('aria-checked', 'true');
    await user.click(screen.getByTestId('map-depth-2'));
    await waitFor(() => {
      expect(lastQuery(APP_MAP).depth).toBe('2');
    }, FIND);
    expect(screen.getByTestId('map-depth-2')).toHaveAttribute('aria-checked', 'true');
  });

  it('T-UI-031 a node opens the side panel with its numbers and links that keep the range', async () => {
    stub.on(APP_MAP, () => envelope(appMap()));
    await open(`/apps/1/map?${RANGE_QUERY}&kind=ALL`);
    fireEvent.pointerDown(node('app:3'), { button: 0, pointerId: 1, clientX: 10, clientY: 10 });
    fireEvent.pointerUp(node('app:3'), { button: 0, pointerId: 1, clientX: 10, clientY: 10 });
    const panel = await screen.findByTestId('map-panel', {}, FIND);
    expect(within(panel).getByTestId('map-panel-name')).toHaveTextContent('billing');
    expect(within(panel).getByTestId('map-panel-calls')).toHaveTextContent('240');
    expect(within(panel).getByTestId('map-panel-errors')).toHaveTextContent('2%');
    expect(panel).toHaveTextContent('http://billing-1:8080');
    expect(within(panel).getByTestId('map-panel-callers')).toHaveTextContent('order-api');
    const dashboard = within(panel).getByTestId('map-link-dashboard');
    expect(dashboard.getAttribute('href')).toMatch(/^\/apps\/3\/dashboard\?/);
    expect(dashboard.getAttribute('href')).toContain('kind=ALL');
    expect(dashboard.getAttribute('href')).toContain('from=');
    expect(within(panel).getByTestId('map-link-services').getAttribute('href')).toMatch(
      /^\/apps\/3\/stats\/services\?/,
    );
    expect(within(panel).getByTestId('map-link-sql').getAttribute('href')).toMatch(
      /^\/apps\/3\/stats\/sql\?/,
    );
    expect(within(panel).getByTestId('map-link-external').getAttribute('href')).toMatch(
      /^\/apps\/3\/stats\/external\?/,
    );
    expect(within(panel).getByTestId('map-link-centre').getAttribute('href')).toMatch(
      /^\/apps\/3\/map\?/,
    );
    expect(node('app:3')).toHaveAttribute('aria-pressed', 'true');
    // Nodes and edges that do not touch the selection step back.
    expect(node(`db:${DB_ID}`).className).toContain('map-node--dimmed');
    expect(edge(`app:1>db:${DB_ID}`).getAttribute('class')).toContain('map-edge--dimmed');

    // An external host: the callers with the caller's external call detail.
    fireEvent.pointerDown(node(`ext:${HOST_ID}`), { button: 0, pointerId: 2 });
    fireEvent.pointerUp(node(`ext:${HOST_ID}`), { button: 0, pointerId: 2 });
    await waitFor(() => {
      expect(screen.getByTestId('map-panel')).toHaveAttribute('data-selection', `ext:${HOST_ID}`);
    });
    const ext = screen.getByTestId('map-panel');
    expect(within(ext).getByTestId('map-panel-timeouts')).toHaveTextContent('5%');
    expect(within(ext).getByTestId('map-link-caller').getAttribute('href')).toMatch(
      new RegExp(`^/apps/1/stats/external/${HOST_ID}\\?`),
    );
  });

  it('T-UI-031 an edge shows the numbers of that call and where they come from', async () => {
    stub.on(APP_MAP, () => envelope(appMap()));
    const user = userEvent.setup();
    await open(`/apps/1/map?${RANGE_QUERY}`);
    await user.click(edge(`app:1>ext:${HOST_ID}`));
    const panel = await screen.findByTestId('map-panel', {}, FIND);
    expect(panel).toHaveAttribute('data-selection', `app:1>ext:${HOST_ID}`);
    expect(within(panel).getByTestId('map-panel-name')).toHaveTextContent('order-api');
    expect(within(panel).getByTestId('map-panel-name')).toHaveTextContent(
      'https://psp.example:443',
    );
    expect(within(panel).getByTestId('map-panel-rate')).toHaveTextContent('2/min');
    expect(within(panel).getByTestId('map-panel-p95')).toHaveTextContent('480ms');
    expect(within(panel).getByTestId('map-panel-errors')).toHaveTextContent('8%');
    expect(within(panel).getByTestId('map-panel-timeouts')).toHaveTextContent('5%');
    expect(within(panel).getByTestId('map-panel-share')).toHaveTextContent('3%');
    expect(within(panel).getByTestId('map-panel-basis')).toHaveTextContent(
      "From the caller's complete call statistics",
    );
    expect(within(panel).getByTestId('map-link-edge').getAttribute('href')).toMatch(
      new RegExp(`^/apps/1/stats/external/${HOST_ID}\\?`),
    );
    expect(edge(`app:1>ext:${HOST_ID}`)).toHaveAttribute('aria-pressed', 'true');

    await user.click(edge('app:5>app:1'));
    await waitFor(() => {
      expect(screen.getByTestId('map-panel-basis')).toHaveTextContent('From distributed traces');
    });
    expect(screen.queryByTestId('map-panel-timeouts')).toBeNull();
    expect(screen.getByTestId('map-link-edge').getAttribute('href')).toMatch(
      /^\/apps\/1\/stats\/services\?/,
    );
  });

  it('T-UI-031 keyboard: Tab reaches nodes, Enter opens the panel, Escape closes it, Shift+arrow moves a node and the page remembers it', async () => {
    stub.on(APP_MAP, () => envelope(appMap()));
    const user = userEvent.setup();
    await open(`/apps/1/map?${RANGE_QUERY}`);
    screen.getByTestId('map-depth-2').focus();
    await user.tab();
    // The leftmost node first (tab order follows the picture), before any edge.
    expect(node('app:5')).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(await screen.findByTestId('map-panel', {}, FIND)).toHaveAttribute(
      'data-selection',
      'app:5',
    );
    await user.keyboard('{Escape}');
    await waitFor(() => {
      expect(screen.queryByTestId('map-panel')).toBeNull();
    });

    expect(screen.getByTestId('map-reset-layout')).toBeDisabled();
    const before = Number.parseFloat(node('app:5').style.left);
    node('app:5').focus();
    await user.keyboard('{Shift>}{ArrowRight}{/Shift}');
    await waitFor(() => {
      expect(Number.parseFloat(node('app:5').style.left)).toBe(before + 16);
    });
    const stored = JSON.parse(localStorage.getItem('argos.ui.mapPositions') ?? '{}') as {
      scopes?: Record<string, Record<string, [number, number]>>;
    };
    expect(stored.scopes?.['app:1:1']?.['app:5']?.[0]).toBe(Math.round(before + 16));
    expect(screen.getByTestId('map-reset-layout')).toBeEnabled();
    await user.click(screen.getByTestId('map-reset-layout'));
    await waitFor(() => {
      expect(Number.parseFloat(node('app:5').style.left)).toBe(before);
    });
    expect(
      (JSON.parse(localStorage.getItem('argos.ui.mapPositions') ?? '{}') as { scopes?: object })
        .scopes,
    ).toEqual({});
  });

  it('T-UI-031 says when nodes were cut and when trace edges cover less than the range', async () => {
    stub.on(APP_MAP, () =>
      envelope(
        appMap({
          nodes_total: 212,
          trace_window: { from: '2026-11-20T03:30:00.000Z', to: TO_ISO },
        }),
        { truncated: true },
      ),
    );
    await open(`/apps/1/map?${RANGE_QUERY}`);
    expect(screen.getByTestId('map-notice-truncated')).toHaveTextContent(
      'Showing the 5 busiest of 212 nodes',
    );
    expect(screen.getByTestId('map-notice-trace')).toHaveTextContent('last 30 minutes');
  });

  it('T-UI-005 renders collected names as text only', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror="window.__xss=1">';
    const map = appMap();
    stub.on(APP_MAP, () =>
      envelope({
        ...map,
        nodes: map.nodes.map((n) =>
          n.type === 'app' ? n : { ...n, name: payload as typeof n.name },
        ),
      }),
    );
    await open(`/apps/1/map?${RANGE_QUERY}`);
    expect(node(`ext:${HOST_ID}`)).toHaveTextContent(payload);
    fireEvent.pointerDown(node(`ext:${HOST_ID}`), { button: 0, pointerId: 3 });
    fireEvent.pointerUp(node(`ext:${HOST_ID}`), { button: 0, pointerId: 3 });
    await screen.findByTestId('map-panel', {}, FIND);
    expect(findInjectedMarkup(screen.getByTestId('map-page'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('application map states (docs/15 §13.1)', () => {
  it('T-UI-032 shows a skeleton in the shape of the map while the answer is on its way', async () => {
    let release: () => void = () => undefined;
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    stub.on(APP_MAP, async () => {
      await held;
      return envelope(appMap());
    });
    signedIn(stub);
    renderApp(`/apps/1/map?${RANGE_QUERY}`);
    const page = await screen.findByTestId('map-page', {}, FIND);
    expect(page).toHaveAttribute('data-state', 'loading');
    expect(screen.getByTestId('map-loading')).toBeInTheDocument();
    expect(page).not.toHaveTextContent('Loading…');
    await act(async () => {
      release();
      await held;
    });
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
  });

  it('T-UI-032 an empty answer gives the fact, the next action and a button that widens the range', async () => {
    stub.on(APP_MAP, () => envelope(appMap({ nodes: [], edges: [], nodes_total: 0 })));
    const user = userEvent.setup();
    const { app, page } = await open(`/apps/1/map?${RANGE_QUERY}`);
    expect(page).toHaveAttribute('data-state', 'empty');
    const empty = screen.getByTestId('map-empty');
    expect(empty).toHaveTextContent('No applications or calls in this range.');
    expect(empty).toHaveTextContent('Widen the time range');
    await user.click(within(empty).getByTestId('empty-state-widen'));
    await waitFor(() => {
      expect(app.url()).not.toContain(`to=${TO_ISO}`);
    }, FIND);
  });

  it('T-UI-032 a lone application without calls is drawn with the empty-state hint', async () => {
    stub.on(APP_MAP, () =>
      envelope(
        appMap({
          nodes: [mapNode({ id: 'app:1', type: 'app', app_id: 1, status: 'DOWN' })],
          edges: [],
          nodes_total: 1,
        }),
      ),
    );
    await open(`/apps/1/map?${RANGE_QUERY}`);
    expect(screen.getAllByTestId('map-node')).toHaveLength(1);
    expect(screen.getByTestId('map-empty')).toBeInTheDocument();
  });

  it('T-UI-032 a failed request shows the error with its request id and retries', async () => {
    let fail = true;
    stub.on(APP_MAP, () =>
      fail ? errorBody(504, 'query_timeout', { requestId: 'req-map-1' }) : envelope(appMap()),
    );
    const user = userEvent.setup();
    const { page } = await open(`/apps/1/map?${RANGE_QUERY}`);
    expect(page).toHaveAttribute('data-state', 'error');
    expect(screen.getByTestId('map-error')).toHaveTextContent('req-map-1');
    fail = false;
    await user.click(
      within(screen.getByTestId('map-error')).getByRole('button', { name: /retry/i }),
    );
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
  });
});

describe('environment map (docs/15 §9.15 /map)', () => {
  it('T-UI-031 asks for the environment of the URL and draws its applications', async () => {
    stub.on(ENV_MAP, () => envelope(appMap({ center_app_id: null, depth: null })));
    await open(`/map?${RANGE_QUERY}&env=prod`, 'global-map-page');
    expect(lastQuery(ENV_MAP)).toEqual({ from: FROM_ISO, to: TO_ISO, env: 'prod' });
    expect(screen.getAllByTestId('map-node')).toHaveLength(5);
    expect(document.querySelector('[data-center="true"]')).toBeNull();
    expect(screen.queryByTestId('map-depth')).toBeNull();
    expect(screen.getByTestId('global-map-page')).toHaveTextContent('Environment');
  });
});
