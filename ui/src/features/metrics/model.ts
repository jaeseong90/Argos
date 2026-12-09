// SPDX-License-Identifier: Apache-2.0
//
// The metric query model shared by the metrics explorer (/metrics) and the dashboard's metric query
// widget (docs/15 §9.21, ADR-0011 C-295 (2)): one query is a metric name, filters (a tag or label
// key to accepted values), a time aggregation, a space aggregation and group-by keys, the shape of
// `POST /metrics/query` (docs/14 §4.24). This module checks the limits of the API before a request,
// writes and reads the queries of the explorer's URL (`mq`, compact JSON checked strictly: an
// invalid URL falls back to an empty explorer), and computes the legend values of a result.
import {
  COUNTER_TIME_AGGREGATIONS,
  MAX_FILTER_KEYS,
  MAX_FILTER_VALUES,
  MAX_GROUP_BY,
  RESERVED_TAG_KEYS,
  SPACE_AGGREGATIONS,
  TIME_AGGREGATIONS,
  type MetricQueryItem,
  type MetricQueryResult,
  type SpaceAggregation,
  type TimeAggregation,
} from '../../api/metrics';
import { z } from '../../app/zod';
import type { ValueUnit } from '../../utils/format';

/** Labels of the queries of the explorer and of a widget (a, b, c, d). */
export const QUERY_LABELS = ['a', 'b', 'c', 'd'] as const;

/** Queries of the explorer and of one widget. */
export const MAX_EXPLORER_QUERIES = 4;
/** Longest `mq` value the explorer writes (the URL writer refuses URLs over 2 KB). */
export const MAX_URL_QUERY_CHARS = 1500;
/** A metric name (MetricTags.NAME). */
export const METRIC_NAME = /^[a-z_][a-z0-9_]{0,127}$/;
/** A tag or label key (MetricTags.KEY). */
export const TAG_KEY = /^[a-z_][a-z0-9_]{0,31}$/;
/** Longest filter value. */
export const MAX_VALUE_CHARS = 256;
/** Lines one chart draws at most (the legend table lists every series). */
export const MAX_CHART_LINES = 20;

/** One query of the editor. */
export interface MetricQuerySpec {
  readonly name: string;
  readonly filters: Readonly<Record<string, readonly string[]>>;
  readonly time: TimeAggregation;
  readonly space: SpaceAggregation;
  readonly groupBy: readonly string[];
}

/** A new empty query. */
export function emptySpec(): MetricQuerySpec {
  return { name: '', filters: {}, time: 'avg', space: 'avg', groupBy: [] };
}

/** Whether a key is a reserved entity tag key (env, team, service, ...). */
export function isReservedKey(key: string): boolean {
  return (RESERVED_TAG_KEYS as readonly string[]).includes(key);
}

/** Why a query cannot run yet (keys of metrics:invalid.*), or null. */
export type SpecProblem = 'name' | 'filterKeys' | 'filterValues' | 'groupBy' | 'counterAggregation';

/** The first problem of a query against the API limits, or null when it may run. */
export function specProblem(spec: MetricQuerySpec, kind?: string | null): SpecProblem | null {
  if (!METRIC_NAME.test(spec.name)) {
    return 'name';
  }
  const keys = Object.keys(spec.filters);
  if (keys.length > MAX_FILTER_KEYS || keys.some((k) => !TAG_KEY.test(k))) {
    return 'filterKeys';
  }
  for (const values of Object.values(spec.filters)) {
    if (
      values.length === 0 ||
      values.length > MAX_FILTER_VALUES ||
      values.some((v) => v === '' || v.length > MAX_VALUE_CHARS)
    ) {
      return 'filterValues';
    }
  }
  if (
    spec.groupBy.length > MAX_GROUP_BY ||
    new Set(spec.groupBy).size !== spec.groupBy.length ||
    spec.groupBy.some((k) => !TAG_KEY.test(k))
  ) {
    return 'groupBy';
  }
  if (kind === 'counter' && !COUNTER_TIME_AGGREGATIONS.includes(spec.time)) {
    return 'counterAggregation';
  }
  return null;
}

/** The request item of a query (empty filters and group-by left out). */
export function toRequestItem(spec: MetricQuerySpec, id: string): MetricQueryItem {
  const item: MetricQueryItem = {
    id,
    name: spec.name,
    time_aggregation: spec.time,
    space_aggregation: spec.space,
  };
  const keys = Object.keys(spec.filters);
  if (keys.length > 0) {
    item.filters = Object.fromEntries(keys.map((k) => [k, [...(spec.filters[k] ?? [])]]));
  }
  if (spec.groupBy.length > 0) {
    item.group_by = [...spec.groupBy];
  }
  return item;
}

/** The query with one filter value added (a key at most 32 values; a new key at most 20 keys). */
export function withFilter(spec: MetricQuerySpec, key: string, value: string): MetricQuerySpec {
  const current = spec.filters[key] ?? [];
  if (current.includes(value)) {
    return spec;
  }
  if (current.length === 0 && Object.keys(spec.filters).length >= MAX_FILTER_KEYS) {
    return spec;
  }
  if (current.length >= MAX_FILTER_VALUES) {
    return spec;
  }
  return { ...spec, filters: { ...spec.filters, [key]: [...current, value] } };
}

/** The query without one filter value (a key without values is removed). */
export function withoutFilter(spec: MetricQuerySpec, key: string, value: string): MetricQuerySpec {
  const filters: Record<string, readonly string[]> = {};
  for (const [k, values] of Object.entries(spec.filters)) {
    const rest = k === key ? values.filter((v) => v !== value) : values;
    if (rest.length > 0) {
      filters[k] = rest;
    }
  }
  return { ...spec, filters };
}

// ---------------------------------------------------------------------------------------------
// URL form (`mq`)
// ---------------------------------------------------------------------------------------------

const urlSpec = z
  .object({
    n: z.string().regex(METRIC_NAME),
    f: z
      .record(
        z.string().regex(TAG_KEY),
        z.array(z.string().min(1).max(MAX_VALUE_CHARS)).min(1).max(MAX_FILTER_VALUES),
      )
      .optional(),
    t: z.enum(TIME_AGGREGATIONS).optional(),
    s: z.enum(SPACE_AGGREGATIONS).optional(),
    g: z.array(z.string().regex(TAG_KEY)).max(MAX_GROUP_BY).optional(),
  })
  .strict();

const urlSpecs = z.array(urlSpec).min(1).max(MAX_EXPLORER_QUERIES);

/** The `mq` value of the queries (only those with a name), or undefined (none, or too long). */
export function writeUrlQueries(specs: readonly MetricQuerySpec[]): string | undefined {
  const named = specs.filter((s) => METRIC_NAME.test(s.name)).slice(0, MAX_EXPLORER_QUERIES);
  if (named.length === 0) {
    return undefined;
  }
  const compact = named.map((s) => {
    const out: Record<string, unknown> = { n: s.name };
    if (Object.keys(s.filters).length > 0) {
      out.f = s.filters;
    }
    if (s.time !== 'avg') {
      out.t = s.time;
    }
    if (s.space !== 'avg') {
      out.s = s.space;
    }
    if (s.groupBy.length > 0) {
      out.g = s.groupBy;
    }
    return out;
  });
  const text = JSON.stringify(compact);
  return text.length > MAX_URL_QUERY_CHARS ? undefined : text;
}

/** The queries of an `mq` value; an absent or invalid value gives null (an empty explorer). */
export function readUrlQueries(value: string | undefined): MetricQuerySpec[] | null {
  if (value === undefined || value.length > MAX_URL_QUERY_CHARS) {
    return null;
  }
  let raw: unknown;
  try {
    raw = JSON.parse(value);
  } catch {
    return null;
  }
  const parsed = urlSpecs.safeParse(raw);
  if (!parsed.success) {
    return null;
  }
  const specs: MetricQuerySpec[] = [];
  for (const s of parsed.data) {
    const filters = s.f ?? {};
    if (Object.keys(filters).length > MAX_FILTER_KEYS) {
      return null;
    }
    const groupBy = s.g ?? [];
    if (new Set(groupBy).size !== groupBy.length) {
      return null;
    }
    specs.push({
      name: s.n,
      filters,
      time: s.t ?? 'avg',
      space: s.s ?? 'avg',
      groupBy,
    });
  }
  return specs;
}

// ---------------------------------------------------------------------------------------------
// Results
// ---------------------------------------------------------------------------------------------

/** The legend values of one series: last (latest non-null), average, min and max of the range. */
export interface LegendValues {
  readonly last: number | null;
  readonly avg: number | null;
  readonly min: number | null;
  readonly max: number | null;
}

/** Legend values of a series; nulls (steps without points) are skipped, never counted as 0. */
export function legendValues(values: readonly (number | null)[]): LegendValues {
  let last: number | null = null;
  let sum = 0;
  let n = 0;
  let min: number | null = null;
  let max: number | null = null;
  for (const v of values) {
    if (v === null || !Number.isFinite(v)) {
      continue;
    }
    last = v;
    sum += v;
    n += 1;
    min = min === null || v < min ? v : min;
    max = max === null || v > max ? v : max;
  }
  return { last, avg: n === 0 ? null : sum / n, min, max };
}

/** The label of a series: the group values joined, or the metric name without group-by. */
export function seriesLabel(group: Readonly<Record<string, string>>, fallback: string): string {
  const entries = Object.entries(group);
  if (entries.length === 0) {
    return fallback;
  }
  return entries.map(([k, v]) => `${k}:${v === '' ? '—' : v}`).join(', ');
}

/** The chart unit of a metric's unit. */
export function chartUnit(unit: string | null | undefined): ValueUnit {
  switch (unit) {
    case 'bytes':
      return 'bytes';
    case 'seconds':
    case 's':
      return 'seconds';
    case 'ms':
      return 'ms';
    case 'ratio':
      return 'ratio';
    case 'percent':
    case '%':
      return 'percent';
    case 'bits_per_second':
      return 'bitsPerSecond';
    case 'bytes_per_second':
      return 'bytesPerSecond';
    default:
      return 'none';
  }
}

/** Whether a result has no value at all (empty state, not an error). */
export function resultIsEmpty(result: MetricQueryResult): boolean {
  return result.series.every((s) => s.values.every((v) => v === null));
}
