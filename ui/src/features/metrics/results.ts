// SPDX-License-Identifier: Apache-2.0
//
// Pure parts of the metric results view (docs/15 §9.21, ADR-0011 C-295 (2)), kept apart from the
// chart so they can be tested without a canvas: the chart lines of the results on the shared time
// grid (at most MAX_CHART_LINES, in the server's rank order, prefixed with the query label when
// several queries draw), and the i18n key of a drop reason.
import type { MetricQueryResult } from '../../api/metrics';
import type { ChartSeries, SeriesKind } from '../../charts/chartModel';
import { seriesToken } from '../../charts/metricColors';

import { chartUnit, MAX_CHART_LINES, seriesLabel } from './model';

export type MetricDisplay = 'line' | 'area' | 'bars';

const KIND: Readonly<Record<MetricDisplay, SeriesKind>> = {
  line: 'line',
  area: 'area',
  bars: 'bar',
};

/** A chart line with the legend row it belongs to. */
export interface Line {
  readonly series: ChartSeries;
  readonly result: MetricQueryResult;
  readonly group: Readonly<Record<string, string>>;
}

/** The chart lines of the results, at most MAX_CHART_LINES, and how many series there are. */
export function chartLines(
  results: readonly MetricQueryResult[],
  labels: Readonly<Record<string, string>>,
  display: MetricDisplay,
  grid: readonly number[],
): { readonly lines: Line[]; readonly total: number } {
  const lines: Line[] = [];
  let total = 0;
  const multi = results.length > 1;
  for (const result of results) {
    if (result.error !== null) {
      continue;
    }
    const position = new Map(result.timestamps.map((ts, i) => [Date.parse(ts), i] as const));
    result.series.forEach((s, index) => {
      total += 1;
      if (lines.length >= MAX_CHART_LINES) {
        return;
      }
      const values = grid.map((ts) => {
        const at = position.get(ts);
        return at === undefined ? null : (s.values[at] ?? null);
      });
      const name = seriesLabel(s.group, result.name);
      const prefix = multi ? `${labels[result.id] ?? result.id} · ` : '';
      lines.push({
        result,
        group: s.group,
        series: {
          key: `${result.id}:${String(index)}`,
          label: `${prefix}${name}`,
          unit: chartUnit(result.unit),
          values,
          kind: KIND[display],
          colorToken: seriesToken(lines.length),
        },
      });
    });
  }
  return { lines, total };
}

/** The shared time grid: the first successful result's timestamps (every result has the same). */
export function sharedGrid(results: readonly MetricQueryResult[]): number[] {
  const first = results.find((r) => r.error === null && r.timestamps.length > 0);
  return (first?.timestamps ?? []).map((ts) => Date.parse(ts));
}

/** The i18n key of a drop reason (metrics:results.dropped.*). */
export function dropKey(
  reason: string,
): 'cap' | 'kind' | 'invalid' | 'write' | 'unavailable' | 'other' {
  if (reason.startsWith('cap_') || reason === 'name_limit') {
    return 'cap';
  }
  if (reason === 'kind_conflict' || reason === 'apm_name') {
    return 'kind';
  }
  if (reason.startsWith('invalid_') || reason === 'unknown_entity') {
    return 'invalid';
  }
  if (reason === 'write_failed' || reason === 'queue_full') {
    return 'write';
  }
  if (reason === 'store_unavailable') {
    return 'unavailable';
  }
  return 'other';
}
