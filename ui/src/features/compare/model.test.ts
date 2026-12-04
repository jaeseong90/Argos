// SPDX-License-Identifier: Apache-2.0
//
// T-UI-040 (docs/15 §9.16, F-U12): the period comparison's model: the comparison range of each
// preset, the scale of periods of different lengths, the last deploy, the merge of two lists with
// the services sorted by the largest p95 change, the top time changes of SQL and hosts, the error
// groups new and gone, and the comparison series laid over the base axis by offset.
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../api/untrusted';
import { errorGroupRow } from '../stats/testing/fixtures';

import {
  alignByOffset,
  comparisonRange,
  DAY_MS,
  differentLengths,
  errorGroupChanges,
  HOUR_MS,
  lastDeploy,
  MINUTE_MS,
  pairRows,
  scaleFactor,
  serviceChanges,
  topTimeChanges,
  whatChanged,
} from './model';
import { externalRow, serviceRow, sqlRow } from './testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U12' };

const BASE = {
  from: Date.parse('2026-12-02T09:00:00.000Z'),
  to: Date.parse('2026-12-02T10:00:00.000Z'),
};
const NONE = { deployTs: null, customFrom: undefined, customTo: undefined };

describe('comparison range (T-UI-040)', () => {
  it('shifts by a day or a week, takes the hour before the deploy, or a valid custom range', () => {
    expect(comparisonRange(BASE, '1d', NONE)).toEqual({
      from: BASE.from - DAY_MS,
      to: BASE.to - DAY_MS,
    });
    expect(comparisonRange(BASE, '7d', NONE)).toEqual({
      from: BASE.from - 7 * DAY_MS,
      to: BASE.to - 7 * DAY_MS,
    });
    const deploy = BASE.from + 10 * MINUTE_MS;
    expect(comparisonRange(BASE, 'deploy', { ...NONE, deployTs: deploy })).toEqual({
      from: deploy - HOUR_MS,
      to: deploy,
    });
    expect(comparisonRange(BASE, 'deploy', NONE)).toBeNull();
    expect(comparisonRange(BASE, 'custom', { ...NONE, customFrom: 1, customTo: 2 })).toEqual({
      from: 1,
      to: 2,
    });
    expect(comparisonRange(BASE, 'custom', { ...NONE, customFrom: 2, customTo: 1 })).toBeNull();
    expect(comparisonRange(BASE, 'custom', { ...NONE, customFrom: 1 })).toBeNull();
  });

  it('scales counts of a period of another length and says when lengths differ', () => {
    const quarter = { from: BASE.from, to: BASE.from + 15 * MINUTE_MS };
    expect(scaleFactor(BASE, quarter)).toBe(4);
    expect(differentLengths(BASE, quarter)).toBe(true);
    expect(differentLengths(BASE, { from: BASE.from - DAY_MS, to: BASE.to - DAY_MS })).toBe(false);
  });

  it('finds the newest deploy at or before the end', () => {
    const events = [
      { type: 'deploy', ts: '2026-12-01T08:00:00.000Z' },
      { type: 'start', ts: '2026-12-02T09:30:00.000Z' },
      { type: 'deploy', ts: '2026-12-02T09:20:00.000Z' },
      { type: 'deploy', ts: '2026-12-02T11:00:00.000Z' },
    ];
    expect(lastDeploy(events, BASE.to)).toBe(Date.parse('2026-12-02T09:20:00.000Z'));
    expect(lastDeploy([{ type: 'config', ts: '2026-12-02T09:20:00.000Z' }], BASE.to)).toBeNull();
  });
});

describe('merged lists (T-UI-040)', () => {
  it('pairs rows by key, base order first, then keys of the comparison only', () => {
    const pairs = pairRows([{ k: 'a' }, { k: 'b' }], [{ k: 'c' }, { k: 'a' }], (r) => r.k);
    expect(pairs.map((p) => [p.key, p.base !== null, p.comparison !== null])).toEqual([
      ['a', true, true],
      ['b', true, false],
      ['c', false, true],
    ]);
  });

  it('sorts services by the largest p95 change with count and error rate changes', () => {
    const base = [
      serviceRow('1', 'GET /a', { count: 100, p95_ms: 120, error_rate: 0.02 }),
      serviceRow('2', 'GET /b', { count: 50, p95_ms: 900, error_rate: 0 }),
      serviceRow('3', 'GET /new', { count: 10, p95_ms: 50, error_rate: 0 }),
    ];
    const comparison = [
      serviceRow('1', 'GET /a', { count: 50, p95_ms: 100, error_rate: 0.01 }),
      serviceRow('2', 'GET /b', { count: 50, p95_ms: 300, error_rate: 0 }),
      serviceRow('4', 'GET /gone', { count: 5, p95_ms: 10, error_rate: 0 }),
    ];
    const rows = serviceChanges(base, comparison, 2);
    expect(rows.map((r) => r.key)).toEqual(['2', '1', '3', '4']);
    const second = rows[1];
    expect(second?.p95Change).toBe(20);
    // The comparison count 50 scaled to the base length (×2) = 100: no change.
    expect(second?.countChange).toBe(0);
    expect(second?.errorRateChange).toBeCloseTo(0.01);
    expect(rows[2]?.comparison).toBeNull();
    expect(rows[3]?.base).toBeNull();
    expect(rows[3]?.countChange).toBe(-1);
  });

  it('lists the top time changes of SQL, scaled, largest first, without unchanged rows', () => {
    const base = [
      sqlRow('1', 'select a', 1000),
      sqlRow('2', 'select b', 100),
      sqlRow('3', 'x', 50),
    ];
    const comparison = [
      sqlRow('1', 'select a', 200),
      sqlRow('2', 'select b', 50),
      sqlRow('9', 'y', 300),
    ];
    const rows = topTimeChanges(base, comparison, (r) => r.sql_id, 2, 3);
    expect(rows.map((r) => [r.key, r.timeChange])).toEqual([
      ['1', 600],
      ['9', -600],
      ['3', 50],
    ]);
  });

  it('finds error groups new in the base period and gone since the comparison period', () => {
    const a = errorGroupRow({ group_id: '1', count: 5 });
    const b = errorGroupRow({ group_id: '2', count: 9 });
    const c = errorGroupRow({ group_id: '3', count: 1, error_class: untrusted('X') });
    const changes = errorGroupChanges([a, b], [a, c]);
    expect(changes.appeared.map((g) => g.group_id)).toEqual(['2']);
    expect(changes.disappeared.map((g) => g.group_id)).toEqual(['3']);
  });
});

describe('aligned series (T-UI-040)', () => {
  it('takes the comparison value at the same offset, null where none is near', () => {
    const step = MINUTE_MS;
    const baseTs = [0, 1, 2, 3].map((i) => BASE.from + i * step);
    const cFrom = BASE.from - DAY_MS;
    const cTs = [0, 1, 3].map((i) => cFrom + i * step);
    expect(alignByOffset(baseTs, BASE.from, cTs, [10, 11, 13], cFrom)).toEqual([10, 11, null, 13]);
  });

  it('maps a coarser comparison grid to the nearest bucket within half a bucket', () => {
    const baseTs = [0, 1, 2, 3, 4].map((i) => BASE.from + i * MINUTE_MS);
    const cFrom = BASE.from - HOUR_MS;
    const cTs = [0, 2, 4].map((i) => cFrom + i * MINUTE_MS);
    expect(alignByOffset(baseTs, BASE.from, cTs, [1, 2, 3], cFrom)).toEqual([1, 2, 2, 3, 3]);
  });
});

describe('what changed (T-UI-040, ADR-0010 C-271)', () => {
  it('lists the largest regressions and improvements over the noise thresholds', () => {
    const result = whatChanged({
      services: {
        base: [
          serviceRow('1', 'GET /orders', { count: 100, p95_ms: 600, error_rate: 0.04 }),
          serviceRow('2', 'POST /pay', { count: 100, p95_ms: 90, error_rate: 0 }),
          // Under the thresholds: +5% p95, +0.1 pp errors.
          serviceRow('3', 'GET /cart', { count: 100, p95_ms: 105, error_rate: 0.002 }),
          // Too few requests to count.
          serviceRow('4', 'GET /rare', { count: 5, p95_ms: 5000 }),
        ],
        comparison: [
          serviceRow('1', 'GET /orders', { count: 100, p95_ms: 300, error_rate: 0.01 }),
          serviceRow('2', 'POST /pay', { count: 100, p95_ms: 180, error_rate: 0 }),
          serviceRow('3', 'GET /cart', { count: 100, p95_ms: 100, error_rate: 0.001 }),
          serviceRow('4', 'GET /rare', { count: 5, p95_ms: 50 }),
        ],
      },
      sql: {
        base: [sqlRow('31', 'select 1', 9000), sqlRow('32', 'select 2', 1500)],
        comparison: [sqlRow('31', 'select 1', 3000), sqlRow('32', 'select 2', 1400)],
      },
      external: {
        base: [externalRow('41', 'https://pay.example:443', 1000)],
        comparison: [externalRow('41', 'https://pay.example:443', 5000)],
      },
      errors: {
        base: [
          errorGroupRow({ group_id: '51', count: 400 }),
          errorGroupRow({ group_id: '52', count: 3 }),
        ],
        comparison: [],
      },
      scale: 1,
    });
    // Error rate 1% → 4% weighs 3, SQL time ×3 weighs 2, the new error 1.4; the p95 regression of
    // GET /orders (×2, weight 1) is the fourth and left out.
    expect(result.worse.map((item) => [item.kind, item.key])).toEqual([
      ['service_errors', '1'],
      ['sql_time', '31'],
      ['new_error', '51'],
    ]);
    const sql = result.worse[1];
    expect(sql?.change).toBeCloseTo(2);
    expect(sql?.base).toBe(9000);
    expect(sql?.comparison).toBe(3000);
    expect(result.better.map((item) => [item.kind, item.key])).toEqual([
      ['external_time', '41'],
      ['service_p95', '2'],
    ]);
  });

  it('scales the comparison time sums and keeps at most two items of one kind', () => {
    const rows = (factor: number) =>
      ['1', '2', '3'].map((id) =>
        serviceRow(id, `GET /${id}`, { count: 50, p95_ms: 100 * factor }),
      );
    const result = whatChanged({
      services: { base: rows(3), comparison: rows(1) },
      sql: { base: [sqlRow('31', 'select 1', 4000)], comparison: [sqlRow('31', 'select 1', 1000)] },
      scale: 2,
    });
    expect(result.worse.map((item) => item.kind)).toEqual([
      'service_p95',
      'service_p95',
      'sql_time',
    ]);
    expect(result.worse[2]?.comparison).toBe(2000);
    expect(result.better).toEqual([]);
  });
});
