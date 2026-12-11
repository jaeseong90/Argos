// SPDX-License-Identifier: Apache-2.0
//
// Y-axis perspectives of the XLog scatter (ADR-0011 C-331 (1), docs/15 §7.6): response time (the
// default) or one stored per-transaction measure, SQL time, outgoing call time, CPU time,
// connection wait, SQL count or outgoing call count. The point colour stays the response time
// status (C-324 (12)) in every perspective. Fetch time has no stored column and is not offered.
// A point whose value was not measured (CPU time on a virtual thread, docs/10 U-1) carries -1
// (NOT_MEASURED): it is not drawn in that perspective and counted in a note instead.
import type { XLogBuffer } from './XLogBuffer';

/** The perspectives, in the order of the selector; the URL key `y` takes these values. */
export const Y_FIELDS = [
  'elapsed',
  'sql_time_ms',
  'ext_time_ms',
  'cpu_time_ms',
  'dbc_wait_ms',
  'sql_count',
  'ext_count',
] as const;
export type YField = (typeof Y_FIELDS)[number];

/** The perspectives that are extra point columns (`fields` of docs/14 §4.5, §5.3). */
export type ExtraField = Exclude<YField, 'elapsed'>;
export const EXTRA_FIELDS: readonly ExtraField[] = [
  'sql_time_ms',
  'ext_time_ms',
  'cpu_time_ms',
  'dbc_wait_ms',
  'sql_count',
  'ext_count',
];

/** Value of an extra column for a point that does not have it (not measured or not loaded). */
export const NOT_MEASURED = -1;

/** True for a known perspective name (URL and API validation). */
export function isYField(value: unknown): value is YField {
  return typeof value === 'string' && (Y_FIELDS as readonly string[]).includes(value);
}

/** Counts (integers, no time unit) rather than durations in ms. */
export function isCountField(field: YField): boolean {
  return field === 'sql_count' || field === 'ext_count';
}

/**
 * The `fields` parameter of the points API and the `xlog` topic for a perspective: the one extra
 * column it needs, none for the response time (fetch only the needed column, C-331 (2)).
 */
export function fieldsParam(field: YField): ExtraField | undefined {
  return field === 'elapsed' ? undefined : field;
}

/** The column name the API uses for a perspective (`y` of `/xlog/groups`). */
export function apiYName(field: YField): string {
  return field === 'elapsed' ? 'elapsed_ms' : field;
}

/**
 * Points of [from, to] whose value in `field` is not measured (NOT_MEASURED): not drawn in that
 * perspective, counted in the chart's note. Always 0 for the response time.
 */
export function countNotMeasured(
  buffer: XLogBuffer,
  field: YField,
  from: number,
  to: number,
): number {
  if (field === 'elapsed') {
    return 0;
  }
  const values = buffer.column(field);
  const ts = buffer.ts;
  let hidden = 0;
  for (let logical = 0; logical < buffer.size; logical += 1) {
    const p = buffer.physical(logical);
    const t = ts[p] ?? 0;
    if (t >= from && t <= to && (values[p] ?? 0) < 0) {
      hidden += 1;
    }
  }
  return hidden;
}
