// SPDX-License-Identifier: Apache-2.0
//
// Value axes of the uPlot charts (docs/15 §13.1 "숫자·단위", ADR-0010 C-271 (3)). uPlot formats
// every tick on its own, so one axis could read "0ms" next to "10s", byte ticks landed on
// "4.66 GiB / 9.31 GiB" and count axes showed "0.5". Here an axis takes ONE unit, chosen from its
// largest tick, and one precision, chosen from the tick spacing:
//
// - durations (ms, seconds): ms, s, m or h; spacings 1-2-5 below a second, then 1, 2, 5, 10, 15,
//   30 s, 1, 2, 5, 10, 15, 30 min, 1, 2, 3, 6, 12, 24 h, so minute and hour ticks are round;
// - bytes: binary spacings (powers of two), B, KiB, MiB, GiB, TiB from the largest tick
//   ("0GiB 2GiB 4GiB 6GiB 8GiB"); bytes per second the same with "/s" ("0 512KiB/s 1MiB/s");
// - counts: whole spacings only, grouped below 10,000, compact above with one suffix for the axis
//   (K, M, B in English; 천, 만, 억 in Korean, from Intl);
// - ratios and percentages: "%" with the decimals the spacing needs; rates: "/s".
//
// No space between value and unit, like the rest of the UI. Zero is a plain "0" on every axis (not
// "0K", "0만", "0GiB" or "0s"): the unit is read from the other ticks.
//
// The top of a value axis is the next tick at or above the data (roundedAxisRange), so no line
// runs above the highest label and a 14 s peak gets "0 5s 10s 15s", not "0s 10s" with the line
// above the top label. The time axis keeps its labels about 90 px apart while they show seconds
// and 70 px otherwise (timeAxisSpace), so a wide chart never crams 31 labels.
import type { ValueUnit } from '../utils/format';

const SECOND = 1000;
const MINUTE = 60 * SECOND;
const HOUR = 60 * MINUTE;

/** 1-2-5 steps from 10^from to 10^to (inclusive). */
function oneTwoFive(from: number, to: number): number[] {
  const steps: number[] = [];
  for (let exponent = from; exponent <= to; exponent += 1) {
    for (const mantissa of [1, 2, 5]) {
      steps.push(Number((mantissa * 10 ** exponent).toPrecision(12)));
    }
  }
  return steps;
}

/** Duration spacings in ms: 1-2-5 below a second, then clock-friendly steps. */
const DURATION_INCRS_MS: readonly number[] = [
  ...oneTwoFive(-3, 2),
  SECOND,
  2 * SECOND,
  5 * SECOND,
  10 * SECOND,
  15 * SECOND,
  30 * SECOND,
  MINUTE,
  2 * MINUTE,
  5 * MINUTE,
  10 * MINUTE,
  15 * MINUTE,
  30 * MINUTE,
  HOUR,
  2 * HOUR,
  3 * HOUR,
  6 * HOUR,
  12 * HOUR,
  24 * HOUR,
  48 * HOUR,
  7 * 24 * HOUR,
];
const DURATION_INCRS_S: readonly number[] = DURATION_INCRS_MS.map((ms) => ms / SECOND);

/** Binary spacings: 1 B to 2^60 B. */
const BYTE_INCRS: readonly number[] = Array.from({ length: 61 }, (_, power) => 2 ** power);

/** Whole spacings for counts: 1, 2, 5, 10, ... 5e12. */
const COUNT_INCRS: readonly number[] = oneTwoFive(0, 12);

/** 1-2-5 spacings with decimals (rates, ratios, percentages, cores): 1e-6 ... 5e15. */
const DECIMAL_INCRS: readonly number[] = oneTwoFive(-6, 15);

const BYTE_UNITS = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB'] as const;

/**
 * The tick spacings uPlot may choose from for `unit`. Every axis gets an explicit list, so the
 * rounded axis top (roundedAxisRange) and uPlot pick the same spacing.
 */
export function axisIncrements(unit: ValueUnit): readonly number[] {
  switch (unit) {
    case 'ms':
      return DURATION_INCRS_MS;
    case 'seconds':
      return DURATION_INCRS_S;
    case 'bytes':
    case 'bytesPerSecond':
      return BYTE_INCRS;
    case 'count':
      return COUNT_INCRS;
    case 'bitsPerSecond':
    case 'percent':
    case 'ratio':
    case 'rate':
    case 'cores':
    case 'none':
      return DECIMAL_INCRS;
  }
}

/** Minimum space between value-axis ticks in CSS px (uPlot's default for y axes, set explicitly). */
export const VALUE_AXIS_SPACE = 30;

/**
 * The spacing uPlot chooses for a scale [min, max] drawn over `dim` CSS px with at least `space`
 * px between ticks (uPlot findIncr: start at the spacing closest to the ideal one, then the first
 * that leaves enough room), or null when none fits.
 */
export function findIncrement(
  min: number,
  max: number,
  incrs: readonly number[],
  dim: number,
  space: number,
): number | null {
  const delta = max - min;
  if (!(delta > 0) || !(dim > 0) || incrs.length === 0) {
    return null;
  }
  const ideal = (space / dim) * delta;
  let lo = 0;
  let hi = incrs.length - 1;
  while (hi - lo > 1) {
    const mid = (lo + hi) >> 1;
    if ((incrs[mid] ?? 0) < ideal) {
      lo = mid;
    } else {
      hi = mid;
    }
  }
  let index = ideal - (incrs[lo] ?? 0) <= (incrs[hi] ?? 0) - ideal ? lo : hi;
  for (; index < incrs.length; index += 1) {
    const incr = incrs[index] ?? 0;
    if ((dim * incr) / delta >= space) {
      return incr;
    }
  }
  return null;
}

/** A multiple of a spacing without floating-point noise (0.30000000000000004 → 0.3). */
function clean(value: number): number {
  return Number(value.toPrecision(12));
}

/**
 * The range of a value axis: from 0 (or below it for negative data) to the first tick at or above
 * the largest value, with the spacing uPlot will choose for that range (docs/15 §13.1). Without
 * data, or with only zeros, the axis is [0, 1] rounded the same way.
 */
export function roundedAxisRange(
  dataMin: number | null,
  dataMax: number | null,
  incrs: readonly number[],
  dim: number,
  space: number = VALUE_AXIS_SPACE,
): [number, number] {
  return roundedAxisScale(dataMin, dataMax, incrs, dim, space).range;
}

/** A rounded value axis: its range and the tick spacing that range was rounded to. */
export interface RoundedAxisScale {
  readonly range: [number, number];
  /** The spacing the range ends on (null when no spacing fits the height). */
  readonly incr: number | null;
}

/**
 * roundedAxisRange with the spacing it settled on. The chart draws the ticks with that same
 * spacing (axisSplits), so the top of the range is always a labelled tick even when uPlot would
 * pick another spacing for the laid-out plot (UI review round 4: the first range was computed
 * before the plot height was known).
 */
export function roundedAxisScale(
  dataMin: number | null,
  dataMax: number | null,
  incrs: readonly number[],
  dim: number,
  space: number = VALUE_AXIS_SPACE,
): RoundedAxisScale {
  const low0 = Math.min(0, dataMin !== null && Number.isFinite(dataMin) ? dataMin : 0);
  const high0 = dataMax !== null && Number.isFinite(dataMax) && dataMax > low0 ? dataMax : low0 + 1;
  let low = low0;
  let high = high0;
  let settled: number | null = null;
  // The spacing depends on the range and the range on the spacing: a few rounds settle it.
  for (let round = 0; round < 4; round += 1) {
    const incr = findIncrement(low, high, incrs, dim, space);
    if (incr === null) {
      break;
    }
    settled = incr;
    const nextHigh = clean(Math.ceil(high0 / incr - 1e-9) * incr);
    const nextLow = low0 < 0 ? clean(Math.floor(low0 / incr + 1e-9) * incr) : low0;
    if (nextHigh === high && nextLow === low) {
      break;
    }
    high = nextHigh;
    low = nextLow;
  }
  // The range ends on a whole multiple of this spacing, so the ticks use it.
  return { range: [low, high], incr: settled };
}

/** Most ticks axisSplits draws; a spacing that would need more falls back to uPlot's. */
const MAX_AXIS_TICKS = 40;

/**
 * Tick positions from the first multiple of `incr` at or above `min` up to `max`, without
 * floating-point noise; null when `incr` does not suit the range (not positive, or too many ticks).
 */
export function axisSplits(min: number, max: number, incr: number | null): number[] | null {
  if (incr === null || !(incr > 0) || !Number.isFinite(min) || !Number.isFinite(max)) {
    return null;
  }
  if (max < min || (max - min) / incr > MAX_AXIS_TICKS) {
    return null;
  }
  const splits: number[] = [];
  for (let step = Math.ceil(min / incr - 1e-9); ; step += 1) {
    const value = clean(step * incr);
    if (value > max + incr * 1e-9) {
      break;
    }
    splits.push(value);
  }
  return splits;
}

/** Largest time-axis step whose labels still carry seconds ("16:50:30"). */
const LAST_SECONDS_STEP_MS = 30_000;

/**
 * Minimum space between time-axis labels in CSS px: about 90 px while the labels carry seconds
 * ("16:50:30", the step would stay below a minute at 70 px) and 70 px otherwise ("16:50").
 */
export function timeAxisSpace(min: number, max: number, dim: number): number {
  const span = max - min;
  if (!(span > 0) || !(dim > 0)) {
    return 70;
  }
  return (LAST_SECONDS_STEP_MS * dim) / span >= 70 ? 90 : 70;
}

/** Decimals needed to write `step` exactly (at most 4). */
export function decimalsFor(step: number): number {
  const abs = Math.abs(step);
  if (!Number.isFinite(abs) || abs === 0) {
    return 0;
  }
  for (let digits = 0; digits < 4; digits += 1) {
    const scaled = abs * 10 ** digits;
    if (Math.abs(Math.round(scaled) - scaled) < 1e-6 * Math.max(1, scaled)) {
      return digits;
    }
  }
  return 4;
}

const NUMBER_FORMATS = new Map<string, Intl.NumberFormat>();

function fixed(value: number, digits: number, locale: string): string {
  const key = `${locale}|${String(digits)}`;
  let format = NUMBER_FORMATS.get(key);
  if (format === undefined) {
    if (NUMBER_FORMATS.size >= 64) {
      NUMBER_FORMATS.clear();
    }
    format = new Intl.NumberFormat(locale, {
      minimumFractionDigits: digits,
      maximumFractionDigits: digits,
    });
    NUMBER_FORMATS.set(key, format);
  }
  return format.format(value);
}

interface CompactUnit {
  readonly divisor: number;
  /** Parts of "1<suffix>" in the locale; the integer part is replaced by the value. */
  readonly parts: readonly Intl.NumberFormatPart[];
}

const COMPACT_UNITS = new Map<string, readonly CompactUnit[]>();

/** The locale's compact units (1K, 1M, 1B / 1천, 1만, 1억), largest first. */
function compactUnits(locale: string): readonly CompactUnit[] {
  let units = COMPACT_UNITS.get(locale);
  if (units === undefined) {
    const format = new Intl.NumberFormat(locale, {
      notation: 'compact',
      maximumFractionDigits: 0,
    });
    units = [1e12, 1e9, 1e8, 1e6, 1e4, 1e3]
      .map((divisor) => ({ divisor, parts: format.formatToParts(divisor) }))
      .filter(
        ({ parts }) =>
          parts.some((part) => part.type === 'compact') &&
          parts
            .filter((part) => part.type === 'integer')
            .map((part) => part.value)
            .join('') === '1',
      );
    if (COMPACT_UNITS.size >= 16) {
      COMPACT_UNITS.clear();
    }
    COMPACT_UNITS.set(locale, units);
  }
  return units;
}

/** Largest finite |tick| (0 when none). */
function largest(splits: readonly number[]): number {
  let max = 0;
  for (const value of splits) {
    if (Number.isFinite(value)) {
      max = Math.max(max, Math.abs(value));
    }
  }
  return max;
}

/** Ticks written as `<number><suffix>` with one scale and one precision. */
function scaled(
  splits: readonly number[],
  incr: number,
  divisor: number,
  suffix: string,
  locale: string,
): string[] {
  const digits = decimalsFor(incr / divisor);
  return splits.map((value) => {
    if (!Number.isFinite(value)) {
      return '';
    }
    if (value === 0) {
      return '0';
    }
    return `${fixed(value / divisor, digits, locale)}${suffix}`;
  });
}

/** Counts and plain numbers: grouped below 10,000, one compact suffix above. */
function plain(splits: readonly number[], incr: number, locale: string, suffix = ''): string[] {
  const max = largest(splits);
  if (max >= 10_000) {
    const unit = compactUnits(locale).find((candidate) => candidate.divisor <= max);
    if (unit !== undefined) {
      const digits = decimalsFor(incr / unit.divisor);
      return splits.map((value) => {
        if (!Number.isFinite(value)) {
          return '';
        }
        if (value === 0) {
          return '0';
        }
        const number = fixed(value / unit.divisor, digits, locale);
        return `${unit.parts.map((part) => (part.type === 'integer' ? number : part.value)).join('')}${suffix}`;
      });
    }
  }
  return scaled(splits, incr, 1, suffix, locale);
}

function durations(splits: readonly number[], incrMs: number, locale: string): string[] {
  const max = largest(splits);
  const [divisor, suffix] =
    max >= HOUR
      ? [HOUR, 'h']
      : max >= MINUTE
        ? [MINUTE, 'm']
        : max >= SECOND
          ? [SECOND, 's']
          : [1, 'ms'];
  return scaled(splits, incrMs, divisor, suffix, locale);
}

function bytes(splits: readonly number[], incr: number, locale: string, suffix = ''): string[] {
  const max = largest(splits);
  let index = 0;
  while (index < BYTE_UNITS.length - 1 && max >= 1024 ** (index + 1)) {
    index += 1;
  }
  return scaled(splits, incr, 1024 ** index, `${BYTE_UNITS[index] ?? 'B'}${suffix}`, locale);
}

const BIT_UNITS = ['bps', 'Kbps', 'Mbps', 'Gbps', 'Tbps', 'Pbps'] as const;

/** Bit rates with decimal (SI) prefixes, one prefix for the whole axis (ADR-0011 C-307). */
function bits(splits: readonly number[], incr: number, locale: string): string[] {
  const max = largest(splits);
  let index = 0;
  while (index < BIT_UNITS.length - 1 && max >= 1000 ** (index + 1)) {
    index += 1;
  }
  return scaled(splits, incr, 1000 ** index, BIT_UNITS[index] ?? 'bps', locale);
}

/**
 * The labels of the value-axis ticks `splits` spaced `incr` apart, in `unit`: one unit and one
 * precision for the whole axis. Non-finite ticks get an empty label.
 */
export function axisTickLabels(
  splits: readonly number[],
  incr: number,
  unit: ValueUnit,
  locale: string,
): string[] {
  switch (unit) {
    case 'ms':
      return durations(splits, incr, locale);
    case 'seconds':
      return durations(
        splits.map((value) => value * SECOND),
        incr * SECOND,
        locale,
      );
    case 'bytes':
      return bytes(splits, incr, locale);
    case 'bytesPerSecond':
      return bytes(splits, incr, locale, '/s');
    case 'bitsPerSecond':
      return bits(splits, incr, locale);
    case 'ratio':
      return scaled(
        splits.map((value) => value * 100),
        incr * 100,
        1,
        '%',
        locale,
      );
    case 'percent':
      return scaled(splits, incr, 1, '%', locale);
    case 'rate':
      return plain(splits, incr, locale, '/s');
    case 'count':
    case 'none':
      return plain(splits, incr, locale);
    case 'cores':
      return scaled(splits, incr, 1, '', locale);
  }
}
