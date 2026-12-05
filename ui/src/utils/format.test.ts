// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';

import {
  CHANGE_MULTIPLE_FROM,
  formatBytes,
  formatCount,
  formatDateTime,
  formatDateTimeWithOffset,
  formatDuration,
  formatNumber,
  formatPercent,
  formatRate,
  formatRelativeChange,
  formatShortDateTime,
  formatSignedPercent,
  formatSignedPoints,
  formatTime,
  formatUtcOffset,
  formatUtcOffsetShort,
  formatValue,
  parseDateTimeLocalValue,
  roundAbsoluteChange,
  roundPointsChange,
  roundRelativeChange,
  toDateTimeLocalValue,
} from './format';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U13' };

describe('format helpers (docs/15 §12)', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('formats numbers with grouping and adaptive fraction digits', () => {
    expect(formatNumber(1234567, 'en')).toBe('1,234,567');
    expect(formatNumber(3.14159, 'en')).toBe('3.14');
    expect(formatNumber(123.456, 'en')).toBe('123.5');
    expect(formatNumber(12345.6, 'en')).toBe('12,346');
    expect(formatNumber(0, 'en')).toBe('0');
    expect(formatNumber(1234567, 'ko')).toBe('1,234,567');
  });

  it('formats counts exactly below one million and compactly above, one decimal', () => {
    expect(formatCount(9999, 'en')).toBe('9,999');
    expect(formatCount(77_812, 'en')).toBe('77,812');
    expect(formatCount(999_999, 'en')).toBe('999,999');
    expect(formatCount(1_000_000, 'en')).toBe('1.0M');
    expect(formatCount(1_234_567, 'en')).toBe('1.2M');
    expect(formatCount(1_234_567, 'ko')).toBe('123.5만');
  });

  it('formats durations as 850ms, 1.20s, 3m 12s, 2h 5m, 3d 4h with fixed precision', () => {
    expect(formatDuration(0.42, 'en')).toBe('0.42ms');
    expect(formatDuration(5.25, 'en')).toBe('5.3ms');
    expect(formatDuration(850, 'en')).toBe('850ms');
    expect(formatDuration(999.6, 'en')).toBe('1.00s');
    expect(formatDuration(1000, 'en')).toBe('1.00s');
    expect(formatDuration(1200, 'en')).toBe('1.20s');
    expect(formatDuration(2370, 'en')).toBe('2.37s');
    expect(formatDuration(9996, 'en')).toBe('10.0s');
    expect(formatDuration(12_340, 'en')).toBe('12.3s');
    expect(formatDuration(30_000, 'en')).toBe('30.0s');
    expect(formatDuration(59_960, 'en')).toBe('1m');
    expect(formatDuration(192_000, 'en')).toBe('3m 12s');
    expect(formatDuration(180_000, 'en')).toBe('3m');
    expect(formatDuration(7_500_000, 'en')).toBe('2h 5m');
    expect(formatDuration(273_600_000, 'en')).toBe('3d 4h');
    expect(formatDuration(-850, 'en')).toBe('-850ms');
    expect(formatDuration(0, 'en')).toBe('0ms');
  });

  it('formats bytes with binary units and no space before the unit', () => {
    expect(formatBytes(0, 'en')).toBe('0B');
    expect(formatBytes(512, 'en')).toBe('512B');
    expect(formatBytes(1536, 'en')).toBe('1.5KiB');
    expect(formatBytes(3.25 * 1024 ** 3, 'en')).toBe('3.25GiB');
    expect(formatBytes(954 * 1024 ** 2, 'en')).toBe('954MiB');
    expect(formatBytes(-2048, 'en')).toBe('-2KiB');
  });

  it('formats ratios as percentages with fixed digits and rates per second', () => {
    expect(formatPercent(0.0123, 'en')).toBe('1.23%');
    expect(formatPercent(0.01, 'en')).toBe('1.00%');
    expect(formatPercent(0.012, 'en')).toBe('1.20%');
    expect(formatPercent(0.5, 'en')).toBe('50.0%');
    expect(formatPercent(1, 'en')).toBe('100%');
    expect(formatPercent(0, 'en')).toBe('0%');
    expect(formatPercent(0.1234, 'en')).toBe('12.3%');
    expect(formatPercent(0.38, 'en', 0)).toBe('38%');
    expect(formatPercent(0.07, 'en', 1)).toBe('7.0%');
    expect(formatRate(123.45, 'en')).toBe('123.5/s');
    expect(formatRate(12, 'en')).toBe('12.0/s');
    expect(formatRate(1.234, 'en')).toBe('1.23/s');
    expect(formatRate(0, 'en')).toBe('0/s');
  });

  it('formats signed relative changes with a real minus sign', () => {
    expect(formatSignedPercent(0.12, 'en')).toBe('+12%');
    expect(formatSignedPercent(-0.05, 'en')).toBe('−5%');
    expect(formatSignedPercent(0.004, 'en')).toBe('+0.4%');
    expect(formatSignedPercent(0.0004, 'en')).toBe('0%');
    expect(formatSignedPercent(0, 'en')).toBe('0%');
    expect(formatSignedPercent(-0.0004, 'en')).toBe('0%');
    expect(roundRelativeChange(-0.0004)).toBe(0);
    expect(roundRelativeChange(0.004)).toBeCloseTo(0.004);
  });

  it('writes a change of ten times or more as a multiple (UI review round 3)', () => {
    expect(formatRelativeChange(11.3, 'en')).toBe('×12');
    expect(formatRelativeChange(9, 'en')).toBe('×10');
    expect(formatRelativeChange(5333.46, 'en')).toBe('×5,334');
    expect(formatRelativeChange(8.99, 'en')).toBe('+899%');
    expect(formatRelativeChange(-0.5, 'ko')).toBe('−50%');
    expect(CHANGE_MULTIPLE_FROM).toBe(10);
  });

  it('rounds changes to the shown precision before choosing the sign', () => {
    expect(formatSignedPoints(0.0014, 'en')).toBe('+0.14');
    expect(formatSignedPoints(-0.001, 'en')).toBe('−0.10');
    expect(formatSignedPoints(0.00004, 'en')).toBe('0');
    expect(formatSignedPoints(-0.00004, 'en')).toBe('0');
    expect(roundPointsChange(-0.00004)).toBe(0);
    expect(roundAbsoluteChange(0.004, 'ms', 'en')).toBe(0);
    expect(roundAbsoluteChange(-12, 'ms', 'en')).toBe(-12);
    expect(roundAbsoluteChange(0.00001, 'ratio', 'en')).toBe(0);
  });

  it('formats values by unit', () => {
    expect(formatValue(850, 'ms', 'en')).toBe('850ms');
    expect(formatValue(2, 'seconds', 'en')).toBe('2.00s');
    expect(formatValue(2048, 'bytes', 'en')).toBe('2KiB');
    expect(formatValue(1536, 'bytesPerSecond', 'en')).toBe('1.5KiB/s');
    expect(formatValue(0.25, 'ratio', 'en')).toBe('25.0%');
    expect(formatValue(25, 'percent', 'en')).toBe('25.0%');
    expect(formatValue(12.5, 'rate', 'en')).toBe('12.5/s');
    expect(formatValue(12345, 'count', 'en')).toBe('12,345');
    expect(formatValue(1.5, 'cores', 'en')).toBe('1.5');
  });

  it('shows the browser UTC offset of the instant (05 §2.0-9)', () => {
    const at = Date.UTC(2026, 10, 14, 0, 0, 0);
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(-540);
    expect(formatUtcOffset(at)).toBe('UTC+09:00');
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(210);
    expect(formatUtcOffset(at)).toBe('UTC−03:30');
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(0);
    expect(formatUtcOffset(at)).toBe('UTC');
    expect(formatDateTimeWithOffset(at, 'en')).toContain('(UTC)');
  });

  it('T-UI-097a shows the short time zone label of time columns and the time range (X-06)', () => {
    const at = Date.UTC(2026, 10, 14, 0, 0, 0);
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(-540);
    expect(formatUtcOffsetShort(at)).toBe('UTC+9');
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(-330);
    expect(formatUtcOffsetShort(at)).toBe('UTC+5:30');
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(210);
    expect(formatUtcOffsetShort(at)).toBe('UTC−3:30');
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(300);
    expect(formatUtcOffsetShort(at)).toBe('UTC−5');
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(0);
    expect(formatUtcOffsetShort(at)).toBe('UTC');
  });

  it('formats local date-times with seconds in one 24-hour form for every language', () => {
    const at = new Date(2026, 10, 14, 13, 5, 7).getTime();
    expect(formatDateTime(at, 'en')).toBe('2026-11-14 13:05:07');
    expect(formatDateTime(at, 'ko')).toBe('2026-11-14 13:05:07');
    expect(formatShortDateTime(at, 'ko')).toBe('11-14 13:05:07');
    expect(formatTime(new Date(2026, 0, 2, 7, 8, 9).getTime(), 'en')).toBe('07:08:09');
  });

  it('round-trips datetime-local input values in the browser time zone', () => {
    const at = new Date(2026, 10, 14, 9, 5, 7).getTime();
    expect(toDateTimeLocalValue(at)).toBe('2026-11-14T09:05:07');
    expect(parseDateTimeLocalValue('2026-11-14T09:05:07')).toBe(at);
    expect(parseDateTimeLocalValue('2026-11-14T09:05')).toBe(
      new Date(2026, 10, 14, 9, 5).getTime(),
    );
    expect(parseDateTimeLocalValue('')).toBeNull();
    expect(parseDateTimeLocalValue('2026-02-30T00:00')).toBeNull();
    expect(parseDateTimeLocalValue('not a date')).toBeNull();
  });
});
