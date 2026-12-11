// SPDX-License-Identifier: Apache-2.0
//
// The y perspectives of the XLog (ADR-0011 C-331 (1)(2), docs/15 §7.1, §7.3): the extra measure
// columns of the buffer (T-UI-570), the axis of a count perspective (T-UI-571), points without a
// value (-1: not drawn, not hit, not selected, counted; T-UI-572) and hit testing on the chosen
// axis (T-UI-573).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }
import { describe, expect, it } from 'vitest';

import { selectedIndices } from '../features/xlog/summary/summaryModel';

import { HitIndex } from './hitIndex';
import {
  apiYName,
  countNotMeasured,
  EXTRA_FIELDS,
  fieldsParam,
  isCountField,
  isYField,
  NOT_MEASURED,
  Y_FIELDS,
} from './perspective';
import { yTicks } from './renderer';
import { createScale, xOf, yOf } from './scale';
import { scanDataRect } from './scanSelection';
import { summarizeIndices } from './selectionSummary';
import { XLogBuffer, type XLogColumns, type XLogDictionary } from './XLogBuffer';

const FROM = 1_700_000_000_000;
const TO = FROM + 60_000;

const DICTIONARY: XLogDictionary = {
  services: ['/a', '/b'],
  instances: ['i-1'],
  errorClasses: null,
};

/** `n` points one second apart, elapsed 100·(i+1), with the given extra columns. */
function columns(n: number, extra?: XLogColumns['extra'], source?: number[]): XLogColumns {
  const range = Array.from({ length: n }, (_, i) => i);
  return {
    ts: range.map((i) => FROM + 1_000 + i * 1_000),
    elapsed: range.map((i) => 100 * (i + 1)),
    status: range.map(() => 0),
    instance: range.map(() => 0),
    service: range.map((i) => i % 2),
    txIdLo: range.map((i) => i + 1),
    txIdHi: range.map(() => 0),
    kind: range.map(() => 1),
    httpStatus: range.map(() => 200),
    errorClass: range.map(() => 0),
    ...(extra === undefined ? {} : { extra }),
    ...(source === undefined ? {} : { source }),
  };
}

describe('T-UI-570 extra measure columns of the XLog buffer (C-331 (1)(2))', () => {
  it('T-UI-570 names the seven perspectives, the counts and the API names of ADR-0011 C-331', () => {
    expect(Y_FIELDS).toEqual([
      'elapsed',
      'sql_time_ms',
      'ext_time_ms',
      'cpu_time_ms',
      'dbc_wait_ms',
      'sql_count',
      'ext_count',
    ]);
    expect(EXTRA_FIELDS).toEqual(Y_FIELDS.slice(1));
    expect(Y_FIELDS.filter(isCountField)).toEqual(['sql_count', 'ext_count']);
    expect(isYField('fetch_time_ms')).toBe(false);
    expect(isYField(undefined)).toBe(false);
    // Only a stored measure is asked for (`fields`); the response time is always there.
    expect(fieldsParam('elapsed')).toBeUndefined();
    expect(fieldsParam('sql_time_ms')).toBe('sql_time_ms');
    expect(apiYName('elapsed')).toBe('elapsed_ms');
    expect(apiYName('dbc_wait_ms')).toBe('dbc_wait_ms');
  });

  it('T-UI-570 allocates a column only when used, as Int32Array filled with -1', () => {
    const buffer = new XLogBuffer(8);
    expect(buffer.hasColumn('elapsed')).toBe(true);
    expect(buffer.hasColumn('sql_time_ms')).toBe(false);
    expect(buffer.column('elapsed')).toBe(buffer.elapsed);
    const sql = buffer.column('sql_time_ms');
    expect(sql).toBeInstanceOf(Int32Array);
    expect(sql).toHaveLength(8);
    expect(Array.from(sql)).toEqual(new Array<number>(8).fill(NOT_MEASURED));
    expect(buffer.hasColumn('sql_time_ms')).toBe(true);
    // The same array every time (no per-frame allocation).
    expect(buffer.column('sql_time_ms')).toBe(sql);
  });

  it('T-UI-570 copies sent columns, keeps -1 for unmeasured and missing values, clamps the rest', () => {
    const buffer = new XLogBuffer(8);
    buffer.appendColumns(
      columns(4, { sql_time_ms: [5, -1, Number.NaN, 3_000_000_000], sql_count: [2, 0, 1, 7] }),
    );
    const sql = buffer.column('sql_time_ms');
    expect([0, 1, 2, 3].map((i) => sql[buffer.physical(i)])).toEqual([5, -1, -1, 0x7fff_ffff]);
    const count = buffer.column('sql_count');
    expect([0, 1, 2, 3].map((i) => count[buffer.physical(i)])).toEqual([2, 0, 1, 7]);
    // A column not sent stays unallocated.
    expect(buffer.hasColumn('cpu_time_ms')).toBe(false);
  });

  it('T-UI-570 a reused ring slot never keeps an older point value or application', () => {
    const buffer = new XLogBuffer(3);
    buffer.appendColumns(columns(3, { cpu_time_ms: [10, 20, 30] }, [4, 4, 4]));
    // Three more points without the column and without a source overwrite every slot.
    buffer.appendColumns(columns(3));
    const cpu = buffer.column('cpu_time_ms');
    for (let i = 0; i < buffer.size; i += 1) {
      expect(cpu[buffer.physical(i)]).toBe(NOT_MEASURED);
      expect(buffer.source[buffer.physical(i)]).toBe(0);
    }
    buffer.append([
      {
        ts: FROM + 9_000,
        elapsed: 1,
        status: 0,
        instance: 0,
        service: 0,
        txIdLo: 9,
        txIdHi: 0,
        kind: 1,
        httpStatus: 0,
        errorClass: 0,
      },
    ]);
    expect(cpu[buffer.physical(buffer.size - 1)]).toBe(NOT_MEASURED);
  });

  it('T-UI-570 a selection snapshot copies the extra columns and the source', () => {
    const buffer = new XLogBuffer(8);
    buffer.appendColumns(columns(4, { ext_count: [1, 2, 3, 4] }, [0, 1, 2, 3]));
    const copy = buffer.extract(Uint32Array.from([3, 1]));
    expect(Array.from(copy.column('ext_count').subarray(0, 2))).toEqual([4, 2]);
    expect(Array.from(copy.source.subarray(0, 2))).toEqual([3, 1]);
    expect(copy.hasColumn('sql_time_ms')).toBe(false);
  });
});

describe('T-UI-571 the axis of a count perspective (C-331 (1))', () => {
  it('T-UI-571 labels only whole counts on a linear and a log axis', () => {
    const linear = createScale(FROM, TO, 800, 400, 2.5, 'linear');
    expect(yTicks(linear)).toContain(0.5);
    const counts = yTicks(linear, true);
    expect(counts.length).toBeGreaterThan(1);
    expect(counts.every((value) => Number.isInteger(value))).toBe(true);
    expect(counts).toEqual([0, 1, 2]);
    const log = createScale(FROM, TO, 800, 400, 1_000, 'log');
    expect(yTicks(log, true)).toEqual([0, 1, 10, 100, 1000]);
    // Durations keep every tick.
    expect(yTicks(createScale(FROM, TO, 800, 400, 2_000, 'linear'))).toEqual(
      yTicks(createScale(FROM, TO, 800, 400, 2_000, 'linear'), true),
    );
  });
});

describe('T-UI-572 points without a value in the perspective (-1, C-331 (1))', () => {
  const buffer = new XLogBuffer(16);
  // Six points; CPU time is not measured for points 1 and 4 (virtual threads).
  buffer.appendColumns(columns(6, { cpu_time_ms: [10, -1, 30, 40, -1, 60] }));

  it('T-UI-572 counts the points of the range without a value; none for the response time', () => {
    expect(countNotMeasured(buffer, 'cpu_time_ms', FROM, TO)).toBe(2);
    // Only the points of the range count.
    expect(countNotMeasured(buffer, 'cpu_time_ms', FROM, FROM + 2_500)).toBe(1);
    expect(countNotMeasured(buffer, 'elapsed', FROM, TO)).toBe(0);
    // A column never sent: every point lacks the value.
    expect(countNotMeasured(buffer, 'dbc_wait_ms', FROM, TO)).toBe(6);
  });

  it('T-UI-572 a data rectangle from 0 never selects them (scan, summary)', () => {
    const rect = { t1: FROM, t2: TO, e1: 0, e2: Number.POSITIVE_INFINITY };
    expect(scanDataRect(buffer, rect, 'cpu_time_ms')).toHaveLength(4);
    expect(scanDataRect(buffer, rect)).toHaveLength(6);
    const sel = { tsFrom: FROM, tsTo: TO, msMin: 0, msMax: 4_294_967_295 };
    expect(selectedIndices(buffer, sel, 'cpu_time_ms')).toHaveLength(4);
    expect(selectedIndices(buffer, sel)).toHaveLength(6);
  });

  it('T-UI-572 the hit index of the perspective leaves them out', () => {
    const scale = createScale(FROM, TO, 600, 300, 100, 'linear');
    const index = new HitIndex();
    index.build(buffer, scale, 'cpu_time_ms');
    // Point 1 (ts FROM + 2 s) has no CPU time: nothing to hover where it would be at 0.
    const x = xOf(scale, FROM + 2_000);
    expect(index.nearest(x, yOf(scale, 0), 3)).toBe(-1);
    // Point 2 (ts FROM + 3 s, CPU 30 ms) is found on the CPU axis.
    expect(index.nearest(xOf(scale, FROM + 3_000), yOf(scale, 30), 3)).toBe(buffer.physical(2));
  });
});

describe('T-UI-573 hit test, band selection and summary on the chosen axis (C-331 (1))', () => {
  // Response times grow with i, SQL times shrink: the two axes put the points apart.
  const buffer = new XLogBuffer(16);
  buffer.appendColumns(columns(5, { sql_time_ms: [400, 300, 200, 100, 0] }));
  const scale = createScale(FROM, TO, 600, 300, 500, 'linear');

  it('T-UI-573 finds a point at its SQL time, not at its response time', () => {
    const index = new HitIndex();
    index.build(buffer, scale, 'sql_time_ms');
    const x = xOf(scale, FROM + 1_000);
    // Point 0: elapsed 100, SQL time 400.
    expect(index.nearest(x, yOf(scale, 400), 3)).toBe(buffer.physical(0));
    expect(index.nearest(x, yOf(scale, 100), 3)).toBe(-1);
    // The index knows its perspective: a response time index is not current for SQL time.
    expect(index.isCurrent(buffer, scale, 'sql_time_ms')).toBe(true);
    expect(index.isCurrent(buffer, scale, 'elapsed')).toBe(false);
  });

  it('T-UI-573 a rectangle query uses the perspective values', () => {
    const index = new HitIndex();
    index.build(buffer, scale, 'sql_time_ms');
    const data = { t1: FROM, t2: TO, e1: 250, e2: 500 };
    const rect = {
      x1: xOf(scale, FROM),
      x2: xOf(scale, TO),
      y1: yOf(scale, 500),
      y2: yOf(scale, 250),
    };
    const found = index.queryData(buffer, rect, data);
    // SQL time 400 and 300: points 0 and 1 (their response times are 100 and 200).
    expect(Array.from(found).sort((a, b) => a - b)).toEqual(
      [buffer.physical(0), buffer.physical(1)].sort((a, b) => a - b),
    );
  });

  it('T-UI-573 the summary averages the perspective values of the selected points', () => {
    const sel = { tsFrom: FROM, tsTo: TO, msMin: 250, msMax: 500 };
    const indices = selectedIndices(buffer, sel, 'sql_time_ms');
    expect(indices).toHaveLength(2);
    const summary = summarizeIndices(buffer, indices, DICTIONARY, { yField: 'sql_time_ms' });
    expect(summary.count).toBe(2);
    // Service 0 = point 0 (SQL 400), service 1 = point 1 (SQL 300).
    const byService = new Map(summary.services.map((row) => [row.service, row]));
    expect(byService.get(0)?.avgElapsed).toBe(400);
    expect(byService.get(1)?.maxElapsed).toBe(300);
    // The same points on the response time axis would give their response times.
    const elapsed = summarizeIndices(buffer, indices, DICTIONARY);
    expect(new Map(elapsed.services.map((row) => [row.service, row])).get(0)?.avgElapsed).toBe(100);
  });
});
