// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { colorTokens } from '../styles/tokens';

import {
  axisIncrements,
  axisSplits,
  axisTickLabels,
  decimalsFor,
  findIncrement,
  roundedAxisRange,
  roundedAxisScale,
  timeAxisSpace,
} from './axisFormat';
import { METRIC_COLOR_TOKENS, metricColorToken, seriesToken, tokenVar } from './metricColors';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

const GIB = 1024 ** 3;
const MIB = 1024 ** 2;

describe('value axes: one unit per axis (docs/15 §13.1, C-271 (3))', () => {
  it('writes a duration axis in the unit of its largest tick, never "0ms" next to "10s"', () => {
    expect(axisTickLabels([0, 5000, 10_000], 5000, 'ms', 'en')).toEqual(['0', '5s', '10s']);
    expect(axisTickLabels([0, 500, 1000, 1500], 500, 'ms', 'en')).toEqual([
      '0',
      '0.5s',
      '1.0s',
      '1.5s',
    ]);
    expect(axisTickLabels([0, 200, 400], 200, 'ms', 'en')).toEqual(['0', '200ms', '400ms']);
    expect(axisTickLabels([0, 120_000, 240_000], 120_000, 'ms', 'en')).toEqual(['0', '2m', '4m']);
    expect(axisTickLabels([0, 0.5, 1], 0.5, 'seconds', 'en')).toEqual(['0', '0.5s', '1.0s']);
    expect(axisTickLabels([0, 0.05, 0.1], 0.05, 'seconds', 'en')).toEqual(['0', '50ms', '100ms']);
  });

  it('offers clock-friendly duration spacings (15 s, 30 s, 1 min, 15 min, 1 h)', () => {
    const incrs = axisIncrements('ms');
    for (const step of [15_000, 30_000, 60_000, 900_000, 3_600_000]) {
      expect(incrs).toContain(step);
    }
    expect(incrs).not.toContain(50_000);
    expect(axisIncrements('seconds')).toContain(15);
  });

  it('puts byte ticks on binary steps and writes them in one unit', () => {
    const incrs = axisIncrements('bytes');
    expect(incrs).toContain(2 * GIB);
    expect(incrs).toContain(512 * MIB);
    expect(incrs.every((step) => Math.log2(step) % 1 === 0)).toBe(true);
    expect(axisTickLabels([0, 2 * GIB, 4 * GIB, 6 * GIB, 8 * GIB], 2 * GIB, 'bytes', 'en')).toEqual(
      ['0', '2GiB', '4GiB', '6GiB', '8GiB'],
    );
    expect(axisTickLabels([0, 512 * MIB, GIB], 512 * MIB, 'bytes', 'en')).toEqual([
      '0',
      '0.5GiB',
      '1.0GiB',
    ]);
    expect(axisTickLabels([0, 256 * MIB, 512 * MIB], 256 * MIB, 'bytes', 'en')).toEqual([
      '0',
      '256MiB',
      '512MiB',
    ]);
  });

  it('C-277 (3) writes bytes per second like bytes with "/s" on binary steps', () => {
    expect(axisIncrements('bytesPerSecond')).toEqual(axisIncrements('bytes'));
    expect(
      axisTickLabels([0, 512 * 1024, 1024 * 1024], 512 * 1024, 'bytesPerSecond', 'en'),
    ).toEqual(['0', '0.5MiB/s', '1.0MiB/s']);
    expect(axisTickLabels([0, 256, 512], 256, 'bytesPerSecond', 'en')).toEqual([
      '0',
      '256B/s',
      '512B/s',
    ]);
  });

  it('keeps count axes whole and gives a large axis one compact suffix', () => {
    const incrs = axisIncrements('count');
    expect(incrs.every((step) => Number.isInteger(step))).toBe(true);
    expect(incrs[0]).toBe(1);
    expect(axisTickLabels([0, 1000, 2000], 1000, 'count', 'en')).toEqual(['0', '1,000', '2,000']);
    expect(axisTickLabels([0, 10_000, 20_000], 10_000, 'count', 'en')).toEqual(['0', '10K', '20K']);
    expect(axisTickLabels([0, 500_000, 1_000_000], 500_000, 'none', 'en')).toEqual([
      '0',
      '0.5M',
      '1.0M',
    ]);
    expect(axisTickLabels([0, 20_000, 40_000], 20_000, 'count', 'ko')).toEqual(['0', '2만', '4만']);
  });

  it('writes ratios and percentages with the decimals of the spacing', () => {
    expect(axisTickLabels([0, 0.005, 0.01, 0.015], 0.005, 'ratio', 'en')).toEqual([
      '0',
      '0.5%',
      '1.0%',
      '1.5%',
    ]);
    expect(axisTickLabels([0, 0.2, 0.4], 0.2, 'ratio', 'en')).toEqual(['0', '20%', '40%']);
    expect(axisTickLabels([0, 25, 50], 25, 'percent', 'en')).toEqual(['0', '25%', '50%']);
    expect(axisTickLabels([0, 50, 100], 50, 'rate', 'en')).toEqual(['0', '50/s', '100/s']);
    expect(axisTickLabels([0, 0.5, 1], 0.5, 'cores', 'en')).toEqual(['0', '0.5', '1.0']);
  });

  it('writes zero as a plain "0" on every axis: no "0K", "0만", "0GiB" or "0s"', () => {
    for (const unit of ['ms', 'seconds', 'bytes', 'count', 'ratio', 'percent', 'rate'] as const) {
      expect(axisTickLabels([0, 1], 1, unit, 'ko')[0], unit).toBe('0');
    }
  });

  it('leaves non-finite ticks empty and computes decimals of a spacing', () => {
    expect(axisTickLabels([Number.NaN, 0], 1, 'count', 'en')).toEqual(['', '0']);
    expect(decimalsFor(0.25)).toBe(2);
    expect(decimalsFor(2)).toBe(0);
    expect(decimalsFor(0.1 + 0.2)).toBe(1);
    expect(decimalsFor(0)).toBe(0);
  });
});

describe('axis range and spacing (docs/15 §13.1, UI review round 3)', () => {
  it('ends a value axis on the first tick at or above the data: no line above the top label', () => {
    // A 14 s peak on a 110 px plot: "0 5s 10s 15s", not a 15.4 s top with only "0s" and "10s".
    expect(roundedAxisRange(0, 14_000, axisIncrements('ms'), 110, 30)).toEqual([0, 15_000]);
    // About 125/s on a 120 px plot: the top is 150/s, a tick.
    const [low, high] = roundedAxisRange(0, 125, axisIncrements('rate'), 120, 30);
    expect(low).toBe(0);
    expect(high).toBe(150);
    const incr = findIncrement(low, high, axisIncrements('rate'), 120, 30) ?? 0;
    expect(high % incr).toBe(0);
    // Heap of 7.6 GiB: the top is a binary tick, never a dashed maximum above "8GiB".
    const [, top] = roundedAxisRange(0, 7.6 * GIB, axisIncrements('bytes'), 110, 30);
    expect(top).toBe(8 * GIB);
  });

  it('returns the spacing the range was rounded to, and ticks on it end at the top (round 4)', () => {
    // System memory of about 5 GiB: whatever spacing the height gives, the top is a tick of it.
    for (const height of [60, 90, 110, 140, 200]) {
      const { range, incr } = roundedAxisScale(0, 5.1 * GIB, axisIncrements('bytes'), height, 30);
      const splits = axisSplits(range[0], range[1], incr);
      expect(splits?.at(-1), `height ${String(height)}`).toBe(range[1]);
      expect(splits?.[0]).toBe(0);
    }
    // Tomcat max threads 200 with busy threads below it: "0 100 200" or finer, 200 a label.
    const tomcat = roundedAxisScale(0, 200, axisIncrements('count'), 90, 30);
    expect(axisSplits(tomcat.range[0], tomcat.range[1], tomcat.incr)?.at(-1)).toBe(200);
    expect(axisSplits(0, 1, null)).toBeNull();
    expect(axisSplits(0, 1_000, 1)).toBeNull();
    expect(axisSplits(0, 0.3, 0.1)).toEqual([0, 0.1, 0.2, 0.3]);
  });

  it('keeps an axis without data at [0, 1] and rounds negative values down', () => {
    expect(roundedAxisRange(null, null, axisIncrements('count'), 110, 30)).toEqual([0, 1]);
    expect(roundedAxisRange(0, 0, axisIncrements('count'), 110, 30)).toEqual([0, 1]);
    const [low] = roundedAxisRange(-3.2, 10, axisIncrements('none'), 110, 30);
    expect(low).toBeLessThanOrEqual(-3.2);
    expect(Number.isInteger(low)).toBe(true);
  });

  it('chooses the spacing the way uPlot does (closest to the ideal, then the first that fits)', () => {
    expect(findIncrement(0, 100, [10, 20, 50, 100], 100, 30)).toBe(50);
    expect(findIncrement(0, 100, [10, 20, 50, 100], 400, 30)).toBe(10);
    expect(findIncrement(0, 0, [1, 2, 5], 100, 30)).toBeNull();
  });

  it('spaces time labels 90 px apart while they show seconds, 70 px otherwise', () => {
    // 5 minutes over 1,500 px: 30 s steps would be 150 px apart, so the labels carry seconds.
    expect(timeAxisSpace(0, 5 * 60_000, 1500)).toBe(90);
    // 15 minutes over 1,500 px (the error detail at 1920): one-minute labels.
    expect(timeAxisSpace(0, 15 * 60_000, 1500)).toBe(70);
    expect(timeAxisSpace(0, 0, 1500)).toBe(70);
  });
});

describe('fixed colour per metric (docs/15 §13.1)', () => {
  it('maps the same metric to the same token everywhere', () => {
    expect(metricColorToken('tps')).toBe('series-1');
    expect(metricColorToken('count')).toBe('series-1');
    expect(metricColorToken('avg')).toBe('series-1');
    // p95 is teal (series-5): orange sat too close to the error red (UI review round 3).
    expect(metricColorToken('p95')).toBe('series-5');
    expect(metricColorToken('p50')).not.toBe(metricColorToken('p95'));
    expect(metricColorToken('p99')).toBe('series-4');
    expect(metricColorToken('error_rate')).toBe('status-down');
    expect(metricColorToken('errors')).toBe('status-down');
    expect(metricColorToken('active')).toBe('series-3');
    for (const token of Object.values(METRIC_COLOR_TOKENS)) {
      expect(colorTokens[token]).toMatch(/^#[0-9a-f]{6}$/);
    }
  });

  it('wraps the palette for lists and writes theme-following CSS colours', () => {
    expect(seriesToken(0)).toBe('series-1');
    expect(seriesToken(9)).toBe('series-2');
    expect(tokenVar('series-4')).toBe('var(--series-4)');
  });
});
