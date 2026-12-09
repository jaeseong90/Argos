// SPDX-License-Identifier: Apache-2.0
//
// Pure chart logic of TimeSeriesChart (docs/15 §6.1, DSN-15-04), kept apart from uPlot so it can be
// tested without a canvas: data alignment and null handling (D-09, D-16), the click menu range
// (05 §2.0-5), marker grouping and emphasis (deep link 4), outage rectangles (C-5, D-18), baseline
// values and the down-sampled rows of the accessible table.

import type { ColorToken } from '../styles/tokens';
import type { ValueUnit } from '../utils/format';

import { seriesToken } from './metricColors';

export type SeriesKind = 'line' | 'area' | 'bar';

/** One series. Values align with the chart's shared `ts` array; null breaks the line. */
export interface ChartSeries {
  readonly key: string;
  /** Translated name, or a collected name (pool, instance): the legend renders it as text. */
  readonly label: string;
  readonly unit: ValueUnit;
  readonly values: readonly (number | null | undefined)[];
  readonly kind?: SeriesKind;
  /**
   * Colour token (styles/tokens.ts), resolved when the chart draws so a theme recolours it. Use
   * metricColorToken() for a known metric (docs/15 §13.1). Default: the palette by position.
   */
  readonly colorToken?: ColorToken;
  /** A fixed CSS colour instead of a token (rare: prefer colorToken, which follows the theme). */
  readonly color?: string;
  /** Draws a dashed line (limits such as a maximum). */
  readonly dash?: boolean;
  /**
   * Key of the series this one belongs to (a maximum next to its "used" line): drawn dashed in that
   * series' colour, hidden and shown with it, not listed in the legend on its own (one legend note
   * explains the dashed lines), still in the tooltip and the accessible table.
   */
  readonly companionOf?: string;
  /**
   * Starts hidden: the legend item is shown unpressed and a click shows the series (p99 next to
   * the average and p95, whose spikes would flatten the other lines). Its baseline line starts
   * hidden too. A KPI strip still shows the value.
   */
  readonly defaultHidden?: boolean;
  /**
   * The value the legend shows after the label, in the series unit (docs/15 §13.1, ADR-0010 C-277
   * (3)): the latest value of the window, so lines that overlap stay readable; null is the dash.
   */
  readonly legendValue?: number | null;
  /**
   * A limit of this series that the chart does not draw because it would flatten the line (more
   * than 20× its values, C-277 (3)): "<label> <value>" after the series label in the legend and
   * under its value in the tooltip, in the series unit. `label` is translated text.
   */
  readonly limitNote?: { readonly label: string; readonly value: number };
}

/**
 * The order uPlot draws the series in: bars first, then areas and lines, each group in the given
 * order, so a translucent bar never covers the main line (docs/15 §13.1).
 */
export function seriesDrawOrder(series: readonly Pick<ChartSeries, 'kind'>[]): number[] {
  const indices = series.map((_, index) => index);
  return [
    ...indices.filter((index) => series[index]?.kind === 'bar'),
    ...indices.filter((index) => series[index]?.kind !== 'bar'),
  ];
}

/**
 * Time after the end of a bucket during which its data may still arrive (agent batching and the
 * server's ingest lag, about 5 s): a bucket younger than this is still filling.
 */
export const INGEST_GRACE_MS = 10_000;

/**
 * Index of the last bucket when it is still filling at `now` (its end plus the ingest grace lies
 * after `now`), else null. The bucket width is the spacing of the last two timestamps (bucket
 * starts); with fewer than two points nothing is known. A range that ends in the past never has
 * one, so only charts whose range reaches "now" draw their last bucket as provisional.
 */
export function partialBucketIndex(
  ts: readonly number[],
  now: number,
  graceMs: number = INGEST_GRACE_MS,
): number | null {
  const count = ts.length;
  if (count < 2) {
    return null;
  }
  const last = ts[count - 1] ?? Number.NaN;
  const width = last - (ts[count - 2] ?? Number.NaN);
  if (!Number.isFinite(width) || width <= 0) {
    return null;
  }
  return last + width + graceMs > now ? count - 1 : null;
}

/** How a series is painted: a token (resolved at draw time) or a fixed CSS colour. */
export interface SeriesPaint {
  readonly token: ColorToken;
  readonly color: string | null;
  readonly dashed: boolean;
}

/**
 * The paint of each series: an explicit colour, else the colour token, else the palette by the
 * position among the series that are not companions; a companion takes its parent's paint, dashed.
 */
export function seriesPaints(series: readonly ChartSeries[]): SeriesPaint[] {
  const byKey = new Map<string, SeriesPaint>();
  const own: (SeriesPaint | null)[] = [];
  let position = 0;
  for (const item of series) {
    if (item.companionOf !== undefined) {
      own.push(null);
      continue;
    }
    const paint: SeriesPaint = {
      token: item.colorToken ?? seriesToken(position),
      color: item.color ?? null,
      dashed: item.dash === true,
    };
    position += 1;
    byKey.set(item.key, paint);
    own.push(paint);
  }
  return series.map((item, index) => {
    const paint = own[index];
    if (paint !== null && paint !== undefined) {
      return paint;
    }
    const parent = item.companionOf === undefined ? undefined : byKey.get(item.companionOf);
    return {
      token: parent?.token ?? item.colorToken ?? seriesToken(index),
      color: parent?.color ?? item.color ?? null,
      dashed: true,
    };
  });
}

/** CSS colour of a paint for DOM swatches: `var(--token)` follows the theme without a re-render. */
export function paintCss(paint: SeriesPaint): string {
  return paint.color ?? `var(--${paint.token})`;
}

/** Comparison baseline (F-U19): the same series shifted by `offset`, keyed by series key. */
export interface ChartBaseline {
  readonly offset: '1d' | '7d';
  readonly values: Readonly<Record<string, readonly (number | null | undefined)[]>>;
  /**
   * The legend suffix instead of the offset's "1 day ago" / "7 days ago" (the period comparison
   * names its comparison period, docs/15 §9.16).
   */
  readonly label?: string;
  /** One colour token for every baseline line instead of its series colour (grey, §9.16). */
  readonly colorToken?: ColorToken;
  /** A fixed CSS colour for every baseline line (prefer colorToken). */
  readonly color?: string;
}

/** Event types of docs/14 §4.12 plus alert transitions (docs/15 §6.1). */
export type MarkerType =
  | 'deploy'
  | 'start'
  | 'stop'
  | 'config'
  | 'alert'
  | 'state'
  | 'apdex'
  // A JVM crash report of the instance and a long or major GC (ADR-0010 C-282).
  | 'crash'
  | 'gc'
  | 'custom';

export interface ChartMarker {
  readonly id: string;
  readonly ts: number;
  readonly type: MarkerType;
  /** Event title (collected string, rendered with SafeText). */
  readonly title?: string | null;
  /** Version of a deploy (collected string). */
  readonly version?: string | null;
  /** Severity of an alert transition: drawn in the severity colour. */
  readonly severity?: 'warn' | 'critical' | null;
}

/**
 * A collection outage (docs/14 `outages[]`, C-5) or a maintenance window (ADR-0010 C-285 (2),
 * `kind: 'maintenance'`): `to` null means still ongoing.
 */
export interface ChartOutage {
  readonly from: number;
  readonly to: number | null;
  readonly reason?: string | null;
  /**
   * 'maintenance' draws a maintenance band (its own shade and legend entry); 'pause' a BUSY period
   * of docs/14 `pauses[]` (ADR-0011 C-321: the app was alive but paused, purple hatch apart from
   * the collection gaps); default outage.
   */
  readonly kind?: 'outage' | 'maintenance' | 'pause';
}

export interface TimeRange {
  readonly from: number;
  readonly to: number;
}

/** The colour token of a marker: alert severity, primary for deploys, muted otherwise. */
export function markerColorToken(marker: Pick<ChartMarker, 'type' | 'severity'>): ColorToken {
  if (marker.severity === 'critical') {
    return 'sev-critical';
  }
  if (marker.severity === 'warn' || marker.type === 'alert') {
    return 'sev-warn';
  }
  return marker.type === 'deploy' ? 'color-primary' : 'color-text-muted';
}

/** Marker types in the range, in first-seen order, with their count and most severe member. */
export function markerLegend(
  markers: readonly ChartMarker[],
  range: TimeRange,
): { readonly type: MarkerType; readonly count: number; readonly critical: boolean }[] {
  const out = new Map<MarkerType, { type: MarkerType; count: number; critical: boolean }>();
  for (const marker of markers) {
    if (marker.ts < range.from || marker.ts > range.to) {
      continue;
    }
    const entry = out.get(marker.type) ?? { type: marker.type, count: 0, critical: false };
    entry.count += 1;
    entry.critical = entry.critical || marker.severity === 'critical';
    out.set(marker.type, entry);
  }
  return [...out.values()];
}

/**
 * Markers drawn as a faint band rather than a dashed line: alert transitions and Apdex changes
 * are states of the service, not changes made to it (docs/15 §13.1: subtle, only on the TPS,
 * response-time and error charts that opt in).
 */
export function isBandMarker(type: MarkerType): boolean {
  return type === 'alert' || type === 'apdex' || type === 'state';
}

/** Shapes of docs/15 §6.1: deploy ▲, start ●, stop ○, config ◆, alert transition ✱. */
export type MarkerShape = 'triangle' | 'dot' | 'ring' | 'diamond' | 'asterisk' | 'square';

export function markerShape(type: MarkerType): MarkerShape {
  switch (type) {
    case 'deploy':
      return 'triangle';
    case 'start':
      return 'dot';
    case 'stop':
      return 'ring';
    case 'config':
      return 'diamond';
    case 'alert':
    case 'apdex':
    case 'crash':
      return 'asterisk';
    case 'state':
    case 'gc':
    case 'custom':
      return 'square';
  }
}

/**
 * Soft fill under lines (visual language v2, ADR-0011 C-324, docs/15 §13.2 "차트"): a chart with
 * at most this many solid lines fills under each one, top to bottom from LINE_FILL_TOP to nothing,
 * so a single metric reads as a volume. Busier charts keep bare lines (fills would muddy each
 * other); area series keep their stronger fill; dashed limits and baselines are never filled.
 */
export const LINE_FILL_MAX_SERIES = 2;
export const LINE_FILL_TOP = 0.16;

/**
 * Whether the chart's solid lines get the soft fill: at least one and at most LINE_FILL_MAX_SERIES
 * line series that are not dashed (bars, areas and dashed limits or baselines do not count).
 */
export function lineFillApplies(
  series: readonly { readonly kind?: SeriesKind }[],
  paints: readonly ({ readonly dashed: boolean } | undefined)[],
): boolean {
  let solid = 0;
  series.forEach((item, index) => {
    if ((item.kind ?? 'line') === 'line' && paints[index]?.dashed !== true) {
      solid += 1;
    }
  });
  return solid > 0 && solid <= LINE_FILL_MAX_SERIES;
}

/** The parts of a plot a vertical fill needs (uPlot's instance has both). */
export interface FillPlot {
  readonly ctx: CanvasRenderingContext2D | undefined;
  readonly bbox: { readonly top: number; readonly height: number };
}

/**
 * A top-to-bottom fill of a series colour over the plot box (alpha `top` at the top edge, `bottom`
 * at the base line). One translucent colour when the context draws no gradients (tests).
 */
export function verticalFill(
  plot: FillPlot,
  color: string,
  top: number,
  bottom: number,
): string | CanvasGradient {
  const ctx = plot.ctx;
  const gradient =
    ctx !== undefined && typeof ctx.createLinearGradient === 'function'
      ? (ctx.createLinearGradient(0, plot.bbox.top, 0, plot.bbox.top + plot.bbox.height) as
          CanvasGradient | undefined)
      : undefined;
  if (gradient === undefined || typeof gradient.addColorStop !== 'function') {
    return withAlpha(color, (top + bottom) / 2);
  }
  gradient.addColorStop(0, withAlpha(color, top));
  gradient.addColorStop(1, withAlpha(color, bottom));
  return gradient;
}

/** A translucent fill of a series colour: `#rrggbb` gets an alpha byte, other notations stay. */
export function withAlpha(color: string, alpha: number): string {
  if (!/^#[0-9a-f]{6}$/i.test(color)) {
    return color;
  }
  const byte = Math.round(Math.min(1, Math.max(0, alpha)) * 255);
  return `${color}${byte.toString(16).padStart(2, '0')}`;
}

/** Normalises chart values for uPlot: undefined, NaN and ±Infinity become null (a gap, never 0). */
export function toChartValues(
  values: readonly (number | null | undefined)[],
  length: number,
): (number | null)[] {
  const result: (number | null)[] = new Array<number | null>(length);
  for (let i = 0; i < length; i += 1) {
    const value = values[i];
    result[i] = typeof value === 'number' && Number.isFinite(value) ? value : null;
  }
  return result;
}

/**
 * The window of the click menu "Open XLog at this time" (05 §2.0-5): the point time ± range/60,
 * at least ± 1 minute.
 */
export function clickMenuRange(ts: number, range: TimeRange): TimeRange {
  const half = Math.max((range.to - range.from) / 60, 60_000);
  return { from: Math.round(ts - half), to: Math.round(ts + half) };
}

/** Index of the timestamp nearest to `x` in an ascending array, or -1 when empty. */
export function nearestIndex(ts: readonly number[], x: number): number {
  if (ts.length === 0) {
    return -1;
  }
  let lo = 0;
  let hi = ts.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if ((ts[mid] ?? 0) < x) {
      lo = mid + 1;
    } else {
      hi = mid;
    }
  }
  const after = ts[lo] ?? 0;
  const before = ts[lo - 1];
  return before !== undefined && x - before <= after - x ? lo - 1 : lo;
}

const SEVERITY_RANK = { critical: 2, warn: 1 } as const;

export interface MarkerGroup {
  /** Horizontal position in CSS px inside the plot area. */
  readonly left: number;
  /** The marker drawn for the group: the emphasised one, else the most severe, else the first. */
  readonly lead: ChartMarker;
  readonly markers: readonly ChartMarker[];
  /** True when the group holds the marker of the `alert=` deep-link key. */
  readonly emphasized: boolean;
}

/**
 * Groups markers that would overlap (closer than `minGapPx`) into one marker with a "+N" badge
 * (docs/15 §6.1). Markers outside [0, width] are dropped. The marker whose id equals
 * `emphasizedId` (deep link `alert=`, docs/15 §4.3 item 4) always leads its group.
 */
export function groupMarkers(
  markers: readonly ChartMarker[],
  toPx: (ts: number) => number,
  width: number,
  emphasizedId?: string | null,
  minGapPx = 12,
): MarkerGroup[] {
  const placed = markers
    .map((marker) => ({ marker, left: toPx(marker.ts) }))
    .filter(({ left }) => Number.isFinite(left) && left >= 0 && left <= width)
    .sort((a, b) => a.left - b.left || a.marker.ts - b.marker.ts);
  const groups: { left: number; markers: ChartMarker[] }[] = [];
  for (const { marker, left } of placed) {
    const last = groups[groups.length - 1];
    if (last !== undefined && left - last.left < minGapPx) {
      last.markers.push(marker);
    } else {
      groups.push({ left, markers: [marker] });
    }
  }
  return groups.map(({ left, markers: members }) => {
    const emphasized =
      emphasizedId !== undefined && emphasizedId !== null
        ? members.find((marker) => marker.id === emphasizedId)
        : undefined;
    const severe = [...members].sort(
      (a, b) =>
        (b.severity === undefined || b.severity === null ? 0 : SEVERITY_RANK[b.severity]) -
        (a.severity === undefined || a.severity === null ? 0 : SEVERITY_RANK[a.severity]),
    )[0];
    const lead = emphasized ?? severe ?? members[0];
    if (lead === undefined) {
      throw new Error('empty marker group');
    }
    return { left, lead, markers: members, emphasized: emphasized !== undefined };
  });
}

export interface OutageRect {
  readonly left: number;
  readonly width: number;
  readonly outage: ChartOutage;
}

/**
 * Rectangles of collection outages inside the plot (C-5, D-18): clipped to the visible range, an
 * ongoing outage (`to` null) extends to the end of the range, outages outside the range and empty
 * ones are dropped. A rectangle is at least 2 px wide so a short outage stays visible.
 */
export function outageRects(
  outages: readonly ChartOutage[],
  range: TimeRange,
  toPx: (ts: number) => number,
): OutageRect[] {
  const rects: OutageRect[] = [];
  for (const outage of outages) {
    const end = outage.to ?? range.to;
    const from = Math.max(outage.from, range.from);
    const to = Math.min(end, range.to);
    if (!(to > from)) {
      continue;
    }
    const left = toPx(from);
    const right = toPx(to);
    if (!Number.isFinite(left) || !Number.isFinite(right)) {
      continue;
    }
    rects.push({ left, width: Math.max(2, right - left), outage });
  }
  return rects;
}

/** Relative difference of a value to its baseline (0.1 = 10 % above), null when not comparable. */
export function baselineDifference(
  value: number | null | undefined,
  baseline: number | null | undefined,
): number | null {
  if (
    value === null ||
    value === undefined ||
    baseline === null ||
    baseline === undefined ||
    !Number.isFinite(value) ||
    !Number.isFinite(baseline) ||
    baseline === 0
  ) {
    return null;
  }
  return (value - baseline) / Math.abs(baseline);
}

/** At most this many rows in the accessible data table (docs/15 §6.1). */
export const A11Y_TABLE_MAX_ROWS = 100;

/**
 * Indices of the rows shown in the accessible table: all rows when there are at most `max`,
 * otherwise `max` evenly spaced rows including the first and the last.
 */
export function downsampleIndices(length: number, max = A11Y_TABLE_MAX_ROWS): number[] {
  if (length <= 0) {
    return [];
  }
  if (length <= max) {
    return Array.from({ length }, (_, index) => index);
  }
  const step = (length - 1) / (max - 1);
  const indices: number[] = [];
  for (let i = 0; i < max; i += 1) {
    const index = Math.round(i * step);
    if (indices[indices.length - 1] !== index) {
      indices.push(index);
    }
  }
  return indices;
}
