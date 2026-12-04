// SPDX-License-Identifier: Apache-2.0
//
// The busiest minute of the active transactions screen (usePeak.ts): the highest per-minute
// average of `series.active` and its minute; null buckets and non-finite values are skipped, an
// answer without any sample has no peak (the screen then says "not recorded yet").
import { describe, expect, it } from 'vitest';

import { peakOf } from './usePeak';

const TS = ['2026-12-03T10:00:00Z', '2026-12-03T10:01:00Z', '2026-12-03T10:02:00Z'];

describe('peakOf', () => {
  it('returns the highest value and the start of its minute (first on a tie)', () => {
    expect(peakOf(TS, [0.2, 1.4, 1.4])).toEqual({
      value: 1.4,
      at: Date.parse('2026-12-03T10:01:00Z'),
    });
  });

  it('skips missing and non-finite buckets', () => {
    expect(peakOf(TS, [null, Number.NaN, 0])).toEqual({
      value: 0,
      at: Date.parse('2026-12-03T10:02:00Z'),
    });
  });

  it('has no peak without a sample', () => {
    expect(peakOf(TS, [null, null, null])).toEqual({ value: null, at: null });
    expect(peakOf([], null)).toEqual({ value: null, at: null });
  });
});
