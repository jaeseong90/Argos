// SPDX-License-Identifier: Apache-2.0
//
// T-UI-137 (docs/15 §9.14, §9.21; ADR-0011 C-295 (2)): the dashboard's metric query widget. Its
// definition parses strictly like the server's rules (DashboardDefinitions.java metric_query), the
// widget asks POST /metrics/query its queries for the dashboard's range and draws the series, says
// a query error and dropped points in the widget, and the panel builds a stored query from the
// editor without the defaults.
// Requirements (test/README.md §5): { type: 'req', description: 'C-290' }
import { render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import { findInjectedMarkup, xssFired } from '../../components/testing/xssPayloads';

import { parseDefinition, serializeDefinition } from './definition';
import { contentProblem, defaultContent } from './WidgetPanel';
import { specOfWidgetQuery, widgetQueryOfSpec } from './widgets/MetricQueryWidget';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});
const { appsBody, DASHBOARD_ID, dashboardBody, dashboardsApp } =
  await import('./testing/renderDashboards');

export const REQ = { type: 'req', description: 'C-290' };

const FIND = { timeout: 5000 };
const GET = `GET /api/v1/dashboards/${DASHBOARD_ID}`;
const QUERY = 'POST /api/v1/metrics/query';

let stub: ApiStub;

function definition(options: Record<string, unknown>) {
  return {
    version: 1,
    variables: { apps: [3], env: null, instance: null },
    widgets: [
      {
        id: 'm1',
        type: 'metric_query',
        title: 'Connections',
        x: 0,
        y: 0,
        w: 6,
        h: 2,
        options,
      },
    ],
  };
}

const OPTIONS = {
  display: 'area',
  queries: [
    {
      name: 'pg_connections',
      filters: { env: ['prod'] },
      space_aggregation: 'sum',
      group_by: ['db_instance'],
    },
    { name: 'pg_xact_commit', time_aggregation: 'sum' },
  ],
};

beforeEach(() => {
  stub = installApiStub();
  stub.on('GET /api/v1/apps', () => envelope(appsBody()));
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe('metric query widget (docs/15 §9.21)', () => {
  it('T-UI-137a the definition parses strictly and serializes as given', () => {
    const parsed = parseDefinition(definition(OPTIONS));
    if (parsed === null) {
      throw new Error('the definition did not parse');
    }
    expect(serializeDefinition(parsed).widgets).toEqual(definition(OPTIONS).widgets);
    for (const bad of [
      { queries: [] },
      { queries: [{ name: 'Bad Name' }] },
      { queries: [{ name: 'x', extra: 1 }] },
      { queries: [{ name: 'x', time_aggregation: 'count' }] },
      { queries: [{ name: 'x', group_by: ['a', 'b', 'c', 'd', 'e'] }] },
      { queries: [{ name: 'x', filters: { db: [] } }] },
      { queries: [{ name: 'x' }], display: 'pie' },
      { queries: Array.from({ length: 5 }, () => ({ name: 'x' })) },
    ]) {
      expect(parseDefinition(definition(bad)), JSON.stringify(bad)).toBeNull();
    }
  });

  it('T-UI-137b the panel: a new widget needs a metric; stored queries leave defaults out', () => {
    const fresh = defaultContent('metric_query');
    expect(contentProblem(fresh)).toBe('metricQuery');
    const spec = { ...specOfWidgetQuery({ name: 'pg_connections' }), groupBy: ['db_instance'] };
    expect(widgetQueryOfSpec(spec)).toEqual({ name: 'pg_connections', group_by: ['db_instance'] });
    expect(
      contentProblem({
        type: 'metric_query',
        title: '',
        options: { queries: [widgetQueryOfSpec(spec)], display: 'line' },
      }),
    ).toBeNull();
  });

  it('T-UI-137c the widget asks its queries for the dashboard range and draws the series; a query error and drops are said', async () => {
    stub.on(GET, () =>
      envelope(dashboardBody({ definition: definition(OPTIONS), widget_count: 1 })),
    );
    stub.on(QUERY, () =>
      envelope(
        {
          results: [
            {
              id: 'a',
              name: 'pg_connections',
              kind: 'gauge',
              unit: '1',
              source: 'raw',
              step_seconds: 60,
              timestamps: ['2026-12-02T00:00:00Z', '2026-12-02T00:01:00Z'],
              series: [
                {
                  group: { db_instance: '<img src=x onerror="window.__xss=1">' },
                  values: [5, 6],
                },
              ],
              truncated: false,
              series_read: 2,
              warnings: [
                {
                  code: 'series_dropped',
                  reason: 'cap_name',
                  points: 1,
                  last_at: '2026-12-02T00:00:30Z',
                },
              ],
              error: null,
            },
            {
              id: 'b',
              name: 'pg_xact_commit',
              kind: null,
              unit: null,
              source: null,
              step_seconds: 0,
              timestamps: [],
              series: [],
              truncated: false,
              series_read: 0,
              warnings: [],
              error: {
                code: 'invalid_request',
                message: 'A counter takes the time aggregation sum or avg',
                field: 'queries[1].time_aggregation',
                reason: 'gauge_only',
              },
            },
          ],
        },
        { source: 'raw' },
      ),
    );
    const app = dashboardsApp(`/dashboards/${DASHBOARD_ID}`);
    render(app.element);
    const widget = await screen.findByTestId('cdash-widget-metric', {}, FIND);
    await waitFor(() => {
      expect(stub.calls(QUERY).length).toBeGreaterThan(0);
    }, FIND);
    const body = stub.calls(QUERY)[0]?.body as { queries: Record<string, unknown>[] };
    expect(body.queries).toEqual([
      {
        id: 'a',
        name: 'pg_connections',
        time_aggregation: 'avg',
        space_aggregation: 'sum',
        filters: { env: ['prod'] },
        group_by: ['db_instance'],
      },
      { id: 'b', name: 'pg_xact_commit', time_aggregation: 'sum', space_aggregation: 'avg' },
    ]);
    expect(within(widget).getByTestId('cdash-widget-metric-results-error')).toHaveTextContent(
      'Query b did not run',
    );
    expect(within(widget).getByTestId('cdash-widget-metric-results-warning')).toHaveTextContent(
      '1 point of new series was dropped',
    );
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
