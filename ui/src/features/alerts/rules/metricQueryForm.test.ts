// SPDX-License-Identifier: Apache-2.0
//
// The metric query of the rule form (ADR-0011 C-295 (3)): defaults, the form of a saved rule, the
// request body (target metric without application or environment, the query, no min_samples), the
// client checks that mirror RuleCodec, server details mapped back to the query fields, and the
// template difference of the query.
import { describe, expect, it } from 'vitest';

import type { AlertRule } from '../../../api/alertRules';

import {
  diffFromTemplate,
  emptyForm,
  errorOfReason,
  fieldOfDetail,
  formFromRule,
  toRequest,
  validateForm,
  type RuleForm,
} from './ruleForm';
import { ruleBody } from './testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-292' };

function metricForm(patch: Partial<RuleForm> = {}): RuleForm {
  return {
    ...emptyForm(null),
    name: 'db status',
    metric: 'metric_query',
    targetType: 'metric',
    window: '5m',
    for: '2m',
    operator: '>=',
    warn: '1',
    critical: '2',
    minSamples: '0',
    queryName: 'argos_integration_status',
    queryTimeAggregation: 'last',
    querySpaceAggregation: 'max',
    queryGroupBy: ['db_instance'],
    ...patch,
  };
}

const SAVED = {
  ...ruleBody(),
  target: { app_id: null, env: null, type: 'metric', ids: [] },
  metric: 'metric_query',
  min_samples: 0,
  query: {
    name: 'argos_integration_status',
    filters: { db_vendor: ['postgresql', 'mysql'] },
    time_aggregation: 'last',
    space_aggregation: 'max',
    group_by: ['db_instance'],
  },
} as unknown as AlertRule;

describe('metric query form', () => {
  it('T-UI-140a a new form has an empty query with avg over the window and across series', () => {
    const form = emptyForm(3);
    expect(form.queryName).toBe('');
    expect(form.queryFilters).toEqual([]);
    expect(form.queryTimeAggregation).toBe('avg');
    expect(form.querySpaceAggregation).toBe('avg');
    expect(form.queryGroupBy).toEqual([]);
  });

  it('T-UI-140a the form of a saved metric query rule carries its query and no application', () => {
    const form = formFromRule(SAVED);
    expect(form.targetType).toBe('metric');
    expect(form.appId).toBeNull();
    expect(form.queryName).toBe('argos_integration_status');
    expect(form.queryFilters).toEqual([{ key: 'db_vendor', values: ['postgresql', 'mysql'] }]);
    expect(form.queryTimeAggregation).toBe('last');
    expect(form.querySpaceAggregation).toBe('max');
    expect(form.queryGroupBy).toEqual(['db_instance']);
  });

  it('T-UI-140a the request: target metric without app or env, the query, no min_samples', () => {
    const body = toRequest(
      metricForm({
        appId: 3,
        env: 'prod',
        minSamples: '20',
        queryFilters: [
          { key: 'env', values: ['prod'] },
          { key: '', values: [] },
        ],
      }),
    );
    expect(body.target).toEqual({ type: 'metric', ids: [] });
    expect(body.metric).toBe('metric_query');
    expect(body.min_samples).toBeUndefined();
    expect(body.query).toEqual({
      name: 'argos_integration_status',
      filters: { env: ['prod'] },
      time_aggregation: 'last',
      space_aggregation: 'max',
      group_by: ['db_instance'],
    });
    expect(body.condition).toEqual({ operator: '>=', warn: 1, critical: 2 });
  });

  it('T-UI-140a a valid metric query rule has no client error; other rules send no query', () => {
    expect(validateForm(metricForm())).toEqual({});
    expect(toRequest({ ...emptyForm(1), name: 'x', warn: '5' }).query).toBeUndefined();
  });

  it('T-UI-140b client checks mirror the server: metric name, window ≥ 1m, filters, group-by, labels', () => {
    expect(validateForm(metricForm({ queryName: '' })).query_name).toBe('required');
    expect(validateForm(metricForm({ queryName: 'Bad-Name' })).query_name).toBe('queryName');
    expect(validateForm(metricForm({ window: '30s' })).window).toBe('outOfRange');
    expect(
      validateForm(metricForm({ queryFilters: [{ key: 'Bad', values: ['x'] }] })).query_filters,
    ).toBe('queryKey');
    expect(
      validateForm(metricForm({ queryFilters: [{ key: 'env', values: [] }] })).query_filters,
    ).toBe('queryValue');
    expect(
      validateForm(
        metricForm({
          queryFilters: [
            { key: 'env', values: ['a'] },
            { key: 'env', values: ['b'] },
          ],
        }),
      ).query_filters,
    ).toBe('queryDuplicateKey');
    expect(
      validateForm(metricForm({ queryFilters: [{ key: 'env', values: ['x'.repeat(257)] }] }))
        .query_filters,
    ).toBe('queryValue');
    const many = Array.from({ length: 21 }, (_, i) => ({ key: `k${String(i)}`, values: ['v'] }));
    expect(validateForm(metricForm({ queryFilters: many })).query_filters).toBe('tooMany');
    expect(
      validateForm(metricForm({ queryGroupBy: ['a', 'b', 'c', 'd', 'e'] })).query_group_by,
    ).toBe('tooMany');
    expect(validateForm(metricForm({ queryGroupBy: ['severity'] })).query_group_by).toBe(
      'groupByReserved',
    );
    expect(validateForm(metricForm({ queryGroupBy: ['env', 'env'] })).query_group_by).toBe(
      'groupByDuplicate',
    );
    expect(validateForm(metricForm({ labels: [{ key: 'db_instance', value: 'x' }] })).labels).toBe(
      'labelGroupBy',
    );
    expect(validateForm(metricForm({ onFireCapture: 'thread_dump' })).on_fire_capture).toBe(
      'notForTarget',
    );
  });

  it('T-UI-140b server details of the query land on its fields', () => {
    expect(fieldOfDetail('query')).toBe('query_name');
    expect(fieldOfDetail('query.name')).toBe('query_name');
    expect(fieldOfDetail('query.filters.env')).toBe('query_filters');
    expect(fieldOfDetail('query.filters')).toBe('query_filters');
    expect(fieldOfDetail('query.group_by')).toBe('query_group_by');
    expect(fieldOfDetail('query.time_aggregation')).toBe('query_time_aggregation');
    expect(fieldOfDetail('labels.db_instance')).toBe('labels');
    expect(errorOfReason('conflicts_with_group_by')).toBe('labelGroupBy');
    expect(errorOfReason('reserved_label')).toBe('groupByReserved');
    expect(errorOfReason('invalid_value')).toBe('queryValue');
  });

  it('T-UI-140c the template difference compares the query (filter order does not matter)', () => {
    const defaults = {
      ...SAVED,
      query: {
        name: 'argos_integration_status',
        filters: {},
        time_aggregation: 'last',
        space_aggregation: 'max',
        group_by: ['db_instance'],
      },
    } as unknown as Parameters<typeof diffFromTemplate>[1];
    const same = formFromRule(defaults);
    expect(diffFromTemplate(same, defaults)).not.toContain('query');
    expect(diffFromTemplate({ ...same, queryGroupBy: ['env'] }, defaults)).toContain('query');
  });
});
