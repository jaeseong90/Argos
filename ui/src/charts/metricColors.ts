// SPDX-License-Identifier: Apache-2.0
//
// One colour per metric (docs/15 §13.1 "차트", ADR-0010 C-271 (3)): the same quantity has the same
// colour on every screen, so a chart never contradicts the KPI strip next to it. Charts take the
// token name, never a colour value: TimeSeriesChart resolves it when it draws (resolveColor), so a
// theme that redefines the token also recolours the canvas. Stylesheets use the same tokens
// (dashboard KPI sparklines, service hub signal cards, compare figures).
//
//   requests (count, TPS, calls), average      --series-1 (blue)
//   p50                                         --series-8 (slate)
//   p95                                         --series-5 (teal)
//   p99                                         --series-4 (purple)
//   errors, error rate, failed calls            --status-down (red)
//   active transactions                         --series-3
//   timeouts / connection failures              --series-7 / --series-6
//   process CPU / system CPU                    --series-1 / --series-2
//   heap used (its maximum dashed, same colour) --series-1
//   GC pause                                    --series-2
//   thread usage, external call time            --series-1
// p95 is teal, not orange (round 3 of the UI review): orange sat too close to the error red in the
// KPI sparklines; teal stays apart from the average blue, the p99 purple, the error red and the
// "up" green in both themes.
// Lists without a fixed meaning (pools, instances, applications) use seriesToken(index).
import type { ColorToken } from '../styles/tokens';

export const METRIC_COLOR_TOKENS = {
  count: 'series-1',
  tps: 'series-1',
  avg: 'series-1',
  p50: 'series-8',
  p95: 'series-5',
  p99: 'series-4',
  errors: 'status-down',
  error_rate: 'status-down',
  timeouts: 'series-7',
  connect_failures: 'series-6',
  active: 'series-3',
  cpu: 'series-1',
  system_cpu: 'series-2',
  heap_used: 'series-1',
  heap_max: 'series-1',
  gc_pause: 'series-2',
  tomcat_busy: 'series-1',
  ext_time: 'series-1',
  ext_errors: 'status-down',
} as const satisfies Readonly<Record<string, ColorToken>>;

export type ChartMetric = keyof typeof METRIC_COLOR_TOKENS;

/** The colour token of a metric. */
export function metricColorToken(metric: ChartMetric): ColorToken {
  return METRIC_COLOR_TOKENS[metric];
}

/** The series palette in legend order, for lists without a fixed meaning. */
export const SERIES_TOKENS: readonly ColorToken[] = [
  'series-1',
  'series-2',
  'series-3',
  'series-4',
  'series-5',
  'series-6',
  'series-7',
  'series-8',
];

/** The palette colour of position `index` (wraps after eight). */
export function seriesToken(index: number): ColorToken {
  return SERIES_TOKENS[((index % SERIES_TOKENS.length) + SERIES_TOKENS.length) % 8] ?? 'series-1';
}

/** A CSS colour that follows the theme: `var(--token)`. */
export function tokenVar(token: ColorToken): string {
  return `var(--${token})`;
}

/**
 * Tokens for the lines of one chart: each keeps its wanted token (its metric's colour) unless an
 * earlier line already has it, which then takes the first palette colour still free. Two lines
 * of one chart never share a colour (a custom widget may show TPS and average together).
 */
export function distinctTokens(wanted: readonly (ColorToken | null)[]): ColorToken[] {
  const used = new Set<ColorToken>();
  const out: (ColorToken | null)[] = wanted.map((token) => {
    if (token === null || used.has(token)) {
      return null;
    }
    used.add(token);
    return token;
  });
  return out.map((token) => {
    if (token !== null) {
      return token;
    }
    const free = SERIES_TOKENS.find((candidate) => !used.has(candidate)) ?? 'series-8';
    used.add(free);
    return free;
  });
}
