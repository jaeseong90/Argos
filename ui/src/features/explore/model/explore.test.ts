// SPDX-License-Identifier: Apache-2.0
//
// T-UI-070: the transaction explorer's model (docs/15 §9.13, ADR-0010 C-265 (2)): the summary request
// of the conditions with and without a selection and without a facet's own field, nearest-rank
// percentiles read exactly from the slowest-first rows (or the dash), the error count from complete
// summary groups or a complete list, the composition of a row and the time-weighted average (cut to
// the response time), grouping by instance and by error class, condition toggles within the 20-
// condition limit, response-time ranges, cell include/exclude, the facets (service / instance groups
// from the summaries without their own conditions, status from the error count, HTTP and error
// class), chip names, the explorer links (XLog selection, service hub, SQL) within 2 KB, and the
// saved views (no user id or remote IP condition kept, replace by name, bounded, broken storage
// reads as none).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }, { type: 'req', description: 'SEC-40' }, { type: 'req', description: 'F-U14' }
import { afterEach, describe, expect, it } from 'vitest';

import type { XlogSummary } from '../../../api/transactionSearch';
import { untrusted } from '../../../api/untrusted';
import {
  defaultState,
  FILTER_MAX,
  parseUrl,
  XLogQ,
  type Filter,
  type XLogState,
} from '../../../state/urlState';

import {
  averageComposition,
  conditionsAfterCellFilter,
  errorCount,
  exploreSummaryCall,
  groupRows,
  matchPercentile,
  percentileFromRows,
  rowComposition,
  toggleCondition,
  withElapsedRange,
  type ExploreRow,
} from './explore';
import { conditionNames, facetGroups, nameOf } from './facets';
import { exploreHref, slowRequestsHref, sqlTransactionsHref } from './links';
import {
  readViews,
  viewHref,
  viewQuery,
  viewsOf,
  VIEWS_MAX,
  withoutView,
  withView,
  writeViews,
} from './views';

const FROM = Date.parse('2026-11-14T00:00:00.000Z');
const TO = Date.parse('2026-11-14T01:00:00.000Z');

function row(i: number, partial: Partial<ExploreRow> = {}): ExploreRow {
  return {
    tx_id: `73120000000000${String(1000 + i)}`,
    ts: new Date(FROM + i * 1000).toISOString(),
    service: untrusted('POST /api/orders/{id}/checkout'),
    service_id: '17',
    elapsed_ms: 1000,
    http_status: 200,
    error: false,
    error_class: null,
    error_class_id: null,
    instance: untrusted(`order-${String(i % 2)}`),
    instance_id: 10 + (i % 2),
    sql_count: 1,
    sql_time_ms: 0,
    ext_count: 0,
    ext_time_ms: 0,
    user_id: null,
    user_id_mode: 'off',
    has_profile: true,
    kind: 'HTTP',
    version: untrusted('1.4.2'),
    version_id: '33',
    ...partial,
  };
}

function summary(partial: Partial<XlogSummary> = {}): XlogSummary {
  return {
    count: 4,
    by_service: [
      {
        service_id: '17',
        name: untrusted('POST /checkout'),
        count: 3,
        avg_ms: 10,
        max_ms: 20,
        errors: 1,
      },
      { service_id: '18', name: untrusted('GET /cart'), count: 1, avg_ms: 5, max_ms: 5, errors: 0 },
    ],
    by_instance: [
      { instance_id: 10, name: untrusted('order-0'), count: 3, avg_ms: 10, max_ms: 20, errors: 2 },
      { instance_id: 11, name: untrusted('order-1'), count: 1, avg_ms: 5, max_ms: 5, errors: 0 },
    ],
    by_status: [
      { http_status: 200, count: 2, errors: 0 },
      { http_status: 500, count: 2, errors: 2 },
    ],
    by_error_class: [{ error_class_id: '901', name: untrusted('IllegalStateException'), count: 2 }],
    p50_ms: 8,
    p95_ms: 20,
    percentiles_estimated: false,
    ...partial,
  };
}

const f = (field: string, value: string, op: Filter['op'] = 'eq'): Filter => ({
  field,
  op,
  value: untrusted(value),
});

describe('T-UI-070 summary request of the conditions (docs/14 §4.5)', () => {
  const query = {
    time: { kind: 'absolute' as const, from: FROM, to: TO },
    kind: 'HTTP' as const,
    filters: [
      f('service', '17'),
      f('instance', '10'),
      f('elapsed_ms', '1000', 'gte'),
      f('status', '500'),
    ],
  };

  it('uses the whole range without a selection and reports what it cannot apply', () => {
    const call = exploreSummaryCall(3, query);
    expect(call.body).toEqual({
      from: '2026-11-14T00:00:00.000Z',
      to: '2026-11-14T01:00:00.000Z',
      kind: 'HTTP',
      min_ms: 1000,
      service: ['17'],
      instance: [10],
    });
    expect(call.unapplied.map((u) => u.filter.field)).toEqual(['status']);
    expect(call.empty).toBe(false);
  });

  it('leaves out a facet field for its own facet, and bounds by the selection', () => {
    const sel = { tsFrom: FROM + 1000, tsTo: FROM + 2000, msMin: 500, msMax: 3000 };
    const call = exploreSummaryCall(3, { ...query, sel }, 'service');
    expect(call.body.service).toBeUndefined();
    expect(call.body.instance).toEqual([10]);
    expect(call.body.min_ms).toBe(1000);
    expect(call.body.max_ms).toBe(3000);
    expect(call.body.to).toBe(new Date(FROM + 2001).toISOString());
  });
});

describe('T-UI-070 summary figures', () => {
  // 1,000 slowest rows of 10,000 matches: 10,000 ms down to 9,001... with step 1.
  const rows = Array.from({ length: 1000 }, (_, i) => row(i, { elapsed_ms: 10_000 - i }));

  it('p95 is exact from the slowest rows when its rank is among them; p50 is not', () => {
    // Nearest rank 9,500 of 10,000 = the 501st largest = 10,000 − 500.
    expect(percentileFromRows(rows, 10_000, 0.95, 'elapsed_ms:desc')).toBe(9500);
    expect(percentileFromRows(rows, 10_000, 0.5, 'elapsed_ms:desc')).toBeNull();
    expect(percentileFromRows(rows, 30_000, 0.95, 'elapsed_ms:desc')).toBeNull();
    // Latest first: only a complete list says anything.
    expect(percentileFromRows(rows, 10_000, 0.95, 'ts:desc')).toBeNull();
  });

  it('a complete list gives every percentile, in any order', () => {
    const small = [
      row(1, { elapsed_ms: 30 }),
      row(2, { elapsed_ms: 10 }),
      row(3, { elapsed_ms: 20 }),
    ];
    expect(percentileFromRows(small, 3, 0.5, 'ts:desc')).toBe(20);
    expect(percentileFromRows(small, 3, 0.95, 'ts:desc')).toBe(30);
    expect(percentileFromRows([], 0, 0.5, 'elapsed_ms:desc')).toBeNull();
    expect(percentileFromRows(small, null, 0.5, 'elapsed_ms:desc')).toBeNull();
  });

  it('beyond the rows, the percentiles come from a summary of the same transactions (C-270)', () => {
    const big = summary({ count: 30_000, p50_ms: 120, p95_ms: 900 });
    // p95 of 10,000 matches is among the slowest rows: exact from them, not the summary.
    expect(
      matchPercentile({ rows, total: 10_000, summary: big, sort: 'elapsed_ms:desc', p: 0.95 }),
    ).toEqual({ value: 9500, estimated: false });
    // 30,000 matches: the rows do not reach either rank; the summary counted the same 30,000.
    expect(
      matchPercentile({ rows, total: 30_000, summary: big, sort: 'elapsed_ms:desc', p: 0.5 }),
    ).toEqual({ value: 120, estimated: false });
    expect(
      matchPercentile({ rows, total: 30_000, summary: big, sort: 'elapsed_ms:desc', p: 0.95 }),
    ).toEqual({ value: 900, estimated: false });
    // A t-digest estimate keeps its mark.
    const estimated = summary({ count: 3_000_000, p50_ms: 110, percentiles_estimated: true });
    expect(
      matchPercentile({
        rows,
        total: 3_000_000,
        summary: estimated,
        sort: 'elapsed_ms:desc',
        p: 0.5,
      }),
    ).toEqual({ value: 110, estimated: true });
    // The summary counted other transactions (an unapplied condition), or has no value: unknown.
    expect(
      matchPercentile({ rows, total: 29_000, summary: big, sort: 'elapsed_ms:desc', p: 0.5 }),
    ).toEqual({ value: null, estimated: false });
    expect(
      matchPercentile({
        rows,
        total: 30_000,
        summary: summary({ count: 30_000, p50_ms: null }),
        sort: 'elapsed_ms:desc',
        p: 0.5,
      }),
    ).toEqual({ value: null, estimated: false });
  });

  it('the nearest rank uses integer arithmetic (no float error in 0.95 x n)', () => {
    // 60 matches: rank ceil(0.95 x 60) = 57, the 57th smallest of 1..60.
    const all = Array.from({ length: 60 }, (_, i) => row(i, { elapsed_ms: 60 - i }));
    expect(percentileFromRows(all, 60, 0.95, 'elapsed_ms:desc')).toBe(57);
    expect(percentileFromRows(all, 60, 0.5, 'elapsed_ms:desc')).toBe(30);
  });

  it('errors come from complete summary groups, an error condition, or a complete list', () => {
    const base = summary();
    // by_instance covers all 4 matches: 2 errors.
    expect(errorCount({ rows: [], total: 4, summary: base, filters: [] })).toBe(2);
    // The summary counted other transactions (an unapplied condition): not usable.
    expect(errorCount({ rows: [], total: 3, summary: base, filters: [] })).toBeNull();
    expect(errorCount({ rows: [], total: 9, summary: null, filters: [f('error', 'true')] })).toBe(
      9,
    );
    expect(errorCount({ rows: [], total: 9, summary: null, filters: [f('error', 'false')] })).toBe(
      0,
    );
    const list = [row(1, { error: true }), row(2)];
    expect(errorCount({ rows: list, total: 2, summary: null, filters: [] })).toBe(1);
    expect(errorCount({ rows: list, total: 5, summary: null, filters: [] })).toBeNull();
    // No group list adds up to the count (top 10 of many): not determined.
    const partial = summary({
      count: 100,
      by_instance: [{ instance_id: 1, name: null, count: 60, avg_ms: 1, max_ms: 1, errors: 3 }],
      by_service: [],
      by_status: [],
    });
    expect(errorCount({ rows: [], total: 100, summary: partial, filters: [] })).toBeNull();
  });

  it('the composition of a row is cut to its response time; the average is time-weighted', () => {
    const parts = rowComposition(row(1, { elapsed_ms: 100, sql_time_ms: 80, ext_time_ms: 50 }));
    expect(parts.map((p) => [p.key, p.ms])).toEqual([
      ['sql', 80],
      ['ext', 20],
    ]);
    const average = averageComposition([
      row(1, { elapsed_ms: 1000, sql_time_ms: 500, ext_time_ms: 0 }),
      row(2, { elapsed_ms: 3000, sql_time_ms: 0, ext_time_ms: 1500 }),
    ]);
    expect(average?.map((p) => [p.key, p.share])).toEqual([
      ['sql', 0.125],
      ['ext', 0.375],
      ['rest', 0.5],
    ]);
    expect(averageComposition([])).toBeNull();
  });
});

describe('T-UI-070 grouping (list / by instance / by error)', () => {
  it('groups by instance, largest first, with count, errors, average and longest', () => {
    const rows = [
      row(0, { elapsed_ms: 100, error: true }),
      row(1, { elapsed_ms: 300 }),
      row(2, { elapsed_ms: 200 }),
      row(4, { elapsed_ms: 400 }),
    ];
    const groups = groupRows(rows, 'instance');
    expect(groups.map((g) => [g.key, g.count, g.errors, g.avgMs, g.maxMs])).toEqual([
      ['i10', 3, 1, 700 / 3, 400],
      ['i11', 1, 0, 300, 300],
    ]);
    expect(groups[0]?.filter).toEqual(f('instance', '10'));
    // Rows keep the list order inside a group.
    expect(groups[0]?.rows.map((r) => r.elapsed_ms)).toEqual([100, 200, 400]);
  });

  it('groups by error class with "no error" last and an unnamed class without a condition', () => {
    const rows = [
      row(0),
      row(1, { error: true, error_class_id: '901', error_class: untrusted('A') }),
      row(2, { error: true, error_class_id: null, error_class: null }),
      row(3),
      row(5),
    ];
    const groups = groupRows(rows, 'error');
    expect(groups.map((g) => g.key)).toEqual(['e901', 'unknown', 'none']);
    expect(groups[0]?.filter).toEqual(f('error_class', '901'));
    expect(groups[1]?.filter).toBeNull();
    expect(groups[2]?.noError).toBe(true);
    expect(groups[2]?.filter).toEqual(f('error', 'false'));
  });
});

describe('T-UI-070 conditions', () => {
  it('toggles a value, replaces a single-valued one and keeps the 20-condition limit', () => {
    const added = toggleCondition([f('service', '17')], 'instance', '10');
    expect(added).toEqual([f('service', '17'), f('instance', '10')]);
    expect(toggleCondition(added ?? [], 'instance', '10')).toEqual([f('service', '17')]);
    expect(toggleCondition([f('error', 'true')], 'error', 'false', true)).toEqual([
      f('error', 'false'),
    ]);
    const full = Array.from({ length: FILTER_MAX }, (_, i) => f('status', String(200 + i)));
    expect(toggleCondition(full, 'status', '599')).toBeNull();
  });

  it('a response-time range replaces the earlier one and refuses a bad range', () => {
    const next = withElapsedRange([f('elapsed_ms', '5', 'gte'), f('service', '17')], 1000, 5000);
    expect(next).toEqual([
      f('service', '17'),
      f('elapsed_ms', '1000', 'gte'),
      f('elapsed_ms', '5000', 'lte'),
    ]);
    expect(withElapsedRange([], 2000, 1000)).toBeNull();
    expect(withElapsedRange([], 1.5, null)).toBeNull();
    expect(withElapsedRange([f('elapsed_ms', '5', 'gte')], null, null)).toEqual([]);
  });

  it('a cell include adds an eq condition, an exclude a ne condition', () => {
    expect(conditionsAfterCellFilter([], { field: 'instance', op: 'eq', value: '10' })).toEqual([
      f('instance', '10'),
    ]);
    expect(conditionsAfterCellFilter([], { field: 'status', op: 'ne', value: '200' })).toEqual([
      f('status', '200', 'ne'),
    ]);
  });
});

describe('T-UI-070 facets (docs/15 §9.13 "패싯 패널")', () => {
  it('builds status, service, instance, HTTP and error class groups with shares and checks', () => {
    const base = summary();
    const groups = facetGroups({
      base,
      withoutService: summary({ count: 8 }),
      withoutInstance: base,
      errors: 2,
      total: 4,
      filters: [f('instance', '10')],
    });
    expect(groups.map((g) => g.id)).toEqual([
      'status',
      'service',
      'instance',
      'http',
      'error_class',
    ]);
    const status = groups[0];
    expect(status?.rows.map((r) => [r.labelKey, r.count, r.share])).toEqual([
      ['errors', 2, 0.5],
      ['ok', 2, 0.5],
    ]);
    // The service shares are of the summary without the service condition.
    expect(groups[1]?.rows[0]).toMatchObject({ field: 'service', value: '17', share: 3 / 8 });
    expect(groups[2]?.rows.map((r) => [r.value, r.checked])).toEqual([
      ['10', true],
      ['11', false],
    ]);
    expect(groups[3]?.rows.map((r) => [r.value, r.error])).toEqual([
      ['200', false],
      ['500', true],
    ]);
    expect(groups[4]?.rows[0]).toMatchObject({ field: 'error_class', value: '901', share: 1 });
  });

  it('no status group without a known error count; a status 0 group is not a condition', () => {
    const groups = facetGroups({
      base: summary({ by_status: [{ http_status: 0, count: 4, errors: 0 }] }),
      withoutService: null,
      withoutInstance: null,
      errors: null,
      total: 4,
      filters: [],
    });
    expect(groups.map((g) => g.id)).toEqual(['http', 'error_class']);
    expect(groups[0]?.rows[0]).toMatchObject({ labelKey: 'noHttp', field: null, value: null });
  });

  it('names condition keys from the summaries and rows', () => {
    const names = conditionNames(
      [summary()],
      [row(1, { service_id: '99', service: untrusted('X') })],
    );
    expect(nameOf(names, 'service', '17')).toBe('POST /checkout');
    expect(nameOf(names, 'service', '99')).toBe('X');
    expect(nameOf(names, 'instance', '11')).toBe('order-1');
    expect(nameOf(names, 'error_class', '901')).toBe('IllegalStateException');
    expect(nameOf(names, 'status', '500')).toBeNull();
  });
});

describe('T-UI-070 explorer links (XLog selection, service hub, SQL)', () => {
  it('carries the XLog query without its view keys and stays parseable', () => {
    const href = exploreHref(3, {
      time: { kind: 'absolute', from: FROM, to: TO },
      kind: 'ALL',
      live: true,
      filters: [f('service', '17')],
      sel: { tsFrom: FROM, tsTo: TO - 1, msMin: 0, msMax: 5000 },
      sort: 'ts:desc',
    });
    const [path, search = ''] = href.split('?');
    expect(path).toBe('/apps/3/explore');
    const parsed = parseUrl(XLogQ, search);
    expect(parsed.issues).toEqual([]);
    expect(parsed.state.live).toBe(false);
    expect(parsed.state.kind).toBe('ALL');
    expect(parsed.state.filters).toEqual([f('service', '17')]);
    expect(parsed.state.sel).toEqual({ tsFrom: FROM, tsTo: TO - 1, msMin: 0, msMax: 5000 });
    expect(parsed.state.sort).toBe('ts:desc');
  });

  it('"explore slow requests" is the service with a response time of 1 s or more', () => {
    const params = new URLSearchParams(slowRequestsHref(3, '17').split('?')[1]);
    expect(params.get('f.service')).toBe('17');
    expect(params.get('f.elapsed_ms.gte')).toBe('1000');
    const sql = new URLSearchParams(sqlTransactionsHref(3, '4242').split('?')[1]);
    expect(sql.get('f.sql')).toBe('4242');
  });

  it('drops the filters before writing a link over 2 KB', () => {
    const long = Array.from({ length: 20 }, (_, i) => f('user', `${'u'.repeat(200)}${String(i)}`));
    const href = exploreHref(3, { filters: long, kind: 'HTTP' });
    expect(href.length).toBeLessThanOrEqual(2048);
    expect(href).not.toContain('f.user');
  });
});

describe('T-UI-070 saved views (argos.ui.exploreViews, SEC-40)', () => {
  afterEach(() => {
    localStorage.clear();
  });

  const state = (filters: Filter[]): XLogState => ({
    ...defaultState(XLogQ),
    time: { kind: 'absolute', from: FROM, to: TO },
    filters,
  });

  it('keeps the conditions but never a user id or remote IP condition', () => {
    const { query, dropped } = viewQuery(
      state([f('service', '17'), f('user', 'alice'), f('remote_ip', '10.0.0.1')]),
    );
    expect(dropped).toBe(true);
    expect(query).toContain('f.service=17');
    expect(query).not.toContain('alice');
    expect(query).not.toContain('10.0.0.1');
    expect(viewQuery(state([f('service', '17')])).dropped).toBe(false);
  });

  it('replaces a view of the same name, keeps at most VIEWS_MAX and reads them back', () => {
    let views = withView([], { name: 'slow', appId: 3, query: 'f.service=1', savedAt: 1 });
    views = withView(views, { name: 'slow', appId: 3, query: 'f.service=2', savedAt: 2 });
    views = withView(views, { name: 'slow', appId: 4, query: 'f.service=3', savedAt: 3 });
    expect(views).toHaveLength(2);
    expect(viewsOf(views, 3).map((v) => v.query)).toEqual(['f.service=2']);
    const mine = viewsOf(views, 3)[0];
    expect(mine === undefined ? null : viewHref(mine)).toBe('/apps/3/explore?f.service=2');
    expect(withoutView(views, 3, 'slow')).toHaveLength(1);
    for (let i = 0; i < VIEWS_MAX + 5; i += 1) {
      views = withView(views, { name: `v${String(i)}`, appId: 3, query: '', savedAt: 10 + i });
    }
    expect(views).toHaveLength(VIEWS_MAX);
    expect(writeViews(views)).toBe(true);
    expect(readViews()).toEqual(views);
  });

  it('a broken stored value reads as no views', () => {
    localStorage.setItem('argos.ui.exploreViews', '{not json');
    expect(readViews()).toEqual([]);
    localStorage.setItem('argos.ui.exploreViews', JSON.stringify([{ name: '', appId: 3 }, 7]));
    expect(readViews()).toEqual([]);
  });
});
