// SPDX-License-Identifier: Apache-2.0
//
// Number, duration, byte, percent and time formatting shared by components, charts and screens
// (docs/15 §12 "포맷"). Every function takes the UI language (i18n.resolvedLanguage) so that
// grouping and decimal separators follow it; times are shown in the browser time zone with the UTC
// offset available for tooltips (05 §2.0-9). Missing values are not handled here: use
// utils/missing.ts (T-UI-007) before formatting.

/** Units the shared components know how to format. */
export type ValueUnit =
  | 'count'
  | 'ms'
  | 'bytes'
  | 'bytesPerSecond'
  | 'bitsPerSecond'
  | 'percent'
  | 'ratio'
  | 'rate'
  | 'seconds'
  | 'cores'
  | 'none';

const NUMBER_FORMATS = new Map<string, Intl.NumberFormat>();
/** Bound for the formatter cache: a handful of languages times a few option sets. */
const NUMBER_FORMAT_CACHE_LIMIT = 64;

function numberFormat(locale: string, options: Intl.NumberFormatOptions): Intl.NumberFormat {
  const key = `${locale}|${JSON.stringify(options)}`;
  let format = NUMBER_FORMATS.get(key);
  if (format === undefined) {
    if (NUMBER_FORMATS.size >= NUMBER_FORMAT_CACHE_LIMIT) {
      NUMBER_FORMATS.clear();
    }
    format = new Intl.NumberFormat(locale, options);
    NUMBER_FORMATS.set(key, format);
  }
  return format;
}

/**
 * Formats a plain number with grouping: integers without decimals, other values with up to
 * `maxFractionDigits` (default: 2 below 10, 1 below 1,000, none above).
 */
export function formatNumber(value: number, locale: string, maxFractionDigits?: number): string {
  const abs = Math.abs(value);
  const digits =
    maxFractionDigits ?? (Number.isInteger(value) ? 0 : abs < 10 ? 2 : abs < 1000 ? 1 : 0);
  return numberFormat(locale, { maximumFractionDigits: digits }).format(value);
}

/** Counts from this size on are shown compactly ("1.2M"); below it they are exact ("77,812"). */
export const COMPACT_COUNT_FROM = 1_000_000;

/**
 * Formats a count: exactly with grouping below one million ("77,812"), compactly with one fixed
 * decimal above ("1.2M" / "123.5만"). One rule for every count, so a column never mixes "77.8K"
 * with "5,596" (docs/15 §13.1 "숫자·단위").
 */
export function formatCount(value: number, locale: string): string {
  if (Math.abs(value) < COMPACT_COUNT_FROM) {
    return formatNumber(value, locale);
  }
  return numberFormat(locale, {
    notation: 'compact',
    minimumFractionDigits: 1,
    maximumFractionDigits: 1,
  }).format(value);
}

const SECOND = 1000;
const MINUTE = 60 * SECOND;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;

/** Fixed fraction digits of a number (min = max), so a column keeps one precision. */
function fixed(value: number, locale: string, digits: number): string {
  return numberFormat(locale, {
    minimumFractionDigits: digits,
    maximumFractionDigits: digits,
  }).format(value);
}

/**
 * Formats a duration in milliseconds the way docs/15 §12 shows it, with no space before the unit
 * and a fixed precision per magnitude, so values of one column line up ("850ms", "1.00s",
 * "2.37s", "12.3s", "3m 12s", "2h 5m", "3d 4h"). Below 1 ms up to two decimals ("0.42ms"),
 * below 10 ms up to one ("5.3ms"). Negative durations keep their sign.
 */
export function formatDuration(ms: number, locale: string): string {
  if (ms < 0) {
    return `-${formatDuration(-ms, locale)}`;
  }
  if (ms < 1) {
    return `${numberFormat(locale, { maximumFractionDigits: 2 }).format(ms)}ms`;
  }
  if (ms < 10) {
    return `${numberFormat(locale, { maximumFractionDigits: 1 }).format(ms)}ms`;
  }
  // Rounded first: 999.6 ms is "1.00s", not "1,000ms".
  if (Math.round(ms) < SECOND) {
    return `${numberFormat(locale, { maximumFractionDigits: 0 }).format(ms)}ms`;
  }
  if (Math.round(ms / 100) < 100) {
    return `${fixed(ms / SECOND, locale, 2)}s`;
  }
  if (Math.round(ms / 100) < 600) {
    return `${fixed(ms / SECOND, locale, 1)}s`;
  }
  // Whole seconds from here on (59.96 s is "1m", not "0m 59s").
  const total = Math.round(ms / SECOND) * SECOND;
  if (total < HOUR) {
    const minutes = Math.floor(total / MINUTE);
    const seconds = Math.floor((total % MINUTE) / SECOND);
    return seconds === 0 ? `${String(minutes)}m` : `${String(minutes)}m ${String(seconds)}s`;
  }
  if (total < DAY) {
    const hours = Math.floor(total / HOUR);
    const minutes = Math.floor((total % HOUR) / MINUTE);
    return minutes === 0 ? `${String(hours)}h` : `${String(hours)}h ${String(minutes)}m`;
  }
  const days = Math.floor(total / DAY);
  const hours = Math.floor((total % DAY) / HOUR);
  return hours === 0 ? `${String(days)}d` : `${String(days)}d ${String(hours)}h`;
}

const BYTE_UNITS = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB'] as const;

/** Formats a byte count with binary (IEC) units and no space before the unit: "512B", "1.5KiB", "3.25GiB". */
export function formatBytes(bytes: number, locale: string): string {
  const sign = bytes < 0 ? '-' : '';
  let value = Math.abs(bytes);
  let unit = 0;
  while (value >= 1024 && unit < BYTE_UNITS.length - 1) {
    value /= 1024;
    unit += 1;
  }
  const digits = unit === 0 ? 0 : value < 10 ? 2 : value < 100 ? 1 : 0;
  const text = numberFormat(locale, { maximumFractionDigits: digits }).format(value);
  return `${sign}${text}${BYTE_UNITS[unit] ?? 'B'}`;
}

const BIT_RATE_UNITS = ['bps', 'Kbps', 'Mbps', 'Gbps', 'Tbps', 'Pbps'] as const;

/**
 * Formats a bit rate with decimal (SI) units the way network equipment states them, no space
 * before the unit: "0bps", "950bps", "12.5Kbps", "1.24Gbps" (network interfaces, ADR-0011 C-307).
 */
export function formatBitRate(bitsPerSecond: number, locale: string): string {
  const sign = bitsPerSecond < 0 ? '-' : '';
  let value = Math.abs(bitsPerSecond);
  let unit = 0;
  while (value >= 1000 && unit < BIT_RATE_UNITS.length - 1) {
    value /= 1000;
    unit += 1;
  }
  const digits = unit === 0 ? 0 : value < 10 ? 2 : value < 100 ? 1 : 0;
  const text = numberFormat(locale, { maximumFractionDigits: digits }).format(value);
  return `${sign}${text}${BIT_RATE_UNITS[unit] ?? 'bps'}`;
}

/**
 * Fraction digits of a percentage by magnitude: 2 below 10 %, 1 below 100 %, none above, so the
 * error rates of one column read "0.99%", "1.20%", "1.06%" (never "1%" next to "1.06%").
 */
export function percentDigits(percent: number): number {
  const abs = Math.abs(percent);
  return abs < 10 ? 2 : abs < 100 ? 1 : 0;
}

/**
 * Formats a ratio (0.0123) as a percentage ("1.23%") with fixed fraction digits: `fractionDigits`
 * when given, otherwise by magnitude (percentDigits). Zero is "0%".
 */
export function formatPercent(ratio: number, locale: string, fractionDigits?: number): string {
  const digits = fractionDigits ?? (ratio === 0 ? 0 : percentDigits(ratio * 100));
  return numberFormat(locale, {
    style: 'percent',
    maximumFractionDigits: digits,
    minimumFractionDigits: digits,
  }).format(ratio);
}

/**
 * Formats a per-second rate with fixed fraction digits by magnitude ("1.23/s", "48.6/s",
 * "1,234/s"); zero is "0/s".
 */
export function formatRate(perSecond: number, locale: string): string {
  if (perSecond === 0) {
    return '0/s';
  }
  const abs = Math.abs(perSecond);
  return `${fixed(perSecond, locale, abs < 10 ? 2 : abs < 1000 ? 1 : 0)}/s`;
}

const MINUS_SIGN = '−';

/**
 * A relative change rounded to the precision it is shown with (0.1 % below 10 %, 1 % above).
 * Sign, arrow and colour are chosen from this value, so a change shown as "0%" is neutral.
 */
export function roundRelativeChange(ratio: number): number {
  const percent = ratio * 100;
  const digits = Math.abs(percent) < 10 ? 1 : 0;
  const rounded = Number(percent.toFixed(digits));
  return rounded === 0 ? 0 : rounded / 100;
}

/**
 * Formats a relative change (0.12 → "+12%", -0.05 → "−5%", 0.0004 → "0%"). Uses U+2212 MINUS
 * SIGN so the sign is as wide as the plus sign in tabular numbers.
 */
export function formatSignedPercent(ratio: number, locale: string): string {
  const percent = roundRelativeChange(ratio) * 100;
  const abs = Math.abs(percent);
  const text = numberFormat(locale, { maximumFractionDigits: abs < 10 ? 1 : 0 }).format(abs);
  if (percent === 0) {
    return `${text}%`;
  }
  return `${percent > 0 ? '+' : MINUS_SIGN}${text}%`;
}

/**
 * From this multiple on (the value is ten times its basis or more: +900 %) a relative change
 * reads as a multiple ("×12"): a percentage that large against a small basis says nothing more.
 */
export const CHANGE_MULTIPLE_FROM = 10;

/**
 * Formats a relative change for display: a signed percentage ("+12%", "−5%", "0%"), or a multiple
 * from ten times on (11.3 → "×12"), for every change shown in a delta (DeltaValue, tiles, tables).
 */
export function formatRelativeChange(ratio: number, locale: string): string {
  const multiple = 1 + ratio;
  if (Number.isFinite(multiple) && multiple >= CHANGE_MULTIPLE_FROM) {
    return `×${numberFormat(locale, { maximumFractionDigits: 0 }).format(multiple)}`;
  }
  return formatSignedPercent(ratio, locale);
}

/** Fraction digits of a change in percentage points. */
const POINT_DIGITS = 2;

/**
 * A difference of two ratios (0.0014) rounded to the shown percentage points (0.01 pp), as a
 * ratio again; a difference that rounds to zero is 0 (neutral, no arrow).
 */
export function roundPointsChange(difference: number): number {
  const points = Number((difference * 100).toFixed(POINT_DIGITS));
  return points === 0 ? 0 : points / 100;
}

/**
 * The signed number of a change in percentage points without its unit (0.0014 → "+0.14",
 * -0.001 → "−0.10", 0.00004 → "0"); the unit ("pp", "%p") comes from the locale.
 */
export function formatSignedPoints(difference: number, locale: string): string {
  const points = roundPointsChange(difference) * 100;
  if (points === 0) {
    return '0';
  }
  return `${points > 0 ? '+' : MINUS_SIGN}${fixed(Math.abs(points), locale, POINT_DIGITS)}`;
}

/**
 * An absolute change rounded to the precision `formatValue` shows it with: 0 when its shown
 * magnitude has no non-zero digit ("0ms", "0.00%"), otherwise the change itself.
 */
export function roundAbsoluteChange(difference: number, unit: ValueUnit, locale: string): number {
  return /[1-9]/.test(formatValue(Math.abs(difference), unit, locale)) ? difference : 0;
}

/** Formats a value in `unit`. Missing values must be handled by the caller (utils/missing.ts). */
export function formatValue(value: number, unit: ValueUnit, locale: string): string {
  switch (unit) {
    case 'ms':
      return formatDuration(value, locale);
    case 'seconds':
      return formatDuration(value * SECOND, locale);
    case 'bytes':
      return formatBytes(value, locale);
    case 'bytesPerSecond':
      return `${formatBytes(value, locale)}/s`;
    case 'bitsPerSecond':
      return formatBitRate(value, locale);
    case 'percent':
      return formatPercent(value / 100, locale);
    case 'ratio':
      return formatPercent(value, locale);
    case 'rate':
      return formatRate(value, locale);
    case 'count':
      return formatCount(value, locale);
    case 'cores':
    case 'none':
      return formatNumber(value, locale);
  }
}

/**
 * The UTC offset of the browser time zone at `epochMs` ("UTC+09:00", "UTC−03:30", "UTC").
 * Offsets change with daylight saving time, so pass the instant being shown.
 */
export function formatUtcOffset(epochMs: number): string {
  const offsetMinutes = -new Date(epochMs).getTimezoneOffset();
  if (offsetMinutes === 0) {
    return 'UTC';
  }
  const sign = offsetMinutes > 0 ? '+' : '−';
  const abs = Math.abs(offsetMinutes);
  const hours = String(Math.floor(abs / 60)).padStart(2, '0');
  const minutes = String(abs % 60).padStart(2, '0');
  return `UTC${sign}${hours}:${minutes}`;
}

/**
 * The short UTC offset of the browser time zone at `epochMs` ("UTC+9", "UTC+5:30", "UTC−3",
 * "UTC"): the time zone label next to times people read, in the time column headers of every
 * table and in the time range control (readability audit X-06, ADR-0010 C-283). The full form
 * with minutes (formatUtcOffset) stays in the absolute-time tooltips.
 */
export function formatUtcOffsetShort(epochMs: number): string {
  const offsetMinutes = -new Date(epochMs).getTimezoneOffset();
  if (offsetMinutes === 0) {
    return 'UTC';
  }
  const sign = offsetMinutes > 0 ? '+' : '−';
  const abs = Math.abs(offsetMinutes);
  const minutes = abs % 60;
  const hours = String(Math.floor(abs / 60));
  return minutes === 0
    ? `UTC${sign}${hours}`
    : `UTC${sign}${hours}:${String(minutes).padStart(2, '0')}`;
}

const DATE_TIME_PARTS = new Map<string, Intl.DateTimeFormat>();

/** The 2-digit, 24-hour date and time parts of an instant in the browser time zone. */
function dateTimeParts(epochMs: number, locale: string): Record<string, string> {
  let format = DATE_TIME_PARTS.get(locale);
  if (format === undefined) {
    if (DATE_TIME_PARTS.size >= NUMBER_FORMAT_CACHE_LIMIT) {
      DATE_TIME_PARTS.clear();
    }
    format = new Intl.DateTimeFormat(locale, {
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hourCycle: 'h23',
      numberingSystem: 'latn',
    });
    DATE_TIME_PARTS.set(locale, format);
  }
  const parts: Record<string, string> = {};
  for (const part of format.formatToParts(epochMs)) {
    parts[part.type] = part.value;
  }
  return parts;
}

/**
 * Local date and time with seconds in the browser time zone (docs/15 §12), in one unambiguous
 * 24-hour form for every UI language: "2026-12-03 07:57:47" (year first, ISO 8601 order).
 */
export function formatDateTime(epochMs: number, locale = 'en'): string {
  const p = dateTimeParts(epochMs, locale);
  return `${p.year ?? ''}-${p.month ?? ''}-${p.day ?? ''} ${p.hour ?? ''}:${p.minute ?? ''}:${p.second ?? ''}`;
}

/**
 * Month, day and time of day with seconds ("12-03 07:57:47"), for lists whose range is bounded
 * and shown with its year elsewhere (XLog list, transaction explorer). Same order as
 * formatDateTime.
 */
export function formatShortDateTime(epochMs: number, locale = 'en'): string {
  const p = dateTimeParts(epochMs, locale);
  return `${p.month ?? ''}-${p.day ?? ''} ${p.hour ?? ''}:${p.minute ?? ''}:${p.second ?? ''}`;
}

/** Local 24-hour time with seconds ("07:57:47"), for axes and tooltips inside one day. */
export function formatTime(epochMs: number, locale = 'en'): string {
  const p = dateTimeParts(epochMs, locale);
  return `${p.hour ?? ''}:${p.minute ?? ''}:${p.second ?? ''}`;
}

/** Local date-time followed by the UTC offset, for absolute-time tooltips (05 §2.0-9). */
export function formatDateTimeWithOffset(epochMs: number, locale: string): string {
  return `${formatDateTime(epochMs, locale)} (${formatUtcOffset(epochMs)})`;
}

/**
 * The value of an `<input type="datetime-local" step="1">` for an instant, in the browser time
 * zone ("2026-11-14T09:05:07").
 */
export function toDateTimeLocalValue(epochMs: number): string {
  const date = new Date(epochMs);
  const pad = (n: number): string => String(n).padStart(2, '0');
  return (
    `${String(date.getFullYear()).padStart(4, '0')}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}` +
    `T${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
  );
}

/**
 * Parses the value of an `<input type="datetime-local">` (browser time zone) into epoch ms, or
 * null when it is empty or invalid.
 */
export function parseDateTimeLocalValue(value: string): number | null {
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?$/.exec(value);
  if (match === null) {
    return null;
  }
  const [, y, mo, d, h, mi, s] = match;
  const date = new Date(
    Number(y),
    Number(mo) - 1,
    Number(d),
    Number(h),
    Number(mi),
    s === undefined ? 0 : Number(s),
  );
  const epoch = date.getTime();
  if (Number.isNaN(epoch) || date.getMonth() !== Number(mo) - 1 || date.getDate() !== Number(d)) {
    return null;
  }
  return epoch;
}
