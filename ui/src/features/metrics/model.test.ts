// SPDX-License-Identifier: Apache-2.0
//
// T-UI-135 (docs/15 §9.21, ADR-0011 C-295 (2)): the metric query model checks the API limits before
// a request, writes and reads the explorer's URL strictly (an invalid value falls back to an empty
// explorer), and computes legend values without counting missing steps as 0.
// Requirements (test/README.md §5): { type: 'req', description: 'C-290' }
import { describe, expect, it } from 'vitest';

import type { MetricQueryResult } from '../../api/metrics';
import { untrusted } from '../../api/untrusted';

import {
  chartUnit,
  emptySpec,
  legendValues,
  MAX_CHART_LINES,
  readUrlQueries,
  seriesLabel,
  specProblem,
  toRequestItem,
  withFilter,
  withoutFilter,
  writeUrlQueries,
  type MetricQuerySpec,
} from './model';
import { chartLines, dropKey, sharedGrid } from './results';

export const REQ = { type: 'req', description: 'C-290' };

const SPEC: MetricQuerySpec = {
  name: 'pg_connections',
  filters: { env: ['prod'], database: ['shop', 'billing'] },
  time: 'max',
  space: 'sum',
  groupBy: ['db_instance'],
};

function result(overrides: Partial<MetricQueryResult> = {}): MetricQueryResult {
  return {
    id: 'a',
    name: untrusted('pg_connections'),
    kind: 'gauge',
    unit: '1',
    source: 'raw',
    step_seconds: 60,
    timestamps: ['2026-12-07T10:00:00Z', '2026-12-07T10:01:00Z'],
    series: [{ group: {}, values: [1, null] }],
    truncated: false,
    series_read: 1,
    warnings: [],
    error: null,
    ...overrides,
  };
}

describe('metric query model', () => {
  it('T-UI-135a checks the limits of POST /metrics/query before a request', () => {
    expect(specProblem(SPEC)).toBeNull();
    expect(specProblem(emptySpec())).toBe('name');
    expect(specProblem({ ...SPEC, name: 'Bad Name' })).toBe('name');
    expect(specProblem({ ...SPEC, filters: { Bad: ['x'] } })).toBe('filterKeys');
    const keys = Object.fromEntries(Array.from({ length: 21 }, (_, i) => [`k${String(i)}`, ['v']]));
    expect(specProblem({ ...SPEC, filters: keys })).toBe('filterKeys');
    expect(specProblem({ ...SPEC, filters: { db: [] } })).toBe('filterValues');
    expect(specProblem({ ...SPEC, filters: { db: Array.from({ length: 33 }, () => 'v') } })).toBe(
      'filterValues',
    );
    expect(specProblem({ ...SPEC, groupBy: ['a', 'b', 'c', 'd', 'e'] })).toBe('groupBy');
    expect(specProblem({ ...SPEC, groupBy: ['a', 'a'] })).toBe('groupBy');
    expect(specProblem({ ...SPEC, time: 'max' }, 'counter')).toBe('counterAggregation');
    expect(specProblem({ ...SPEC, time: 'sum' }, 'counter')).toBeNull();
  });

  it('T-UI-135a builds the request item, leaving out empty filters and group-by', () => {
    expect(toRequestItem(SPEC, 'a')).toEqual({
      id: 'a',
      name: 'pg_connections',
      time_aggregation: 'max',
      space_aggregation: 'sum',
      filters: { env: ['prod'], database: ['shop', 'billing'] },
      group_by: ['db_instance'],
    });
    expect(toRequestItem({ ...emptySpec(), name: 'x' }, 'b')).toEqual({
      id: 'b',
      name: 'x',
      time_aggregation: 'avg',
      space_aggregation: 'avg',
    });
  });

  it('T-UI-135a adds and removes filter values within the limits', () => {
    let spec = withFilter(emptySpec(), 'database', 'shop');
    spec = withFilter(spec, 'database', 'shop');
    expect(spec.filters).toEqual({ database: ['shop'] });
    spec = withFilter(spec, 'database', 'billing');
    expect(spec.filters.database).toEqual(['shop', 'billing']);
    spec = withoutFilter(withoutFilter(spec, 'database', 'shop'), 'database', 'billing');
    expect(spec.filters).toEqual({});
    let full = emptySpec();
    for (let i = 0; i < 20; i += 1) {
      full = withFilter(full, `k${String(i)}`, 'v');
    }
    expect(Object.keys(withFilter(full, 'k20', 'v').filters)).toHaveLength(20);
  });

  it('T-UI-135b writes the URL form and reads it back; invalid or oversized values give null', () => {
    const text = writeUrlQueries([SPEC, emptySpec(), { ...emptySpec(), name: 'host_load' }]);
    expect(text).toBeDefined();
    const back = readUrlQueries(text);
    expect(back).toEqual([SPEC, { ...emptySpec(), name: 'host_load' }]);
    expect(writeUrlQueries([emptySpec()])).toBeUndefined();
    expect(readUrlQueries(undefined)).toBeNull();
    expect(readUrlQueries('not json')).toBeNull();
    expect(readUrlQueries('[]')).toBeNull();
    expect(readUrlQueries('[{"n":"Bad Name"}]')).toBeNull();
    expect(readUrlQueries('[{"n":"x","extra":1}]')).toBeNull();
    expect(readUrlQueries('[{"n":"x","g":["a","a"]}]')).toBeNull();
    expect(readUrlQueries('[{"n":"x","t":"count"}]')).toBeNull();
    expect(
      readUrlQueries(`[${Array.from({ length: 5 }, () => '{"n":"x"}').join(',')}]`),
    ).toBeNull();
    const long = {
      ...SPEC,
      filters: {
        database: Array.from({ length: 32 }, (_, i) => `db${'x'.repeat(40)}${String(i)}`),
      },
    };
    expect(writeUrlQueries([long])).toBeUndefined();
  });

  it('T-UI-135c legend values skip steps without points (never 0) and name series by group', () => {
    expect(legendValues([null, 2, 4, null])).toEqual({ last: 4, avg: 3, min: 2, max: 4 });
    expect(legendValues([null, null])).toEqual({ last: null, avg: null, min: null, max: null });
    expect(seriesLabel({ db_instance: 'db:5432', database: '' }, 'x')).toBe(
      'db_instance:db:5432, database:—',
    );
    expect(seriesLabel({}, 'pg_connections')).toBe('pg_connections');
  });

  it('T-UI-135c chart lines align to the shared grid, prefix the query label and stop at 20', () => {
    const many = result({
      series: Array.from({ length: 25 }, (_, i) => ({
        group: { db: untrusted(`d${String(i)}`) },
        values: [i, i + 1],
      })),
    });
    const other = result({
      id: 'b',
      timestamps: ['2026-12-07T10:01:00Z'],
      series: [{ group: {}, values: [7] }],
    });
    const failed = result({
      id: 'c',
      error: {
        code: 'limit_exceeded',
        message: 'x',
        field: 'queries[2].filters',
        reason: 'too_many_series',
      },
    });
    const grid = sharedGrid([failed, other, many]);
    expect(grid).toEqual([Date.parse('2026-12-07T10:01:00Z')]);
    const twoGrid = sharedGrid([many]);
    const { lines, total } = chartLines([other, many, failed], { a: 'a', b: 'b' }, 'area', twoGrid);
    expect(total).toBe(26);
    expect(lines).toHaveLength(MAX_CHART_LINES);
    expect(lines[0]?.series.label).toBe('b · pg_connections');
    expect(lines[0]?.series.values).toEqual([null, 7]);
    expect(lines[0]?.series.kind).toBe('area');
    expect(lines[1]?.series.label).toBe('a · db:d0');
    expect(dropKey('cap_entity')).toBe('cap');
    expect(dropKey('name_limit')).toBe('cap');
    expect(dropKey('kind_conflict')).toBe('kind');
    expect(dropKey('invalid_label')).toBe('invalid');
    expect(dropKey('write_failed')).toBe('write');
    expect(dropKey('store_unavailable')).toBe('unavailable');
  });

  it('T-UI-135c charts the units the server names, network rates and percentages included', () => {
    expect(chartUnit('bytes')).toBe('bytes');
    expect(chartUnit('percent')).toBe('percent');
    expect(chartUnit('bits_per_second')).toBe('bitsPerSecond');
    expect(chartUnit('bytes_per_second')).toBe('bytesPerSecond');
    expect(chartUnit(null)).toBe('none');
    expect(chartUnit('furlongs')).toBe('none');
  });
});
