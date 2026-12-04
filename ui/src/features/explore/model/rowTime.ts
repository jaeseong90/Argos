// SPDX-License-Identifier: Apache-2.0
//
// The date-time of a transaction list row (explorer, related transactions of the statistics).

/**
 * Month, day and time of day with seconds in the browser time zone, the month as a word so the
 * date reads the same in every locale ("Dec 3 07:54:43", "12월 3일 07:54:43"; "12-03" was
 * ambiguous in English, round 3 review P2): the list's range is bounded and its year is in the
 * range picker. Also used by the related-transaction lists of the statistics screens.
 */
export function formatRowTime(epochMs: number, locale: string): string {
  const date = new Date(epochMs);
  if (Number.isNaN(date.getTime())) {
    return '';
  }
  const parts = new Intl.DateTimeFormat(locale, {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23',
  }).formatToParts(date);
  const part = (type: Intl.DateTimeFormatPartTypes): string =>
    parts.find((p) => p.type === type)?.value ?? '';
  const day = /^ko/i.test(locale)
    ? `${part('month')} ${part('day')}일`
    : `${part('month')} ${part('day')}`;
  return `${day} ${part('hour')}:${part('minute')}:${part('second')}`;
}
