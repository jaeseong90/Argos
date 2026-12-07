// SPDX-License-Identifier: Apache-2.0
//
// T-UI-136 (docs/15 §9.21, ADR-0011 C-295 (2)): the metrics explorer reads its queries from the URL,
// asks POST /metrics/query the question of its editors for the top bar's range, draws the result
// with a legend table, writes a chosen metric back to the URL, and shows every state: nothing
// chosen, a request error with retry, an error of one query next to the others, groups cut at the
// limit, points the store dropped, no series. Collected strings stay text (XSS seeds inert).
// Requirements (test/README.md §5): { type: 'req', description: 'C-290' }
import { QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { createQueryClient } from '../../api/queryClient';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';
import { useAuthStore } from '../../state/authStore';
import { MetricsQ } from '../../state/urlState';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});
const { MetricsExplorerPage } = await import('./MetricsExplorerPage');

export const REQ = { type: 'req', description: 'C-290' };

const FIND = { timeout: 5000 };
const QUERY = 'POST /api/v1/metrics/query';
const NAMES = 'GET /api/v1/metrics/names';
const KEYS = 'GET /api/v1/metrics/tag-keys';
const VALUES = 'GET /api/v1/metrics/tag-values';
const RANGE = 'from=2026-12-07T09:00:00.000Z&to=2026-12-07T10:00:00.000Z';
const MQ = encodeURIComponent(
  JSON.stringify([
    { n: 'pg_connections', f: { database: ['shop'] }, s: 'sum', g: ['db_instance'] },
  ]),
);

let stub: ApiStub;

function result(overrides: Record<string, unknown> = {}) {
  return {
    id: 'a',
    name: 'pg_connections',
    kind: 'gauge',
    unit: '1',
    source: 'raw',
    step_seconds: 1800,
    timestamps: ['2026-12-07T09:00:00Z', '2026-12-07T09:30:00Z'],
    series: [
      { group: { db_instance: 'db-a:5432' }, values: [12, 14] },
      { group: { db_instance: 'db-b:3306' }, values: [3, null] },
    ],
    truncated: false,
    series_read: 3,
    warnings: [],
    error: null,
    ...overrides,
  };
}

function renderExplorer(query = `?${RANGE}`) {
  installDomStubs();
  useAuthStore.setState({
    status: 'authenticated',
    role: 'viewer',
    permissions: [],
    user: { id: '7f000000-0000-4000-8000-000000000002', username: 'viewer' },
  });
  const router = createMemoryRouter(
    [{ path: '/metrics', element: <MetricsExplorerPage />, handle: { urlSchema: MetricsQ } }],
    { initialEntries: [`/metrics${query}`] },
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
  stub.on(NAMES, () =>
    envelope([
      {
        name: 'pg_connections',
        kind: 'gauge',
        unit: '1',
        entity_kind: 'database',
        series_count: 3,
        dropped_points_24h: 0,
      },
      {
        name: 'pg_xact_commit',
        kind: 'counter',
        unit: '1',
        entity_kind: 'database',
        series_count: 1,
        dropped_points_24h: 0,
      },
    ]),
  );
  stub.on(KEYS, () =>
    envelope([
      { key: 'db_instance', reserved: true },
      { key: 'database', reserved: false },
    ]),
  );
  stub.on(VALUES, () => envelope(['billing', 'shop']));
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe('Metrics explorer (docs/15 §9.21)', () => {
  it('T-UI-136a without a query it asks nothing and says how to start', async () => {
    renderExplorer();
    expect(await screen.findByTestId('metrics-empty-choose', {}, FIND)).toBeInTheDocument();
    expect(stub.calls(QUERY)).toHaveLength(0);
  });

  it('T-UI-136b the URL queries are asked for the URL range; the chart and legend table show the series', async () => {
    stub.on(QUERY, () => envelope({ results: [result()] }, { source: 'raw' }));
    renderExplorer(`?${RANGE}&mq=${MQ}`);
    const rows = await screen.findAllByTestId('metric-legend-row', {}, FIND);
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent('db-a:5432');
    // Last is the latest non-null value; db B has only one point.
    expect(rows[1]).toHaveTextContent('3');
    const body = stub.calls(QUERY)[0]?.body as {
      from: string;
      to: string;
      queries: Record<string, unknown>[];
    };
    expect(body.from).toBe('2026-12-07T09:00:00.000Z');
    expect(body.to).toBe('2026-12-07T10:00:00.000Z');
    expect(body.queries).toEqual([
      {
        id: 'a',
        name: 'pg_connections',
        time_aggregation: 'avg',
        space_aggregation: 'sum',
        filters: { database: ['shop'] },
        group_by: ['db_instance'],
      },
    ]);
    expect(screen.getByTestId('metrics-query-a-filter-chip')).toHaveTextContent('database:shop');
    expect(screen.getByTestId('metrics-query-a-group-chip')).toHaveTextContent('db_instance');
  });

  it('T-UI-136c choosing a metric runs it and writes it to the URL; a second query is added', async () => {
    stub.on(QUERY, (request) => {
      const queries = (request.body as { queries: { id: string }[] }).queries;
      return envelope({ results: queries.map((q) => result({ id: q.id })) });
    });
    const router = renderExplorer();
    const user = userEvent.setup();
    await user.click(within(screen.getByTestId('metrics-query-a-name')).getByRole('combobox'));
    const option = await waitFor(() => {
      const found = [...document.querySelectorAll<HTMLElement>('.ant-select-item-option')].find(
        (node) => node.textContent.startsWith('pg_xact_commit'),
      );
      if (found === undefined) {
        throw new Error('option not shown');
      }
      return found;
    }, FIND);
    await user.click(option);
    await waitFor(() => {
      expect(stub.calls(QUERY).length).toBeGreaterThan(0);
    }, FIND);
    const last = stub.calls(QUERY).at(-1)?.body as { queries: { name: string }[] };
    expect(last.queries[0]?.name).toBe('pg_xact_commit');
    await waitFor(() => {
      expect(router.state.location.search).toContain('mq=');
    }, FIND);
    expect(decodeURIComponent(router.state.location.search)).toContain('"n":"pg_xact_commit"');
    fireEvent.click(screen.getByTestId('metrics-add-query'));
    expect(screen.getByTestId('metrics-query-b')).toBeInTheDocument();
    // An empty second query is not sent.
    expect((stub.calls(QUERY).at(-1)?.body as { queries: unknown[] }).queries).toHaveLength(1);
  });

  it('T-UI-136d a request error shows the error state with retry', async () => {
    stub.on(QUERY, () => errorBody(503, 'storage_unavailable'));
    renderExplorer(`?${RANGE}&mq=${MQ}`);
    expect(await screen.findByTestId('metrics-error', {}, FIND)).toBeInTheDocument();
    stub.on(QUERY, () => envelope({ results: [result()] }));
    fireEvent.click(
      within(screen.getByTestId('metrics-error')).getByRole('button', { name: /retry/i }),
    );
    expect(await screen.findAllByTestId('metric-legend-row', {}, FIND)).toHaveLength(2);
  });

  it('T-UI-136e one query error, cut groups and dropped points are said next to the chart', async () => {
    const two = encodeURIComponent(
      JSON.stringify([{ n: 'pg_connections' }, { n: 'pg_xact_commit', t: 'sum' }]),
    );
    stub.on(QUERY, () =>
      envelope({
        results: [
          result({
            truncated: true,
            warnings: [
              {
                code: 'series_dropped',
                reason: 'cap_entity',
                points: 3,
                last_at: '2026-12-07T09:59:00Z',
              },
            ],
          }),
          result({
            id: 'b',
            name: 'pg_xact_commit',
            kind: null,
            series: [],
            timestamps: [],
            error: {
              code: 'limit_exceeded',
              message: 'More than 5,000 series match; add filters',
              field: 'queries[1].filters',
              reason: 'too_many_series',
            },
          }),
        ],
      }),
    );
    renderExplorer(`?${RANGE}&mq=${two}`);
    expect(await screen.findByTestId('metric-results-error', {}, FIND)).toHaveTextContent(
      'Query b did not run',
    );
    expect(screen.getByTestId('metric-results-warning')).toHaveTextContent(
      '3 points of new series were dropped',
    );
    expect(screen.getByTestId('metric-results-truncated')).toHaveTextContent('first 2 groups');
    expect(screen.getAllByTestId('metric-legend-row')).toHaveLength(2);
  });

  it('T-UI-136f no visible series and an unreadable URL are said', async () => {
    stub.on(QUERY, () =>
      envelope({ results: [result({ kind: null, series: [], series_read: 0 })] }),
    );
    renderExplorer(`?${RANGE}&mq=${MQ}`);
    expect(await screen.findByTestId('metric-results-empty', {}, FIND)).toHaveTextContent(
      'No series of this metric is visible to you',
    );
    uninstallApiStub();
    stub = installApiStub();
    renderExplorer(`?${RANGE}&mq=${encodeURIComponent('[{"n":"Bad Name"}]')}`);
    expect(await screen.findByTestId('metrics-url-invalid', {}, FIND)).toBeInTheDocument();
  });

  it('T-UI-136g collected group values render as text (XSS seeds inert)', async () => {
    stub.on(QUERY, () =>
      envelope({
        results: [
          result({
            series: XSS_PAYLOADS.map((payload, i) => ({
              group: { db_instance: payload },
              values: [i, i + 1],
            })),
          }),
        ],
      }),
    );
    renderExplorer(`?${RANGE}&mq=${MQ}`);
    await screen.findAllByTestId('metric-legend-row', {}, FIND);
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
