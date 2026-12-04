// SPDX-License-Identifier: Apache-2.0

/**
 * Labels of the time axis of the uPlot charts, in the browser time zone and the screen locale,
 * 24-hour like the XLog axis and the tables (docs/15 §12). uPlot's own default writes US labels
 * ("4:50pm", "12/3/26") whatever the locale.
 *
 * - Ticks closer than a minute: "16:50:30"; otherwise "16:50".
 * - Ticks a day or more apart: the date only ("12. 03." in Korean, "12/03" in English).
 * - A range over several days: the date under the time where the day changes ("16:00\n12. 04.").
 */

const MINUTE_MS = 60_000;
const DAY_MS = 86_400_000;
const FORMAT_CACHE_LIMIT = 32;

const formats = new Map<string, Intl.DateTimeFormat>();

function format(locale: string, kind: 'seconds' | 'minutes' | 'day'): Intl.DateTimeFormat {
  const key = `${locale}|${kind}`;
  let cached = formats.get(key);
  if (cached === undefined) {
    if (formats.size >= FORMAT_CACHE_LIMIT) {
      formats.clear();
    }
    cached =
      kind === 'day'
        ? new Intl.DateTimeFormat(locale, { month: '2-digit', day: '2-digit' })
        : new Intl.DateTimeFormat(locale, {
            hour: '2-digit',
            minute: '2-digit',
            ...(kind === 'seconds' ? { second: '2-digit' } : {}),
            hourCycle: 'h23',
          });
    formats.set(key, cached);
  }
  return cached;
}

/**
 * The labels for the tick instants `splits` (epoch ms) spaced `incrementMs` apart.
 * Non-finite ticks get an empty label.
 */
export function timeAxisLabels(
  splits: readonly number[],
  incrementMs: number,
  locale: string,
): string[] {
  const dayFormat = format(locale, 'day');
  if (incrementMs >= DAY_MS) {
    return splits.map((ms) => (Number.isFinite(ms) ? dayFormat.format(ms) : ''));
  }
  const clock = format(locale, incrementMs < MINUTE_MS ? 'seconds' : 'minutes');
  const finite = splits.filter((ms) => Number.isFinite(ms));
  const first = finite[0];
  const last = finite[finite.length - 1];
  const multiDay =
    first !== undefined && last !== undefined && dayFormat.format(first) !== dayFormat.format(last);
  let previousDay: string | null = null;
  return splits.map((ms) => {
    if (!Number.isFinite(ms)) {
      return '';
    }
    const time = clock.format(ms);
    if (!multiDay) {
      return time;
    }
    const day = dayFormat.format(ms);
    const changed = day !== previousDay;
    previousDay = day;
    return changed ? `${time}\n${day}` : time;
  });
}
