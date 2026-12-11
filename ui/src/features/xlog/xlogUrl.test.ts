// SPDX-License-Identifier: Apache-2.0
//
// The XLog URL keys of ADR-0011 C-331 (T-UI-576: `y` perspective, `scale`, `group`, old `y=lin|log`
// links) and the requests they make (T-UI-579: `fields` on the points request and the `xlog`
// topic, extra columns of the points and pushes, a non-elapsed selection's y range on the search
// and the summary, C-331 (6)).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }
import { describe, expect, it } from 'vitest';

import {
  toTransactionSearchRequest,
  toXlogPointFilters,
  toXlogSummaryRequest,
} from '../../api/transactionSearch';
import { untrusted } from '../../api/untrusted';
import { parseUrl, writeQuery, XLogQ } from '../../state/urlState';
import { XLogBuffer } from '../../xlog/XLogBuffer';

import { appendPointColumns, type XLogPointColumns } from './data/columns';
import { LocalDictionary } from './data/dictionary';
import { requestKey, xlogRequest, xlogTopicParams } from './data/xlogQuery';
import { parseXLogPush } from './live/pushData';

const FROM = 1_700_000_000_000;
const TO = FROM + 600_000;

describe('T-UI-576 XLog URL keys of C-331', () => {
  it('T-UI-576 `y` takes the seven perspectives; the default is not written', () => {
    for (const y of [
      'sql_time_ms',
      'ext_time_ms',
      'cpu_time_ms',
      'dbc_wait_ms',
      'sql_count',
      'ext_count',
    ] as const) {
      const parsed = parseUrl(XLogQ, `y=${y}`);
      expect(parsed.issues).toEqual([]);
      expect(parsed.state.y).toBe(y);
      expect(parsed.canonical).toBe(`y=${y}`);
    }
    const none = parseUrl(XLogQ, '');
    expect(none.state.y).toBe('elapsed');
    expect(none.state.scale).toBe('lin');
    expect(none.state.group).toBe('transactions');
    expect(writeQuery(XLogQ, { ...none.state, y: 'elapsed' })).toBe('');
  });

  it('T-UI-576 an unknown perspective, scale or tab falls back to the default and is reported', () => {
    // No fetch time: it has no stored column (C-331 (1)).
    const parsed = parseUrl(XLogQ, 'y=fetch_time_ms&scale=cubic&group=host');
    expect(parsed.state.y).toBe('elapsed');
    expect(parsed.state.scale).toBe('lin');
    expect(parsed.state.group).toBe('transactions');
    expect(parsed.issues.map((issue) => issue.key).sort()).toEqual(['group', 'scale', 'y']);
    expect(parsed.canonical).toBe('');
  });

  it('T-UI-576 an old link with y=log or y=lin opens the response time on that scale', () => {
    const log = parseUrl(XLogQ, 'y=log');
    expect(log.issues).toEqual([]);
    expect(log.state.y).toBe('elapsed');
    expect(log.state.scale).toBe('log');
    // The canonical form uses the new key.
    expect(log.canonical).toBe('scale=log');
    const lin = parseUrl(XLogQ, 'y=lin');
    expect(lin.state.scale).toBe('lin');
    expect(lin.canonical).toBe('');
    // `scale` wins over an old `y` value.
    expect(parseUrl(XLogQ, 'y=log&scale=lin').state.scale).toBe('lin');
  });

  it('T-UI-576 every group tab of the drag analysis is a URL value', () => {
    for (const group of ['service', 'instance', 'user', 'ip', 'trace', 'error'] as const) {
      const parsed = parseUrl(XLogQ, `group=${group}`);
      expect(parsed.issues).toEqual([]);
      expect(parsed.state.group).toBe(group);
    }
  });
});

describe('T-UI-579 requests of a y perspective (C-331 (2))', () => {
  const none = toXlogPointFilters([]);

  it('T-UI-579 asks the points and the topic for the perspective column only', () => {
    const elapsed = xlogRequest({ from: FROM, to: TO }, 'HTTP', none);
    expect(elapsed.fields).toBeUndefined();
    const sql = xlogRequest({ from: FROM, to: TO }, 'HTTP', none, 'sql_time_ms');
    expect(sql.fields).toEqual(['sql_time_ms']);
    // A different column is a different request (cache key).
    expect(requestKey(1, sql)).not.toBe(requestKey(1, elapsed));
    expect(xlogTopicParams(3, undefined, 'HTTP', none, 'cpu_time_ms')).toEqual({
      app: 3,
      kind: 'HTTP',
      service: [],
      instance: [],
      fields: ['cpu_time_ms'],
    });
    expect(xlogTopicParams(3, undefined, 'HTTP', none)).not.toHaveProperty('fields');
  });

  it('T-UI-579 reads the extra arrays of a points response and of a push (-1 or null = none)', () => {
    const columns: XLogPointColumns = {
      tx_id: ['1', '2', '3'],
      ts: [FROM + 1, FROM + 2, FROM + 3],
      elapsed_ms: [10, 20, 30],
      status: [0, 0, 2],
      instance_id: [7, 7, 8],
      service_id: ['11', '11', '12'],
      kind: [1, 1, 1],
      cpu_time_ms: [4, -1, null],
    };
    const buffer = new XLogBuffer(8);
    appendPointColumns(buffer, new LocalDictionary(), columns, { source: 3 });
    const cpu = buffer.column('cpu_time_ms');
    expect([0, 1, 2].map((i) => cpu[buffer.physical(i)])).toEqual([4, -1, -1]);
    expect([0, 1, 2].map((i) => buffer.source[buffer.physical(i)])).toEqual([3, 3, 3]);

    const push = parseXLogPush({ ...columns, cpu_time_ms: [4, -1, 6] });
    expect(push?.cpu_time_ms).toEqual([4, -1, 6]);
    // A push whose extra array does not line up with the points is refused as a whole.
    expect(parseXLogPush({ ...columns, sql_count: [1, 2] })).toBeNull();
  });

  it('T-UI-579 the search and the server summary bound another perspective with y, y_min and y_max', () => {
    const sel = { msMin: 50, msMax: 400, tsFrom: FROM + 1_000, tsTo: FROM + 2_000 };
    const time = { kind: 'absolute' as const, from: FROM, to: TO };
    const elapsed = toTransactionSearchRequest(1, { time, kind: 'HTTP', filters: [], sel });
    expect(elapsed.body.filters).toMatchObject({ min_ms: 50, max_ms: 400 });
    expect(elapsed.body.filters).not.toHaveProperty('y');
    // An f= response time filter stays min_ms/max_ms next to the SQL time rectangle (C-331 (6)).
    const sql = toTransactionSearchRequest(1, {
      time,
      kind: 'HTTP',
      filters: [{ field: 'elapsed_ms', op: 'gte', value: untrusted('1000') }],
      sel,
      y: 'sql_time_ms',
    });
    expect(sql.body.filters).toEqual({ min_ms: 1000, y: 'sql_time_ms', y_min: 50, y_max: 400 });
    expect(sql.body.from).toBe(new Date(FROM + 1_000).toISOString());
    expect(sql.body.to).toBe(new Date(FROM + 2_001).toISOString());
    const summary = toXlogSummaryRequest(1, {
      time,
      kind: 'HTTP',
      filters: [],
      sel,
      y: 'sql_count',
    });
    expect(summary?.body).toMatchObject({ y: 'sql_count', y_min: 50, y_max: 400 });
    expect(summary?.body.min_ms).toBeUndefined();
    expect(summary?.body.max_ms).toBeUndefined();
    expect(toXlogSummaryRequest(1, { time, kind: 'HTTP', filters: [], sel })?.body).toMatchObject({
      min_ms: 50,
      max_ms: 400,
    });
    // An inverted rectangle asks nothing.
    const inverted = { ...sel, msMin: 500, msMax: 10 };
    expect(
      toTransactionSearchRequest(1, {
        time,
        kind: 'HTTP',
        filters: [],
        sel: inverted,
        y: 'cpu_time_ms',
      }).empty,
    ).toBe(true);
  });
});
