// SPDX-License-Identifier: Apache-2.0
//
// T-UI-087 (docs/15 §9.18, ADR-0010 C-280 (7)): the Logs screen asks the server the question of its
// filters (range, levels, instance, logger, text and match mode), shows the server's rows and level
// bars, opens a row with its message, stack, MDC values and the transaction link, loads older pages
// with the cursor, and renders collected text as text (XSS seeds inert).
// Requirements (test/README.md §5): { type: 'req', description: 'F-S13' }
import { QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import { createQueryClient } from '../../api/queryClient';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';
import { useAuthStore } from '../../state/authStore';
import { CommonQ, LogsQ } from '../../state/urlState';

import { LogsPage } from './LogsPage';
import { TransactionLogs } from './TransactionLogs';

export const REQ = { type: 'req', description: 'F-S13' };

const FIND = { timeout: 5000 };
const SEARCH = 'POST /api/v1/apps/3/logs/search';
const HISTOGRAM = 'POST /api/v1/apps/3/logs/histogram';
const INSTANCES = 'GET /api/v1/apps/3/instances';

let stub: ApiStub;

function row(overrides: Record<string, unknown> = {}) {
  return {
    ts: '2026-12-04T09:00:00.123Z',
    app_id: 3,
    env: 'prod',
    instance_id: 31,
    instance: 'shop-1',
    level: 'ERROR',
    logger: 'com.shop.OrderService',
    thread: 'http-nio-8080-exec-1',
    message: 'order 42 failed for <email>',
    tx_id: '123456789012345678',
    trace_id: '0123456789abcdef0123456789abcdef',
    exception_class: 'java.lang.IllegalStateException',
    stack:
      'java.lang.IllegalStateException: password=****\n\tat com.shop.OrderService.place(OrderService.java:10)',
    truncated: false,
    mdc: { tenant: 'acme' },
    source: 'java',
    host_entity_id: null,
    host: null,
    file: null,
    attributes: {},
    ...overrides,
  };
}

function renderLogs(
  path = '/apps/3/logs?from=2026-12-04T08:00:00.000Z&to=2026-12-04T10:00:00.000Z',
) {
  installDomStubs();
  useAuthStore.setState({
    status: 'authenticated',
    role: 'viewer',
    permissions: [],
    user: { id: '7f000000-0000-4000-8000-000000000002', username: 'viewer' },
  });
  const router = createMemoryRouter(
    [
      { path: '/apps/:appId/logs', element: <LogsPage />, handle: { urlSchema: LogsQ } },
      {
        path: '/apps/:appId/transactions/:txId',
        element: <p data-testid="tx-stub" />,
        handle: { urlSchema: CommonQ },
      },
    ],
    { initialEntries: [path] },
  );
  render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={createQueryClient()}>
        <RouterProvider router={router} />
      </QueryClientProvider>
    </I18nextProvider>,
  );
  return router;
}

beforeEach(() => {
  stub = installApiStub();
  stub.on(INSTANCES, () => envelope([]));
  stub.on(HISTOGRAM, () =>
    envelope({
      step_seconds: 120,
      buckets: [{ ts: '2026-12-04T09:00:00Z', error: 3, warn: 1, info: 0 }],
    }),
  );
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe('Logs screen (docs/15 §9.18)', () => {
  it('T-UI-087 asks for the URL range and shows the rows, the count and the level bars', async () => {
    stub.on(SEARCH, () => envelope([row()], { total: 1 }));
    renderLogs();
    const rows = await screen.findAllByTestId('log-row', {}, FIND);
    expect(rows).toHaveLength(1);
    expect(rows[0]).toHaveAttribute('data-level', 'ERROR');
    expect(screen.getByTestId('logs-count')).toHaveTextContent('1 of 1 lines');
    const body = stub.calls(SEARCH)[0]?.body as { from: string; to: string; filters: object };
    expect(body.from).toBe('2026-12-04T08:00:00.000Z');
    expect(body.to).toBe('2026-12-04T10:00:00.000Z');
    expect(body.filters).toEqual({});
    await screen.findByTestId('logs-histogram', {}, FIND);
    expect(screen.getAllByTestId('logs-histogram-bar').length).toBeGreaterThan(0);
  });

  it('T-UI-087 sends the levels, logger, text and match mode as the API filters', async () => {
    stub.on(SEARCH, () => envelope([row()], { total: 1 }));
    renderLogs();
    await screen.findAllByTestId('log-row', {}, FIND);
    fireEvent.click(screen.getByTestId('logs-level-INFO'));
    fireEvent.change(screen.getByTestId('logs-logger'), { target: { value: 'com.shop' } });
    fireEvent.change(screen.getByTestId('logs-search'), { target: { value: 'order failed' } });
    fireEvent.click(screen.getByTestId('logs-apply'));
    await waitFor(() => {
      const last = stub.calls(SEARCH).at(-1)?.body as { filters: Record<string, unknown> };
      expect(last.filters).toEqual({
        level: ['ERROR', 'WARN'],
        logger: 'com.shop',
        q: 'order failed',
        match: 'token',
      });
    }, FIND);
  });

  it('T-UI-087 opens a row: message, stack, MDC and the transaction link with its time', async () => {
    stub.on(SEARCH, () => envelope([row()], { total: 1 }));
    const router = renderLogs();
    fireEvent.click(await screen.findByTestId('log-row-toggle', {}, FIND));
    const detail = screen.getByTestId('log-detail');
    expect(within(detail).getByTestId('log-detail-message')).toHaveTextContent(
      'order 42 failed for <email>',
    );
    expect(within(detail).getByTestId('log-detail-stack')).toHaveTextContent('password=****');
    expect(within(detail).getByTestId('log-detail-mdc')).toHaveTextContent('acme');
    const link = within(detail).getByTestId('log-detail-transaction');
    expect(link.getAttribute('href')).toContain('/apps/3/transactions/123456789012345678');
    fireEvent.click(link);
    await waitFor(() => {
      expect(router.state.location.pathname).toBe('/apps/3/transactions/123456789012345678');
    }, FIND);
  });

  it('T-UI-087 loads older lines with the cursor of the previous page', async () => {
    stub.on(SEARCH, (request) => {
      const body = request.body as { cursor?: string };
      return body.cursor === undefined
        ? envelope([row()], { total: 2, next_cursor: 'c1' })
        : envelope([row({ message: 'older line' })], { total: 2 });
    });
    renderLogs();
    fireEvent.click(await screen.findByTestId('logs-more', {}, FIND));
    await waitFor(() => {
      expect(screen.getAllByTestId('log-row')).toHaveLength(2);
    }, FIND);
    expect((stub.calls(SEARCH).at(-1)?.body as { cursor?: string }).cursor).toBe('c1');
  });

  it('T-UI-087 says so when nothing was collected', async () => {
    stub.on(SEARCH, () => envelope([], { total: 0 }));
    renderLogs();
    expect(await screen.findByTestId('logs-empty', {}, FIND)).toHaveTextContent(
      'No log lines in this range',
    );
  });

  it('T-UI-087 renders collected text as text (XSS seeds inert)', async () => {
    stub.on(SEARCH, () =>
      envelope(
        XSS_PAYLOADS.map((payload, i) =>
          row({
            message: payload,
            logger: payload,
            thread: payload,
            ts: `2026-12-04T09:00:0${String(i % 10)}.000Z`,
          }),
        ),
        { total: XSS_PAYLOADS.length },
      ),
    );
    renderLogs();
    const toggles = await screen.findAllByTestId('log-row-toggle', {}, FIND);
    for (const toggle of toggles) {
      fireEvent.click(toggle);
    }
    // The filter bar is the screen's own <form>; any other form would be injected markup.
    expect(document.querySelectorAll('form')).toHaveLength(1);
    expect(screen.getByTestId('logs-filters').tagName).toBe('FORM');
    expect(findInjectedMarkup(document.body).filter((f) => f !== 'element <form>')).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('Logs screen: filters in the URL, level toggles, bars (design round 5)', () => {
  it('T-UI-096c the level toggles show their lines and write the URL; the URL filters are asked and shown', async () => {
    stub.on(SEARCH, () => envelope([row()], { total: 1 }));
    stub.on(HISTOGRAM, () =>
      envelope({
        step_seconds: 120,
        buckets: [
          { ts: '2026-12-04T09:00:00Z', error: 3, warn: 1, info: 1200 },
          { ts: '2026-12-04T09:02:00Z', error: 0, warn: 2, info: 800 },
        ],
      }),
    );
    const router = renderLogs();
    await screen.findAllByTestId('log-row', {}, FIND);
    const info = screen.getByTestId('logs-level-INFO');
    expect(info).toHaveAttribute('aria-pressed', 'true');
    await waitFor(() => {
      expect(info).toHaveTextContent('2,000');
    }, FIND);
    expect(screen.getByTestId('logs-level-ERROR')).toHaveTextContent('3');
    expect(screen.getByTestId('logs-level-WARN')).toHaveTextContent('3');
    fireEvent.click(info);
    await waitFor(() => {
      expect(new URLSearchParams(router.state.location.search).get('levels')).toBe('ERROR,WARN');
    }, FIND);
    expect(screen.getByTestId('logs-level-INFO')).toHaveAttribute('aria-pressed', 'false');
    // The last shown level cannot be turned off (nothing would match).
    fireEvent.click(screen.getByTestId('logs-level-WARN'));
    fireEvent.click(screen.getByTestId('logs-level-ERROR'));
    await waitFor(() => {
      expect(new URLSearchParams(router.state.location.search).get('levels')).toBe('ERROR');
    }, FIND);
    // Search text and match mode apply on submit and land in the URL; Clear removes them all.
    fireEvent.change(screen.getByTestId('logs-search'), { target: { value: 'order failed' } });
    fireEvent.click(screen.getByTestId('logs-apply'));
    await waitFor(() => {
      expect(new URLSearchParams(router.state.location.search).get('q')).toBe('order failed');
    }, FIND);
    fireEvent.click(screen.getByTestId('logs-clear'));
    await waitFor(() => {
      const params = new URLSearchParams(router.state.location.search);
      expect([params.get('levels'), params.get('q')]).toEqual([null, null]);
    }, FIND);
    expect(screen.getByTestId<HTMLInputElement>('logs-search').value).toBe('');
  });

  it('T-UI-096c a link with filters asks for them and fills the form', async () => {
    stub.on(SEARCH, () => envelope([row()], { total: 1 }));
    renderLogs(
      '/apps/3/logs?from=2026-12-04T08:00:00.000Z&to=2026-12-04T10:00:00.000Z&levels=ERROR&q=IllegalStateException&match=substring&logger=com.shop',
    );
    await screen.findAllByTestId('log-row', {}, FIND);
    const body = stub.calls(SEARCH)[0]?.body as { filters: Record<string, unknown> };
    expect(body.filters).toEqual({
      level: ['ERROR'],
      logger: 'com.shop',
      q: 'IllegalStateException',
      match: 'substring',
    });
    expect(screen.getByTestId<HTMLInputElement>('logs-search').value).toBe('IllegalStateException');
    expect(screen.getByTestId<HTMLInputElement>('logs-logger').value).toBe('com.shop');
    expect(screen.getByTestId('logs-level-INFO')).toHaveAttribute('aria-pressed', 'false');
    expect(screen.getByTestId('logs-time-zone')).toHaveTextContent(/UTC[+-]?/);
  });

  it('T-UI-096c a click on a bar narrows the range to its bucket (at least a minute)', async () => {
    stub.on(SEARCH, () => envelope([row()], { total: 1 }));
    const router = renderLogs();
    await screen.findAllByTestId('log-row', {}, FIND);
    const zoom = await screen.findByTestId('logs-histogram-zoom', {}, FIND);
    expect(screen.getByTestId('logs-histogram')).toHaveTextContent('Lines per 2m');
    fireEvent.click(zoom);
    await waitFor(() => {
      const params = new URLSearchParams(router.state.location.search);
      expect([params.get('from'), params.get('to')]).toEqual([
        '2026-12-04T09:00:00.000Z',
        '2026-12-04T09:02:00.000Z',
      ]);
    }, FIND);
  });
});

describe('Logs tab of the transaction detail (ADR-0010 C-280 (5))', () => {
  it('T-UI-087 asks for the transaction id around its run and lists the lines', async () => {
    stub.on(SEARCH, () => envelope([row()], { total: 1 }));
    installDomStubs();
    const router = createMemoryRouter(
      [
        {
          path: '/t',
          element: (
            <TransactionLogs
              appId={3}
              txId="123456789012345678"
              ts="2026-12-04T09:00:00.000Z"
              elapsedMs={1500}
              onNavigate={() => undefined}
            />
          ),
        },
      ],
      { initialEntries: ['/t'] },
    );
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={createQueryClient()}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </I18nextProvider>,
    );
    await screen.findAllByTestId('log-row', {}, FIND);
    const body = stub.calls(SEARCH)[0]?.body as {
      from: string;
      to: string;
      filters: Record<string, unknown>;
    };
    expect(body.filters).toEqual({ tx_id: '123456789012345678' });
    expect(body.from).toBe('2026-12-04T08:59:00.000Z');
    expect(body.to).toBe('2026-12-04T09:01:01.500Z');
    expect(screen.queryByTestId('log-detail-transaction')).toBeNull();
  });
});
