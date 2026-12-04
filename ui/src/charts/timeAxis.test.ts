// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { timeAxisLabels } from './timeAxis';

// Local instants: the labels follow the browser time zone, so the tests build them locally.
const at = (day: number, h: number, m: number, s = 0): number =>
  new Date(2026, 11, day, h, m, s).getTime();

describe('time axis labels (docs/15 §12: 24-hour, the screen locale)', () => {
  it('writes 24-hour minutes inside one day, without a US am/pm or year', () => {
    const labels = timeAxisLabels([at(3, 16, 50), at(3, 16, 55), at(3, 17, 0)], 300_000, 'en');
    expect(labels).toEqual(['16:50', '16:55', '17:00']);
    expect(labels.join(' ')).not.toMatch(/am|pm|\/26/i);
  });

  it('adds seconds when the ticks are closer than a minute', () => {
    expect(timeAxisLabels([at(3, 9, 5, 0), at(3, 9, 5, 30)], 30_000, 'en')).toEqual([
      '09:05:00',
      '09:05:30',
    ]);
  });

  it('puts the date under the first tick of each day when the range spans days', () => {
    const labels = timeAxisLabels([at(3, 18, 0), at(3, 23, 0), at(4, 4, 0)], 5 * 3_600_000, 'en');
    expect(labels[0]).toBe('18:00\n12/03');
    expect(labels[1]).toBe('23:00');
    expect(labels[2]).toBe('04:00\n12/04');
  });

  it('writes only dates when the ticks are a day or more apart, in the screen locale', () => {
    expect(timeAxisLabels([at(3, 0, 0), at(4, 0, 0)], 86_400_000, 'en')).toEqual([
      '12/03',
      '12/04',
    ]);
    const ko = timeAxisLabels([at(3, 0, 0)], 86_400_000, 'ko');
    expect(ko[0]).toMatch(/12\.\s?03\./);
  });

  it('leaves a non-finite tick empty', () => {
    expect(timeAxisLabels([Number.NaN, at(3, 10, 0)], 600_000, 'en')).toEqual(['', '10:00']);
  });
});
