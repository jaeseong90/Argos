// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { rangeSpan, summarizeList } from './headlineModel';

describe('summarizeList (headline of the statistics lists)', () => {
  it('totals the rows, recovers the previous range from the changes and finds the top row', () => {
    const summary = summarizeList([
      // previous count 100, error rate 2% now, 1% before
      {
        count: 120,
        errors: 2.4,
        sum_ms: 6000,
        p95_ms: 400,
        delta: { count: 0.2, error_rate: 0.01, p95_ms: 0.15 },
      },
      // previous count 100, rate 0 both
      {
        count: 80,
        errors: 0,
        sum_ms: 4000,
        p95_ms: 300,
        delta: { count: -0.2, error_rate: 0, p95_ms: 0.5 },
      },
    ]);
    expect(summary.count).toBe(200);
    expect(summary.errorRate).toBeCloseTo(0.012);
    expect(summary.countChange).toBeCloseTo(0);
    // now 2.4/200 = 1.2%, before 1/200 = 0.5%
    expect(summary.errorRateChange).toBeCloseTo(0.007);
    expect(summary.top).toEqual({ index: 0, share: 0.6 });
    expect(summary.rise).toEqual({ index: 1, change: 0.5 });
  });

  it('has no changes without comparison data and ignores rises of rows that hardly matter', () => {
    const summary = summarizeList([
      { count: 10, errors: 1, sum_ms: 1000, delta: null },
      { count: 1, errors: 0, sum_ms: 10, delta: { p95_ms: 9 } },
    ]);
    expect(summary.countChange).toBeNull();
    expect(summary.errorRateChange).toBeNull();
    expect(summary.rise).toBeNull();
  });

  it('counts a row without a count change as new when others carry one', () => {
    const summary = summarizeList([
      { count: 100, errors: 0, sum_ms: 1, delta: { count: 0, error_rate: 0 } },
      { count: 100, errors: 0, sum_ms: 1, delta: { count: null, error_rate: null } },
    ]);
    expect(summary.countChange).toBeCloseTo(1);
    expect(summary.errorRateChange).toBeCloseTo(0);
  });
});

describe('rangeSpan', () => {
  it('names a range in whole minutes, hours or days', () => {
    expect(rangeSpan(15 * 60_000)).toEqual({ unit: 'minutes', count: 15 });
    expect(rangeSpan(3_600_000)).toEqual({ unit: 'hours', count: 1 });
    expect(rangeSpan(7 * 86_400_000)).toEqual({ unit: 'days', count: 7 });
    expect(rangeSpan(90 * 60_000)).toEqual({ unit: 'minutes', count: 90 });
  });
});
