// SPDX-License-Identifier: Apache-2.0
//
// The time series panels of the instance detail (05 §2.7-2, docs/15 §9.8) from the agent's metric
// names (docs/10 §11): heap by area and memory pools (used, max), GC count and pause time per
// collector, threads (live, daemon, peak, virtual threads started), classes, CPU (process and
// system; the system ratio uses the container limit as denominator, the limit is noted), file
// descriptors, Tomcat per connector, connection pools (active, idle, waiting, max), system memory,
// disk and network.
//
// The screen discovers the series the instance actually reported (`GET /instances/{id}/metrics/
// names`), asks for the ones of these panels and the agent's own series (chunks of 50, api/
// instances.ts) and keys every chart series by its stored name with labels, so a test compares a
// panel's values with the API answer for the same names. A panel without any reported series says
// "Not measured" instead of drawing empty lines; a bucket without samples stays null (D-09), never 0.
//
// Readability (docs/15 §13.1, ADR-0010 C-271, C-277 (3)): a limit (maximum, total, pool size) is
// a dashed line, either a companion in the colour of what it limits (listed under that series in
// the tooltip and explained once in the legend) or a reference line of its own; one axis never
// mixes scales more than 20× apart, so a limit above 20× the largest value it bounds in the window
// (Tomcat's 8,192 connections next to a dozen, a file descriptor limit of 524,288) is not drawn but
// written after that series' label in the legend and the tooltip ("max 8,192"). Tomcat threads and
// connections are two panels for the same reason. The legend shows each line's latest value on
// every panel (first where lines overlap: pools, Tomcat, file descriptors; all panels since the
// readability audit O-04, ADR-0010 C-283: values readable without hovering). Network counters are
// drawn as bytes per second: the bucket's increase over the bucket length. The memory pool panel
// draws the 5 pools with the largest use (the others are counted in a note). `series` keeps every
// series with the values of the API answer for the values summary; `chart` is what it draws.
//
// Interval maxima (ADR-0010 C-277 (5), C-279 (7)): the agent also reports the largest count within
// each 5-second interval, `argos_http_inflight_max` (HTTP requests in progress) on the Tomcat
// threads panel and `jdbc_pool_active_max{pool}` (connections in use) on the connection pool panel,
// drawn as their own "interval max" line: a short burst between two samples shows there even when
// the sampled lines miss it. The pool's interval max belongs to the pool's group, so the pool size
// is compared with it under the 20× rule like with the other lines it bounds.
import type { Enveloped } from '../../../api/client';
import type { InstanceMetrics, MetricName, MetricSeries } from '../../../api/instances';
import type { ChartBaseline, ChartSeries } from '../../../charts/chartModel';
import { seriesToken } from '../../../charts/metricColors';
import type { ValueUnit } from '../../../utils/format';

export type PanelId =
  | 'heap'
  | 'memory-pools'
  | 'gc-count'
  | 'gc-pause'
  | 'threads'
  | 'classes'
  | 'cpu'
  | 'fd'
  | 'tomcat-threads'
  | 'tomcat-connections'
  | 'jdbc-pools'
  | 'system-memory'
  | 'disk'
  | 'network';

/** Series label kinds (instance:series.* keys); `name` is the label part (pool, connector, ...). */
export type SeriesLabelKind =
  | 'memoryUsed'
  | 'memoryMax'
  | 'poolUsed'
  | 'poolMax'
  | 'gcCount'
  | 'gcPause'
  | 'threadsLive'
  | 'threadsDaemon'
  | 'threadsPeak'
  | 'threadsVirtualStarted'
  | 'classesLoaded'
  | 'classesUnloaded'
  | 'cpuProcess'
  | 'cpuSystem'
  | 'fdOpen'
  | 'fdMax'
  | 'tomcatBusy'
  | 'httpInflightMax'
  | 'tomcatThreads'
  | 'tomcatThreadsMax'
  | 'tomcatConnections'
  | 'tomcatConnectionsMax'
  | 'jdbcActive'
  | 'jdbcActiveMax'
  | 'jdbcIdle'
  | 'jdbcWaiting'
  | 'jdbcMax'
  | 'systemMemoryUsed'
  | 'systemMemoryTotal'
  | 'containerMemoryLimit'
  | 'diskUsed'
  | 'diskTotal'
  | 'networkReceive'
  | 'networkTransmit';

/**
 * How a limit is drawn while it fits the axis (at most MAX_SCALE_RATIO times the largest value it
 * bounds): 'companion' dashed in the colour of the series it belongs to and not in the legend on
 * its own; 'reference' a dashed line with its own colour and legend entry; 'text' never drawn, only
 * written after the label of the series it belongs to (legend and tooltip).
 */
export type LimitStyle = 'companion' | 'reference' | 'text';

/** What a limit is, for its text after a label (instance:charts.limit.*). */
export type LimitKind = 'max' | 'limit' | 'total' | 'size';

interface SeriesRule {
  readonly metric: string;
  readonly kind: SeriesLabelKind;
  readonly unit: ValueUnit;
  /** Labels whose values name the series (joined by a space), in this order. */
  readonly labels?: readonly string[];
  /** This metric is the limit of the panel's other series with the same name part. */
  readonly limit?: { readonly style: LimitStyle; readonly kind: LimitKind };
  /** The series of a group its limit belongs to (colour, text); default the group's first. */
  readonly anchor?: true;
}

export interface PanelDef {
  readonly id: PanelId;
  readonly rules: readonly SeriesRule[];
  /** Groups (name parts) drawn at most, the largest latest use first; the others are noted. */
  readonly maxGroups?: number;
  /** Groups in the order of their latest use, largest first (else the order of the answer). */
  readonly byUse?: true;
  /** The legend shows each line's latest value, so overlapping lines stay readable. */
  readonly legendValues?: true;
  /** Counters drawn as a per-second rate in this unit (the bucket increase over its length). */
  readonly rate?: ValueUnit;
}

/**
 * Memory pools drawn at most (the largest use first); the panel notes the others. Five (round 4):
 * eight pools made a legend of nine names over four lines; the values summary lists every pool.
 */
export const MAX_DRAWN_POOLS = 5;

/**
 * The largest ratio of two scales on one axis (docs/15 §13.1, ADR-0010 C-277 (3)): a limit more
 * than this many times the largest value it bounds would flatten those lines and is written as
 * text instead of drawn.
 */
export const MAX_SCALE_RATIO = 20;

/** Panels in display order (docs/10 §11 names). */
export const PANELS: readonly PanelDef[] = [
  {
    id: 'heap',
    legendValues: true,
    byUse: true,
    rules: [
      { metric: 'jvm_memory_used_bytes', kind: 'memoryUsed', unit: 'bytes', labels: ['area'] },
      {
        metric: 'jvm_memory_max_bytes',
        kind: 'memoryMax',
        unit: 'bytes',
        labels: ['area'],
        limit: { style: 'companion', kind: 'max' },
      },
    ],
  },
  {
    id: 'memory-pools',
    legendValues: true,
    byUse: true,
    maxGroups: MAX_DRAWN_POOLS,
    rules: [
      { metric: 'jvm_memory_pool_used_bytes', kind: 'poolUsed', unit: 'bytes', labels: ['pool'] },
      {
        metric: 'jvm_memory_pool_max_bytes',
        kind: 'poolMax',
        unit: 'bytes',
        labels: ['pool'],
        limit: { style: 'companion', kind: 'max' },
      },
    ],
  },
  {
    id: 'gc-count',
    legendValues: true,
    rules: [
      {
        metric: 'jvm_gc_collection_count_total',
        kind: 'gcCount',
        unit: 'count',
        labels: ['gc', 'gc_type'],
      },
    ],
  },
  {
    id: 'gc-pause',
    legendValues: true,
    rules: [
      { metric: 'jvm_gc_pause_seconds_total', kind: 'gcPause', unit: 'seconds', labels: ['gc'] },
    ],
  },
  {
    id: 'threads',
    legendValues: true,
    rules: [
      { metric: 'jvm_threads_live', kind: 'threadsLive', unit: 'count' },
      { metric: 'jvm_threads_daemon', kind: 'threadsDaemon', unit: 'count' },
      { metric: 'jvm_threads_peak', kind: 'threadsPeak', unit: 'count' },
      { metric: 'jvm_threads_virtual_started_total', kind: 'threadsVirtualStarted', unit: 'count' },
    ],
  },
  {
    id: 'classes',
    legendValues: true,
    rules: [
      { metric: 'jvm_classes_loaded', kind: 'classesLoaded', unit: 'count' },
      { metric: 'jvm_classes_unloaded_total', kind: 'classesUnloaded', unit: 'count' },
    ],
  },
  {
    id: 'cpu',
    legendValues: true,
    rules: [
      { metric: 'process_cpu_usage_ratio', kind: 'cpuProcess', unit: 'ratio' },
      { metric: 'system_cpu_usage_ratio', kind: 'cpuSystem', unit: 'ratio' },
      // The names without the unit suffix (earlier agents, the storage generator): the server's
      // dashboard reads both (sql/dashboard/metric_keys.*.sql), so the instance page does too
      // (round 4: "CPU not reported" here while the dashboard drew it).
      { metric: 'process_cpu_usage', kind: 'cpuProcess', unit: 'ratio' },
      { metric: 'system_cpu_usage', kind: 'cpuSystem', unit: 'ratio' },
    ],
  },
  {
    id: 'fd',
    legendValues: true,
    rules: [
      { metric: 'process_open_fds', kind: 'fdOpen', unit: 'count' },
      // The limit is usually far above the open count (524,288 next to a few hundred): text.
      {
        metric: 'process_max_fds',
        kind: 'fdMax',
        unit: 'count',
        limit: { style: 'text', kind: 'limit' },
      },
    ],
  },
  {
    id: 'tomcat-threads',
    legendValues: true,
    rules: [
      {
        metric: 'tomcat_threads_current',
        kind: 'tomcatThreads',
        unit: 'count',
        labels: ['connector'],
        anchor: true,
      },
      { metric: 'tomcat_threads_busy', kind: 'tomcatBusy', unit: 'count', labels: ['connector'] },
      // C-279 (7): the largest count of HTTP requests in progress in each interval (no connector).
      { metric: 'argos_http_inflight_max', kind: 'httpInflightMax', unit: 'count' },
      {
        metric: 'tomcat_threads_max',
        kind: 'tomcatThreadsMax',
        unit: 'count',
        labels: ['connector'],
        limit: { style: 'companion', kind: 'max' },
      },
    ],
  },
  {
    id: 'tomcat-connections',
    legendValues: true,
    rules: [
      {
        metric: 'tomcat_connections_current',
        kind: 'tomcatConnections',
        unit: 'count',
        labels: ['connector'],
      },
      {
        metric: 'tomcat_connections_max',
        kind: 'tomcatConnectionsMax',
        unit: 'count',
        labels: ['connector'],
        limit: { style: 'companion', kind: 'max' },
      },
    ],
  },
  {
    id: 'jdbc-pools',
    legendValues: true,
    rules: [
      { metric: 'jdbc_pool_active', kind: 'jdbcActive', unit: 'count', labels: ['pool'] },
      // C-279 (7): the largest count of connections in use in each interval.
      {
        metric: 'jdbc_pool_active_max',
        kind: 'jdbcActiveMax',
        unit: 'count',
        labels: ['pool'],
      },
      { metric: 'jdbc_pool_waiting', kind: 'jdbcWaiting', unit: 'count', labels: ['pool'] },
      { metric: 'jdbc_pool_idle', kind: 'jdbcIdle', unit: 'count', labels: ['pool'] },
      // The pool size: a dashed line of its own, so it stays apart from idle when they are equal.
      {
        metric: 'jdbc_pool_max',
        kind: 'jdbcMax',
        unit: 'count',
        labels: ['pool'],
        limit: { style: 'reference', kind: 'size' },
      },
    ],
  },
  {
    id: 'system-memory',
    legendValues: true,
    rules: [
      { metric: 'system_memory_used_bytes', kind: 'systemMemoryUsed', unit: 'bytes' },
      { metric: 'system_memory_total_bytes', kind: 'systemMemoryTotal', unit: 'bytes' },
      { metric: 'container_memory_limit_bytes', kind: 'containerMemoryLimit', unit: 'bytes' },
    ],
  },
  {
    id: 'disk',
    legendValues: true,
    byUse: true,
    rules: [
      { metric: 'system_disk_used_bytes', kind: 'diskUsed', unit: 'bytes', labels: ['mount'] },
      {
        metric: 'system_disk_total_bytes',
        kind: 'diskTotal',
        unit: 'bytes',
        labels: ['mount'],
        limit: { style: 'companion', kind: 'total' },
      },
    ],
  },
  {
    id: 'network',
    legendValues: true,
    rate: 'bytesPerSecond',
    rules: [
      {
        metric: 'system_network_receive_bytes_total',
        kind: 'networkReceive',
        unit: 'bytes',
        labels: ['iface'],
      },
      {
        metric: 'system_network_transmit_bytes_total',
        kind: 'networkTransmit',
        unit: 'bytes',
        labels: ['iface'],
      },
    ],
  },
];

/** The container CPU limit (cores), noted under the CPU panel. */
export const CONTAINER_CPU_LIMIT = 'container_cpu_limit_cores';

/**
 * The agent's own series the environment tab summarises (05 §2.7-3 "최근 자가 진단 결과", the
 * public summary every viewer may read; docs/10 §11 "에이전트 자기").
 */
export const AGENT_METRICS = [
  'argos_agent_dropped_total',
  'argos_agent_cpu_seconds_total',
  'argos_agent_heap_bytes_estimated',
  'argos_agent_stack_capture_seconds_total',
  'argos_agent_clock_offset_ms',
  'argos_agent_dictionary_overflow_total',
  'argos_agent_module_errors_total',
] as const;
export type AgentMetric = (typeof AGENT_METRICS)[number];

const RULE_OF = new Map<string, { readonly panel: PanelId; readonly rule: SeriesRule }>();
for (const panel of PANELS) {
  for (const rule of panel.rules) {
    RULE_OF.set(rule.metric, { panel: panel.id, rule });
  }
}

/** True for the metric (base name) of a chart panel. */
export function isPanelMetric(metric: string): boolean {
  return RULE_OF.has(metric);
}

/**
 * The series names to request for the metrics tab: every reported name of a panel metric and the
 * container CPU limit, in the order of `names` (by name, as the server lists them).
 */
export function chartNames(names: readonly MetricName[]): string[] {
  return names
    .filter((name) => isPanelMetric(name.metric) || name.metric === CONTAINER_CPU_LIMIT)
    .map((name) => name.name);
}

/** The series names of the agent's own metrics (environment tab summary). */
export function agentNames(names: readonly MetricName[]): string[] {
  const wanted: ReadonlySet<string> = new Set(AGENT_METRICS);
  return names.filter((name) => wanted.has(name.metric)).map((name) => name.name);
}

/** Translates a series label (the screen passes its t() switch). */
export type SeriesLabeler = (kind: SeriesLabelKind, name: string) => string;

/** Translates what a limit is ("max", "limit", "total", "pool size") for its text. */
export type LimitLabeler = (kind: LimitKind) => string;

export type PanelNote = 'notMeasured' | 'containerCpuLimit' | 'morePools';

/** What the dashed companion lines of a panel are. */
export type CompanionKind = 'max' | 'total';

export interface PanelModel {
  readonly id: PanelId;
  /** Every series of the panel with the answer's values (values summary, tests). */
  readonly series: readonly ChartSeries[];
  /**
   * The series the chart draws: limits as dashed companions or reference lines, or as text after
   * the label of what they bound; at most MAX_DRAWN_POOLS memory pools; network as a rate.
   */
  readonly chart: readonly ChartSeries[];
  /** What the dashed companion lines are, null without companions. */
  readonly companion: CompanionKind | null;
  /** Memory pools left out of the chart (note 'morePools'). */
  readonly omitted: number;
  readonly baseline: ChartBaseline | null;
  readonly notes: readonly PanelNote[];
  /** CPU panel: the latest container CPU limit in cores, null when the agent reports none. */
  readonly cpuLimitCores: number | null;
}

/** Epoch ms of the answer's bucket starts (empty without an answer). */
export function gridMs(metrics: InstanceMetrics | null | undefined): number[] {
  return (metrics?.ts ?? []).map((ts) => Date.parse(ts));
}

/** The name part of a series: the values of the rule's labels, joined by a space. */
export function seriesNamePart(
  labels: Readonly<Record<string, string>>,
  keys: readonly string[],
): string {
  return keys
    .map((key) => labels[key])
    .filter((value): value is string => value !== undefined && value !== '')
    .join(' ');
}

/** A series of a panel with its name part and rule. */
export interface Labelled {
  readonly series: ChartSeries;
  readonly name: string;
  readonly rule: SeriesRule;
}

type Values = readonly (number | null | undefined)[];

/** The largest finite value of a series, or null. */
export function maxValue(values: Values): number | null {
  let top: number | null = null;
  for (const value of values) {
    if (typeof value === 'number' && Number.isFinite(value) && (top === null || value > top)) {
      top = value;
    }
  }
  return top;
}

/**
 * True when a limit fits the axis of the values it bounds: its largest value is at most
 * MAX_SCALE_RATIO times the largest of theirs in the window (docs/15 §13.1, C-277 (3)). Bounded
 * values that are all 0 or missing never fit a positive limit.
 */
export function limitFits(limit: Values, bounded: readonly Values[]): boolean {
  const top = maxValue(limit);
  if (top === null) {
    return false;
  }
  const peak = bounded.reduce((found, values) => Math.max(found, maxValue(values) ?? 0), 0);
  return top <= MAX_SCALE_RATIO * peak;
}

/**
 * The drawn series of a panel (`def`): the entries grouped by name part (connector, pool, area,
 * mount), each group's lines in rule order followed by its limit. A limit that is not positive at
 * the end of the window (an unbounded pool reports -1) is neither drawn nor written. A limit is
 * drawn in its style (companion of the group's anchor, or a reference line) only while it fits the
 * axis (limitFits); otherwise, and always for style 'text', it becomes the anchor's `limitNote`.
 * Groups keep the answer's order, or the order of their anchor's latest value with `byUse`; at most
 * `maxGroups`. Colours: the palette by line (a companion takes its anchor's). With `legendValues`
 * every line with a legend entry carries its latest value. A panel without limits, cap, order or
 * legend values draws the answer's series as they are.
 */
export function drawGroups(
  entries: readonly Labelled[],
  def: Pick<PanelDef, 'rules' | 'maxGroups' | 'byUse' | 'legendValues'>,
  limitLabel: LimitLabeler,
): {
  readonly chart: ChartSeries[];
  readonly omitted: number;
  readonly paired: CompanionKind | null;
} {
  if (
    !def.rules.some((rule) => rule.limit !== undefined) &&
    def.maxGroups === undefined &&
    def.byUse !== true &&
    def.legendValues !== true
  ) {
    // Nothing to pair, cap, order or annotate: the answer's series as they are.
    return { chart: entries.map((entry) => entry.series), omitted: 0, paired: null };
  }
  const order = (rule: SeriesRule): number => def.rules.indexOf(rule);
  const groups = new Map<string, { lines: Labelled[]; limit: Labelled | null }>();
  for (const entry of entries) {
    const group = groups.get(entry.name) ?? { lines: [], limit: null };
    if (entry.rule.limit === undefined) {
      group.lines.push(entry);
    } else {
      group.limit = entry;
    }
    groups.set(entry.name, group);
  }
  const anchorOf = (group: { lines: Labelled[] }): Labelled | null =>
    group.lines.find((line) => line.rule.anchor === true) ?? group.lines[0] ?? null;
  let ordered = [...groups.values()];
  for (const group of ordered) {
    group.lines.sort((a, b) => order(a.rule) - order(b.rule));
  }
  if (def.byUse === true) {
    const use = (group: { lines: Labelled[] }): number =>
      latestValue(anchorOf(group)?.series.values ?? []) ?? -1;
    ordered = ordered.sort((a, b) => use(b) - use(a));
  }
  const kept = ordered.slice(0, def.maxGroups ?? Number.POSITIVE_INFINITY);
  const withValue = (series: ChartSeries): ChartSeries =>
    def.legendValues === true ? { ...series, legendValue: latestValue(series.values) } : series;
  const chart: ChartSeries[] = [];
  let position = 0;
  let paired: CompanionKind | null = null;
  for (const group of kept) {
    const anchor = anchorOf(group);
    const limit = group.limit;
    const limitAt = limit === null ? null : latestValue(limit.series.values);
    const style = limit?.rule.limit?.style ?? 'text';
    const kind = limit?.rule.limit?.kind ?? 'max';
    const shown = limit !== null && limitAt !== null && limitAt > 0;
    // Without the series it bounds, a limit is drawn alone (its text would have no label).
    const drawn =
      shown &&
      (anchor === null ||
        (style !== 'text' &&
          limitFits(
            limit.series.values,
            group.lines.map((line) => line.series.values),
          )));
    let anchorToken = seriesToken(position);
    for (const line of group.lines) {
      const colorToken = seriesToken(position);
      position += 1;
      let series: ChartSeries = withValue({ ...line.series, colorToken });
      if (line === anchor) {
        anchorToken = colorToken;
        if (shown && !drawn) {
          series = { ...series, limitNote: { label: limitLabel(kind), value: limitAt } };
        }
      }
      chart.push(series);
    }
    if (!drawn) {
      continue;
    }
    if (anchor === null || style === 'reference') {
      // A limit without the series it bounds, or a reference line: its own dashed line.
      chart.push(withValue({ ...limit.series, colorToken: seriesToken(position), dash: true }));
      position += 1;
    } else {
      chart.push({ ...limit.series, colorToken: anchorToken, companionOf: anchor.series.key });
      paired = paired ?? (kind === 'total' ? 'total' : 'max');
    }
  }
  return { chart, omitted: ordered.length - kept.length, paired };
}

/**
 * Per-second rates of counter increases (bytes of a network counter per bucket): each bucket's
 * increase over its length in seconds, the spacing to the next bucket start (the last bucket takes
 * the spacing before it). A bucket without a value stays null (D-09); with fewer than two buckets
 * the length is unknown and every rate is null.
 */
export function counterRates(values: Values, tsMs: readonly number[]): (number | null)[] {
  return values.map((value, index) => {
    if (typeof value !== 'number' || !Number.isFinite(value)) {
      return null;
    }
    const start = tsMs[index];
    const next = tsMs[index + 1];
    const previous = tsMs[index - 1];
    const lengthMs =
      start === undefined
        ? Number.NaN
        : next !== undefined
          ? next - start
          : previous !== undefined
            ? start - previous
            : Number.NaN;
    return Number.isFinite(lengthMs) && lengthMs > 0 ? value / (lengthMs / 1000) : null;
  });
}

/** The latest non-null value of a series, or null. */
export function latestValue(values: readonly (number | null | undefined)[]): number | null {
  for (let i = values.length - 1; i >= 0; i -= 1) {
    const value = values[i];
    if (typeof value === 'number' && Number.isFinite(value)) {
      return value;
    }
  }
  return null;
}

/**
 * The baseline of a panel: the same series of the window `offsetMs` earlier, moved onto the
 * current grid (bucket t of the current window takes the baseline bucket t - offset). Missing
 * buckets stay null. Keys are the series keys (stored names).
 */
export function shiftBaseline(
  currentTs: readonly number[],
  baseline: InstanceMetrics | null | undefined,
  offsetMs: number,
): Record<string, (number | null)[]> {
  const out: Record<string, (number | null)[]> = {};
  if (baseline === null || baseline === undefined) {
    return out;
  }
  const index = new Map(baseline.ts.map((ts, i) => [Date.parse(ts), i] as const));
  for (const series of baseline.series) {
    out[series.name] = currentTs.map((ts) => {
      const at = index.get(ts - offsetMs);
      return at === undefined ? null : (series.value[at] ?? null);
    });
  }
  return out;
}

/** Seven days, the instance chart baseline (docs/14 §4.10 has no baseline parameter). */
export const BASELINE_OFFSET_MS = 7 * 24 * 60 * 60 * 1000;

/**
 * The panels of an answer: for each panel the series of the requested names that belong to it
 * (stored name as key, request order), what the chart draws (drawGroups, rates), the baseline when
 * given, and the notes. `reported` are the discovered names: a panel with none of its metrics
 * reported is "Not measured". `limitLabel` names a limit written as text ("max", "pool size").
 */
export function buildPanels(
  reported: readonly MetricName[],
  answer: Enveloped<InstanceMetrics> | null | undefined,
  label: SeriesLabeler,
  baseline: Record<string, (number | null)[]> | null = null,
  limitLabel: LimitLabeler = (kind) => kind,
): PanelModel[] {
  const byPanel = new Map<PanelId, MetricSeries[]>();
  for (const series of answer?.data.series ?? []) {
    const owner = RULE_OF.get(series.metric);
    if (owner === undefined) {
      continue;
    }
    const list = byPanel.get(owner.panel) ?? [];
    list.push(series);
    byPanel.set(owner.panel, list);
  }
  const reportedPanels = new Set<PanelId>();
  for (const name of reported) {
    const owner = RULE_OF.get(name.metric);
    if (owner !== undefined) {
      reportedPanels.add(owner.panel);
    }
  }
  const cpuLimitSeries = answer?.data.series.filter((s) => s.metric === CONTAINER_CPU_LIMIT) ?? [];
  const cpuLimit = cpuLimitSeries.reduce<number | null>((found, s) => {
    return found ?? latestValue(s.value);
  }, null);
  const tsMs = gridMs(answer?.data);

  return PANELS.map((panel) => {
    const entries: Labelled[] = (byPanel.get(panel.id) ?? []).flatMap((one) => {
      const rule = RULE_OF.get(one.metric)?.rule;
      if (rule === undefined) {
        return [];
      }
      const name = seriesNamePart(one.labels, rule.labels ?? []);
      return [
        {
          series: {
            key: one.name,
            label: label(rule.kind, name),
            unit: rule.unit,
            values: one.value,
          },
          name,
          rule,
        },
      ];
    });
    const series = entries.map((entry) => entry.series);
    // Network: the chart draws bytes per second; the values summary keeps the answer's increases.
    const rate = panel.rate;
    const drawnEntries =
      rate === undefined
        ? entries
        : entries.map((entry) => ({
            ...entry,
            series: {
              ...entry.series,
              unit: rate,
              values: counterRates(entry.series.values, tsMs),
            },
          }));
    const drawn = drawGroups(drawnEntries, panel, limitLabel);
    const notes: PanelNote[] = [];
    if (!reportedPanels.has(panel.id)) {
      notes.push('notMeasured');
    }
    if (panel.id === 'cpu' && cpuLimit !== null) {
      notes.push('containerCpuLimit');
    }
    if (drawn.omitted > 0) {
      notes.push('morePools');
    }
    let panelBaseline: ChartBaseline | null = null;
    if (baseline !== null && series.length > 0) {
      const values: Record<string, (number | null)[]> = {};
      for (const one of series) {
        const shifted = baseline[one.key];
        if (shifted !== undefined) {
          values[one.key] = rate === undefined ? shifted : counterRates(shifted, tsMs);
        }
      }
      panelBaseline = { offset: '7d', values };
    }
    return {
      id: panel.id,
      series,
      chart: drawn.chart,
      companion: drawn.paired,
      omitted: drawn.omitted,
      baseline: panelBaseline,
      notes,
      cpuLimitCores: panel.id === 'cpu' ? cpuLimit : null,
    };
  });
}

/**
 * The values of a panel's series in short (`data-summary` of the hidden
 * `instance-chart-<panel>-values` element): per series key (stored name) the number of buckets
 * with a value and their sum rounded to 6 decimals, the same form as the dashboard's, so an E2E
 * test compares the screen with `GET /instances/{id}/metrics` without reading the canvas.
 */
export function seriesSummary(series: readonly ChartSeries[]): string {
  const out: Record<string, { n: number; sum: number }> = {};
  for (const s of series) {
    let n = 0;
    let sum = 0;
    for (const value of s.values) {
      if (typeof value === 'number' && Number.isFinite(value)) {
        n += 1;
        sum += value;
      }
    }
    out[s.key] = { n, sum: Math.round(sum * 1e6) / 1e6 };
  }
  return JSON.stringify(out);
}
