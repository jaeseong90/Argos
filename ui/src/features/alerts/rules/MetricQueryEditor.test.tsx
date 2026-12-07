// SPDX-License-Identifier: Apache-2.0
//
// The metric query of the rule editor (ADR-0011 C-295 (3), docs/15 §9.9) under its route over the
// API stub: choosing the metric query hides the application target and shows the query fields;
// the metric name, filter keys, filter values and group-by keys come with suggestions from the
// metric catalog (collected text as text); the catalog failing leaves the fields usable; the save
// body carries the query; a saved rule shows its evaluation state; the preview draws one line per
// group and names the group of each firing; the rule list shows the queried metric with its state.
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import type { AlertRule } from '../../../api/alertRules';
import { untrusted } from '../../../api/untrusted';
import { XSS_PAYLOADS, xssFired } from '../../../components/testing/xssPayloads';

import { detailBody, RULE_ID, ruleBody, stubReads } from './testing/fixtures';

// uPlot reads matchMedia when it is imported (the preview chart): install the stand-ins first.
await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});
const { rulesApp } = await import('./testing/renderRules');

function renderRules(path: string) {
  const app = rulesApp(path);
  return { ...render(app.element), router: app.router, url: app.url };
}

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-292' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const PAYLOAD = XSS_PAYLOADS[0] ?? '<img src=x onerror="window.__xss=1">';

let stub: ApiStub;

function field(name: string): HTMLInputElement {
  return screen.getByTestId<HTMLInputElement>(`alert-rule-field-${name}`);
}

async function ready(): Promise<void> {
  const editor = await screen.findByTestId('alert-rule-editor', {}, FIND);
  await waitFor(() => {
    expect(editor).toHaveAttribute('data-state', 'ready');
  }, FIND);
}

function metricRule(overrides: Record<string, unknown> = {}): AlertRule {
  return {
    ...ruleBody({ name: untrusted('DB status') }),
    target: { app_id: null, env: null, type: 'metric', ids: [] },
    metric: 'metric_query',
    min_samples: 0,
    condition: { operator: '>=', warn: 1, critical: 2 },
    query: {
      name: 'argos_integration_status',
      filters: {},
      time_aggregation: 'last',
      space_aggregation: 'max',
      group_by: ['db_instance'],
    },
    evaluation: null,
    ...overrides,
  } as unknown as AlertRule;
}

function stubCatalog(): void {
  stub.on('GET /api/v1/metrics/names', () =>
    envelope([
      {
        name: 'argos_integration_status',
        kind: 'gauge',
        unit: '1',
        entity_kind: 'database',
        series_count: 4,
        dropped_points_24h: 0,
      },
      {
        name: PAYLOAD,
        kind: 'gauge',
        unit: null,
        entity_kind: 'database',
        series_count: 1,
        dropped_points_24h: 0,
      },
    ]),
  );
  stub.on('GET /api/v1/metrics/tag-keys', () =>
    envelope([
      { key: 'db_instance', reserved: true },
      { key: 'item', reserved: false },
    ]),
  );
  stub.on('GET /api/v1/metrics/tag-values', () =>
    envelope(['postgresql://db1:5432', 'mysql://db2:3306']),
  );
}

beforeEach(() => {
  stub = installApiStub();
  stubReads(stub);
  stubCatalog();
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

describe('metric query rule editor', () => {
  it('T-UI-140 choosing the metric query replaces the application target with the query fields', async () => {
    renderRules('/alerts/rules/new?app=1');
    await ready();
    expect(screen.queryByTestId('alert-rule-query')).toBeNull();
    fireEvent.change(field('metric'), { target: { value: 'metric_query' } });
    expect(await screen.findByTestId('alert-rule-query', {}, FIND)).toBeInTheDocument();
    expect(screen.queryByTestId('alert-rule-field-target_app')).toBeNull();
    expect(screen.queryByTestId('alert-rule-field-target_type')).toBeNull();
    for (const name of [
      'query_name',
      'query_time_aggregation',
      'query_space_aggregation',
      'query_filters',
      'query_group_by',
    ]) {
      expect(field(name)).toBeInTheDocument();
    }
    expect(field('window')).toHaveValue('5m');
    expect(field('min_samples')).toBeDisabled();
  });

  it('T-UI-141 suggests metric names, filter keys and values and group-by keys from the catalog as text', async () => {
    renderRules('/alerts/rules/new?app=1');
    await ready();
    fireEvent.change(field('metric'), { target: { value: 'metric_query' } });
    const name = await screen.findByTestId('alert-rule-field-query_name', {}, FIND);
    fireEvent.focus(name);
    const names = await screen.findByTestId('alert-rule-field-query_name-suggestions', {}, FIND);
    // A collected metric name renders as text (SEC-61).
    expect(within(names).getByText(PAYLOAD)).toBeInTheDocument();
    expect(names.querySelector('img')).toBeNull();
    expect(xssFired()).toBe(false);
    fireEvent.click(within(names).getByText('argos_integration_status'));
    expect(field('query_name')).toHaveValue('argos_integration_status');
    expect(await screen.findByTestId('alert-rule-query-metric-info', {}, FIND)).toHaveTextContent(
      '4',
    );
    // A filter: key and values from the catalog.
    fireEvent.click(screen.getByTestId('alert-rule-query-filter-add'));
    const key = screen.getByTestId('alert-rule-query-filter-key');
    fireEvent.focus(key);
    fireEvent.click(
      within(
        await screen.findByTestId('alert-rule-query-filter-key-suggestions', {}, FIND),
      ).getByText('item'),
    );
    expect(key).toHaveValue('item');
    const values = screen.getByTestId('alert-rule-query-filter-values-input');
    fireEvent.focus(values);
    fireEvent.click(
      within(
        await screen.findByTestId('alert-rule-query-filter-values-input-suggestions', {}, FIND),
      ).getByText('postgresql://db1:5432'),
    );
    expect(screen.getAllByTestId('alert-rule-query-filter-values-chip')).toHaveLength(1);
    // A typed value that the catalog does not list is accepted with Enter.
    fireEvent.change(values, { target: { value: 'connection' } });
    fireEvent.keyDown(values, { key: 'Enter' });
    expect(screen.getAllByTestId('alert-rule-query-filter-values-chip')).toHaveLength(2);
    // Group-by: a key from the catalog, at most 4.
    const groupBy = screen.getByTestId('alert-rule-field-query_group_by-input');
    fireEvent.focus(groupBy);
    fireEvent.click(
      within(
        await screen.findByTestId('alert-rule-field-query_group_by-input-suggestions', {}, FIND),
      ).getByText('db_instance'),
    );
    expect(screen.getAllByTestId('alert-rule-field-query_group_by-chip')).toHaveLength(1);
    // An invalid typed key is not added.
    fireEvent.change(groupBy, { target: { value: 'Bad Key' } });
    fireEvent.keyDown(groupBy, { key: 'Enter' });
    expect(screen.getAllByTestId('alert-rule-field-query_group_by-chip')).toHaveLength(1);
  });

  it('T-UI-141 the catalog failing leaves the fields usable and says suggestions are unavailable', async () => {
    stub.on('GET /api/v1/metrics/names', () => errorBody(503, 'storage_unavailable'));
    renderRules('/alerts/rules/new?app=1');
    await ready();
    fireEvent.change(field('metric'), { target: { value: 'metric_query' } });
    await waitFor(() => {
      expect(screen.getByTestId('alert-rule-query')).toHaveTextContent(
        'Suggestions are unavailable',
      );
    }, FIND);
    fireEvent.change(field('query_name'), { target: { value: 'db_connections_used' } });
    expect(field('query_name')).toHaveValue('db_connections_used');
  });

  it('T-UI-140 saves a metric query rule: target metric, the query, the thresholds as typed', async () => {
    stub.on('POST /api/v1/alerts/rules', () =>
      envelope(metricRule({ rule_id: 'new-rule-1' }), {}, 201),
    );
    stub.on('GET /api/v1/alerts/rules/new-rule-1', () =>
      envelope(detailBody({ rule: metricRule({ rule_id: 'new-rule-1' }) })),
    );
    const view = renderRules('/alerts/rules/new?app=1');
    await ready();
    fireEvent.change(field('name'), { target: { value: 'DB status' } });
    fireEvent.change(field('metric'), { target: { value: 'metric_query' } });
    fireEvent.change(await screen.findByTestId('alert-rule-field-query_name', {}, FIND), {
      target: { value: 'argos_integration_status' },
    });
    fireEvent.change(field('query_time_aggregation'), { target: { value: 'last' } });
    fireEvent.change(field('query_space_aggregation'), { target: { value: 'max' } });
    const groupBy = screen.getByTestId('alert-rule-field-query_group_by-input');
    fireEvent.change(groupBy, { target: { value: 'db_instance' } });
    fireEvent.keyDown(groupBy, { key: 'Enter' });
    fireEvent.change(field('operator'), { target: { value: '>=' } });
    fireEvent.change(field('warn'), { target: { value: '1' } });
    fireEvent.change(field('critical'), { target: { value: '2' } });
    fireEvent.click(screen.getByTestId('alert-rule-save'));
    await waitFor(() => {
      expect(view.url()).toBe('/alerts/rules/new-rule-1');
    }, FIND);
    const body = stub.calls('POST /api/v1/alerts/rules')[0]?.body as Record<string, unknown>;
    expect(body).toMatchObject({
      metric: 'metric_query',
      target: { type: 'metric', ids: [] },
      condition: { operator: '>=', warn: 1, critical: 2 },
      query: {
        name: 'argos_integration_status',
        filters: {},
        time_aggregation: 'last',
        space_aggregation: 'max',
        group_by: ['db_instance'],
      },
    });
    expect(body.target).not.toHaveProperty('app_id');
    expect(body).not.toHaveProperty('min_samples');
  });

  it('T-UI-144 a saved rule shows its evaluation state and message as text', async () => {
    stub.on(`GET /api/v1/alerts/rules/${RULE_ID}`, () =>
      envelope(
        detailBody({
          rule: metricRule({
            evaluation: {
              state: 'error',
              error_code: 'query_failed',
              message: `The metric store query failed ${PAYLOAD}`,
              groups: 3,
              alerting: 1,
              last_evaluated_at: '2026-12-07T01:00:00Z',
              last_attempt_at: '2026-12-07T01:05:00Z',
              duration_ms: 42,
              unit: '1',
            },
          }),
        }),
      ),
    );
    renderRules(`/alerts/rules/${RULE_ID}`);
    await ready();
    const notice = await screen.findByTestId('alert-rule-evaluation-notice', {}, FIND);
    expect(notice).toHaveAttribute('data-tone', 'error');
    expect(notice).toHaveTextContent('Evaluation error');
    expect(notice).toHaveTextContent('3 groups, 1 alerting');
    expect(notice).toHaveTextContent('query 42 ms');
    expect(notice.querySelector('img')).toBeNull();
    expect(xssFired()).toBe(false);
    expect(field('query_name')).toHaveValue('argos_integration_status');
  });

  it('T-UI-142 the preview draws the groups and names the group of each firing', async () => {
    stub.on('POST /api/v1/alerts/rules/preview', () =>
      envelope({
        firings: [
          {
            ts_start: '2026-12-06T10:00:00Z',
            ts_end: '2026-12-06T10:30:00Z',
            peak_value: 2,
            group: { db_instance: 'postgresql://db1:5432' },
          },
        ],
        count: 1,
        max_duration_s: 1800,
        step_s: 2040,
        series: { ts: ['2026-12-06T09:26:00Z', '2026-12-06T10:00:00Z'], value: [0, 2] },
        groups: [
          { group: { db_instance: 'postgresql://db1:5432' }, value: [0, 2], firings: 1 },
          { group: { db_instance: PAYLOAD }, value: [0, 0], firings: 0 },
        ],
        group_count: 30,
        groups_truncated: true,
        unit: '1',
      }),
    );
    stub.on(`GET /api/v1/alerts/rules/${RULE_ID}`, () =>
      envelope(detailBody({ rule: metricRule() })),
    );
    renderRules(`/alerts/rules/${RULE_ID}`);
    await ready();
    const groups = await screen.findByTestId('alert-rule-preview-groups', {}, { timeout: 10_000 });
    expect(groups).toHaveAttribute('data-value', '30');
    expect(screen.getByTestId('alert-rule-preview-groups-truncated')).toBeInTheDocument();
    const firing = screen.getByTestId('alert-rule-preview-firing');
    expect(firing).toHaveTextContent('db_instance=postgresql://db1:5432');
    expect(xssFired()).toBe(false);
    const request = stub.calls('POST /api/v1/alerts/rules/preview')[0]?.body as {
      rule: Record<string, unknown>;
    };
    expect(request.rule).toMatchObject({ metric: 'metric_query', target: { type: 'metric' } });
  });
});

describe('metric query rules in the list', () => {
  it('T-UI-144 the metric query group shows the queried metric, its group-by and evaluation state', async () => {
    stubReads(stub, [
      ruleBody(),
      metricRule({
        rule_id: '9c4d0000-0000-4000-8000-0000000000bb',
        evaluation: {
          state: 'no_series',
          error_code: null,
          message: 'No series',
          groups: 0,
          alerting: 0,
          last_evaluated_at: null,
          last_attempt_at: null,
          duration_ms: 3,
          unit: null,
        },
      }),
    ]);
    renderRules('/alerts/rules');
    const cell = await screen.findByTestId('alert-rule-query-cell', {}, FIND);
    expect(cell).toHaveTextContent('argos_integration_status');
    expect(cell).toHaveTextContent('per db_instance');
    const pill = within(cell).getByTestId('alert-rule-evaluation');
    expect(pill).toHaveAttribute('data-state', 'no_series');
    expect(pill).toHaveTextContent('No matching series');
    const toggles = screen.getAllByTestId('alert-rule-group-toggle').map((t) => t.dataset.group);
    expect(toggles).toContain('metric');
    expect(toggles.indexOf('metric')).toBeGreaterThan(toggles.indexOf('app:1:prod'));
  });
});
