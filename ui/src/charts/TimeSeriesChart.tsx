// SPDX-License-Identifier: Apache-2.0
//
// Time series chart (docs/15 §6.1, DSN-15-04, F-U16, 05 §2.0-5): uPlot with the plugins markers,
// gapShading (outages, C-5), baseline, clickMenu and cursorSync. Lines break at null (D-09, D-16);
// a '1h' source is noted under the axis; the legend toggles a series on click and shows it alone
// on Shift+click; dragging selects a range for onZoom (global absolute range, docs/15 §5). A
// visually hidden table with at most 100 down-sampled rows serves screen readers.
//
// Visual rules (docs/15 §13.1, ADR-0010 C-271): series colours are tokens fixed per metric
// (metricColors.ts) resolved when the chart draws, and the chart draws again when the theme
// changes (themeWatch.ts); a value axis has one unit and one precision (axisFormat.ts) and ends on
// a tick (no line above the top label); the grid is horizontal only; the time axis is 24-hour in
// the screen locale (timeAxis.ts) with labels about 90 px apart while they show seconds, 70 px
// otherwise; bars are drawn first, translucent and thin, so they never hide a line; a series may
// start hidden (p99); the last bucket of a range that reaches "now" is still filling and is drawn
// dashed with a hollow end point instead of a drop; a series may carry its latest value for the
// legend and a limit that is not drawn (text in the legend and the tooltip, C-277 (3)). Event
// markers are on every chart (docs/05 §2.0-5; the `alert=` event emphasised everywhere, deep link
// 4, C-226 (8)) in one of two styles:
// `markerStyle="full"` (the traffic, response-time and error charts) shows the glyph, the "+N"
// badge, a faint band for alert transitions, a light dashed line for deploys and restarts, and a
// legend entry per type; the default 'quiet' shows a small tick and a faint line only, with the
// same tooltip and test hooks, so resource charts stay clean.
//
// CSP (docs/16 §9.9): uPlot's stylesheet is a bundled CSS file and uPlot sets element styles
// through the CSSOM only; markers and outages are DOM overlays styled by classes; collected
// strings (series labels such as pool names, event titles) render through SafeText.
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type MouseEvent as ReactMouseEvent,
} from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import uPlot from 'uplot';

import 'uplot/dist/uPlot.min.css';

import { Hint } from '../components/Hint';
import { Popup } from '../components/Popup';
import { SafeText } from '../components/SafeText';
import { ValueText } from '../components/ValueText';
import { canvasFont, resolveColor, type ColorToken } from '../styles/tokens';
import { formatDateTime, formatSignedPercent, type ValueUnit } from '../utils/format';

import {
  axisIncrements,
  axisSplits,
  axisTickLabels,
  roundedAxisScale,
  timeAxisSpace,
  VALUE_AXIS_SPACE,
} from './axisFormat';
import {
  baselineDifference,
  clickMenuRange,
  downsampleIndices,
  LINE_FILL_TOP,
  lineFillApplies,
  markerColorToken,
  markerLegend,
  markerShape,
  paintCss,
  partialBucketIndex,
  seriesDrawOrder,
  seriesPaints,
  toChartValues,
  verticalFill,
  type ChartBaseline,
  type ChartMarker,
  type ChartOutage,
  type ChartSeries,
  type MarkerGroup,
  type MarkerShape,
  type MarkerType,
  type OutageRect,
  type SeriesPaint,
  type TimeRange,
  withAlpha,
} from './chartModel';
import { baselineSeriesOptions } from './plugins/baseline';
import { clickMenuPlugin } from './plugins/clickMenu';
import { cursorSyncOptions } from './plugins/cursorSync';
import { gapShadingPlugin } from './plugins/gapShading';
import { markersPlugin } from './plugins/markers';
import { watchTheme } from './themeWatch';
import { timeAxisLabels } from './timeAxis';

import './chart.css';

export interface TimeSeriesChartProps {
  /** Translated chart title: accessible name and caption of the hidden data table. */
  readonly title: string;
  /** Shared x values (epoch ms, ascending). */
  readonly ts: readonly number[];
  readonly series: readonly ChartSeries[];
  /** The global time range: x scale and click-menu window. */
  readonly range: TimeRange;
  readonly baseline?: ChartBaseline | null;
  readonly markers?: readonly ChartMarker[];
  /**
   * How the event markers look. 'full' (the traffic, response-time and error charts of a screen):
   * glyph, "+N" badge, alert bands and legend entries. 'quiet' (default, every other chart): a
   * small tick and a faint line with the same tooltip; the `alert=` marker is emphasised in both.
   */
  readonly markerStyle?: 'full' | 'quiet';
  /** Event id of the `alert=` deep-link key (docs/15 §4.3 item 4). */
  readonly emphasizedMarkerId?: string | null;
  /**
   * Where the marker types of a 'full' chart are explained: 'chart' (default) lists them in the
   * chart's own legend; 'none' leaves them out because the group of charts shows one
   * ChartMarkerLegend above them (readability audit X-02: three small charts side by side
   * repeated the same "Deploy · Restart · Alert" line under each).
   */
  readonly markerLegend?: 'chart' | 'none';
  /**
   * The legend under the chart: 'chart' (default) lists the series (click toggles one); 'none'
   * leaves it out because the screen names the series once for a group of charts (the live
   * console's application colours, ADR-0011 C-329 (2)). The hidden data table stays.
   */
  readonly legend?: 'chart' | 'none';
  readonly outages?: readonly ChartOutage[];
  /** Envelope `meta.source`: '1h' and '1m' are noted under the axis. */
  readonly source?: 'raw' | '1m' | '1h' | 'mixed' | null;
  /** Charts with the same key share the cursor (uPlot.sync). */
  readonly syncKey?: string;
  /** Plot height in px. Default 200. */
  readonly height?: number;
  /**
   * The last bucket while it is still filling (the range reaches "now"): 'auto' (default) finds it
   * from the bucket width and the clock and draws it dashed with a hollow end point instead of a
   * drop; false draws every bucket as data.
   */
  readonly partialLastBucket?: 'auto' | false;
  /**
   * Legend note of the dashed companion lines (series with `companionOf`). Default "Dashed line:
   * maximum".
   */
  readonly companionLabel?: string;
  /** Drag-selected range (absolute, epoch ms). */
  readonly onZoom?: (from: number, to: number) => void;
  /** Click menu "Open XLog at this time" with ± range/60 (min 1 minute). */
  readonly onOpenXLog?: (range: TimeRange) => void;
  /** Click menu "Related list" at the clicked time. */
  readonly onRelatedList?: (ts: number) => void;
  readonly 'data-testid'?: string;
}

interface CursorState {
  readonly index: number;
  readonly left: number;
  readonly top: number;
  /** The bucket under the cursor is the one still filling. */
  readonly partial?: boolean;
}

/** The still-filling last bucket as drawn: its index and the values left out of uPlot's data. */
interface PartialBucket {
  readonly index: number;
  /** Per series (input order): the bucket's value, null when the series is not drawn dashed. */
  readonly values: readonly (number | null)[];
  /** Per series (input order): the value of the bucket before, where the dashed segment starts. */
  readonly previous: readonly (number | null)[];
}

const DEFAULT_HEIGHT = 200;
/** uPlot.Axis.Side.Right. */
const AXIS_SIDE_RIGHT = 1;
const EMPTY_SET: ReadonlySet<string> = new Set();
// Stable defaults: a new [] per render would re-run the redraw effect on every render.
const NO_MARKERS: readonly ChartMarker[] = [];
const NO_OUTAGES: readonly ChartOutage[] = [];

/** Same marker layout (positions, leads, sizes, emphasis): no state update, no re-render. */
function sameMarkerLayout(a: readonly MarkerGroup[], b: readonly MarkerGroup[]): boolean {
  return (
    a.length === b.length &&
    a.every((group, index) => {
      const other = b[index];
      return (
        other !== undefined &&
        other.left === group.left &&
        other.lead === group.lead &&
        other.emphasized === group.emphasized &&
        other.markers.length === group.markers.length &&
        other.markers.every((marker, position) => marker === group.markers[position])
      );
    })
  );
}

/** Same outage layout: no state update, no re-render. */
function sameOutageLayout(a: readonly OutageRect[], b: readonly OutageRect[]): boolean {
  return (
    a.length === b.length &&
    a.every((rect, index) => {
      const other = b[index];
      return (
        other !== undefined &&
        other.left === rect.left &&
        other.width === rect.width &&
        other.outage === rect.outage
      );
    })
  );
}
const TOOLTIP_WIDTH = 240;
/** Dash pattern of companion and dashed series (limits such as a maximum). */
const SERIES_DASH: readonly number[] = [5, 4];
/** Dash pattern (CSS px) of the still-filling last bucket. */
const PARTIAL_DASH: readonly number[] = [3, 3];
/** Bars: share of the bucket width and the widest bar in CSS px (thin, docs/15 §13.1). */
const BAR_SIZE: readonly [number, number] = [0.5, 12];
/** Narrowest bar in CSS px; below it the buckets are drawn as a stepped area (no comb). */
const MIN_BAR_PX = 3;
/** Fill and outline opacity of bars: translucent, so the lines drawn after them stay visible. */
const BAR_FILL_ALPHA = 0.3;
const BAR_STROKE_ALPHA = 0.6;
/** Area series: a top-to-bottom fill, stronger than the soft fill of lines (docs/15 §13.2). */
const AREA_FILL_TOP = 0.28;
const AREA_FILL_BOTTOM = 0.06;
/** Height of the x axis in CSS px (uPlot's default), for the plot height before the first layout. */
const X_AXIS_SIZE = 50;
/**
 * The plot height before the first layout: the chart less the x axis and the gap uPlot leaves
 * above the plot when there is no top axis (a third of the x axis size).
 */
function estimatedPlotHeight(height: number): number {
  return height - X_AXIS_SIZE - Math.round(X_AXIS_SIZE / 3);
}
/** Axis glyphs: 12px muted, the floor of C-283 (3) (docs/15 §13.1). */
const AXIS_FONT = canvasFont('fs-xs');
const NO_PAINT: SeriesPaint = { token: 'series-1', color: null, dashed: false };

/** The colour of a paint on the canvas, read now (tokens follow the theme). */
function paintColor(paint: SeriesPaint, element: Element | null): string {
  return paint.color ?? resolveColor(paint.token, element);
}

/** Device pixels per CSS pixel (uPlot draws in device pixels). */
function pixelRatio(): number {
  return typeof devicePixelRatio === 'number' && devicePixelRatio > 0 ? devicePixelRatio : 1;
}

/**
 * The still-filling last bucket at `now`, or null: its value of every solid series (a dashed limit
 * or companion is drawn as data). Off when `mode` is false.
 */
function findPartial(
  ts: readonly number[],
  values: readonly (readonly (number | null)[])[],
  paints: readonly SeriesPaint[],
  mode: 'auto' | false,
  now: number,
): PartialBucket | null {
  if (mode === false) {
    return null;
  }
  const index = partialBucketIndex(ts, now);
  if (index === null) {
    return null;
  }
  const partial = values.map((column, position) =>
    paints[position]?.dashed === true ? null : (column[index] ?? null),
  );
  const previous = values.map((column) => column[index - 1] ?? null);
  return partial.some((value) => value !== null) ? { index, values: partial, previous } : null;
}

/**
 * uPlot's data: x, the series in draw order (bars first) with the still-filling bucket left out,
 * then the baselines.
 */
function plotData(
  ts: readonly number[],
  values: readonly (readonly (number | null)[])[],
  order: readonly number[],
  baselines: readonly (readonly (number | null)[])[],
  partial: PartialBucket | null,
): uPlot.AlignedData {
  return [
    [...ts],
    ...order.map((position) => {
      const column = values[position] ?? [];
      if (partial === null || partial.values[position] === null) {
        return column as (number | null)[];
      }
      const copy = [...column];
      copy[partial.index] = null;
      return copy;
    }),
    ...baselines.map((column) => column as (number | null)[]),
  ];
}

/** Legend and tooltip swatch: a line in the series colour, dashed for limits and companions. */
function SeriesSwatch({ paint }: { readonly paint: SeriesPaint }) {
  return paint.dashed ? (
    <span
      className="chart-swatch chart-swatch--dashed"
      style={{ borderColor: paintCss(paint) }}
      aria-hidden="true"
    />
  ) : (
    <span className="chart-swatch" style={{ background: paintCss(paint) }} aria-hidden="true" />
  );
}

/** Inline SVG glyph of a marker shape (docs/15 §6.1); attributes only, no style attribute. */
function MarkerGlyph({ shape }: { readonly shape: MarkerShape }) {
  switch (shape) {
    case 'triangle':
      return <path d="M5 1 L9 9 L1 9 Z" />;
    case 'dot':
      return <circle cx="5" cy="5" r="4" />;
    case 'ring':
      return <circle cx="5" cy="5" r="3.5" className="chart-marker__ring" />;
    case 'diamond':
      return <path d="M5 0.5 L9.5 5 L5 9.5 L0.5 5 Z" />;
    case 'asterisk':
      return (
        <path
          d="M5 0.5 V9.5 M0.8 2.8 L9.2 7.2 M0.8 7.2 L9.2 2.8"
          className="chart-marker__stroke"
        />
      );
    case 'square':
      return <rect x="1.5" y="1.5" width="7" height="7" />;
  }
}

/** Translation keys of the event marker types (legend, tooltip). */
const MARKER_LABEL_KEYS = {
  deploy: 'component.chart.marker.deploy',
  start: 'component.chart.marker.start',
  stop: 'component.chart.marker.stop',
  config: 'component.chart.marker.config',
  alert: 'component.chart.marker.alert',
  state: 'component.chart.marker.state',
  apdex: 'component.chart.marker.apdex',
  crash: 'component.chart.marker.crash',
  gc: 'component.chart.marker.gc',
  custom: 'component.chart.marker.custom',
} as const satisfies Record<MarkerType, string>;

type MarkerLegendItem = ReturnType<typeof markerLegend>[number];

/** One marker type in a legend: its glyph in the marker colour, its name and count. */
function MarkerLegendEntry({
  entry,
  label,
}: {
  readonly entry: MarkerLegendItem;
  readonly label: string;
}) {
  const { t } = useTranslation();
  return (
    <li
      className="chart-legend__note"
      title={t('component.chart.markerLegendHint')}
      data-testid="chart-legend-marker"
      data-marker-type={entry.type}
      data-count={entry.count}
    >
      <svg
        viewBox="0 0 10 10"
        width="10"
        height="10"
        className={`chart-legend__glyph chart-legend__glyph--${markerColorToken({
          type: entry.type,
          severity: entry.critical ? 'critical' : null,
        })}`}
        aria-hidden="true"
      >
        <MarkerGlyph shape={markerShape(entry.type)} />
      </svg>
      {entry.count > 1 ? t('component.chart.markerLegend', { label, count: entry.count }) : label}
    </li>
  );
}

export interface ChartMarkerLegendProps {
  /** The markers of the chart group (the same list the charts get). */
  readonly markers: readonly ChartMarker[];
  /** The shown range: markers outside it are not counted. */
  readonly range: TimeRange;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/**
 * The event marker types of a group of charts, once (readability audit X-02): put it above or
 * under the group and give the charts `markerLegend="none"`. Renders nothing without markers in
 * the range.
 */
export function ChartMarkerLegend({
  markers,
  range,
  className,
  'data-testid': testId,
}: ChartMarkerLegendProps) {
  const { t } = useTranslation();
  const entries = useMemo(() => markerLegend(markers, range), [markers, range]);
  if (entries.length === 0) {
    return null;
  }
  return (
    <ul
      className={`chart-legend chart-legend--markers${className === undefined ? '' : ` ${className}`}`}
      aria-label={t('component.chart.markerLegendGroup')}
      data-testid={testId ?? 'chart-marker-legend'}
    >
      {entries.map((entry) => (
        <MarkerLegendEntry
          key={entry.type}
          entry={entry}
          label={t(MARKER_LABEL_KEYS[entry.type])}
        />
      ))}
    </ul>
  );
}

function yScaleKey(unit: ValueUnit): string {
  return `y-${unit}`;
}

/** uPlot chart wrapper with legend, tooltip, click menu, markers, outages and an accessible table. */
export function TimeSeriesChart({
  title,
  ts,
  series,
  range,
  baseline,
  markers = NO_MARKERS,
  markerStyle = 'quiet',
  emphasizedMarkerId,
  markerLegend: markerLegendPlace = 'chart',
  legend = 'chart',
  outages = NO_OUTAGES,
  source,
  syncKey,
  height = DEFAULT_HEIGHT,
  partialLastBucket = 'auto',
  companionLabel,
  onZoom,
  onOpenXLog,
  onRelatedList,
  'data-testid': testId,
}: TimeSeriesChartProps) {
  const { t, i18n } = useTranslation();
  const locale = i18n.resolvedLanguage ?? 'en';
  const containerRef = useRef<HTMLDivElement>(null);
  const plotRef = useRef<uPlot | null>(null);
  const [over, setOver] = useState<HTMLDivElement | null>(null);
  const [hiddenState, setHiddenState] = useState<{
    readonly key: string;
    readonly hidden: ReadonlySet<string>;
  }>({ key: '', hidden: new Set() });
  const [markerGroups, setMarkerGroups] = useState<MarkerGroup[]>([]);
  const [outageBoxes, setOutageBoxes] = useState<OutageRect[]>([]);
  const [cursor, setCursor] = useState<CursorState | null>(null);
  const [menu, setMenu] = useState<CursorState | null>(null);
  const quietMarkers = markerStyle === 'quiet';
  // The still-filling last bucket as last given to uPlot (set where the data is handed over).
  const partialRef = useRef<PartialBucket | null>(null);

  // Latest values for uPlot callbacks, which are created once per chart structure.
  const latest = useRef({ range, markers, quietMarkers, emphasizedMarkerId, outages, onZoom, ts });
  useEffect(() => {
    latest.current = { range, markers, quietMarkers, emphasizedMarkerId, outages, onZoom, ts };
  });

  // Baseline lines follow their series (same colour, same unit scale).
  const baselineSeries = useMemo(
    () =>
      baseline === undefined || baseline === null
        ? []
        : series
            // A companion (a maximum) has no baseline line of its own: it would only add noise.
            .map((item, index) => ({
              item,
              index,
              values: item.companionOf === undefined ? baseline.values[item.key] : undefined,
            }))
            .filter(
              (
                entry,
              ): entry is {
                item: ChartSeries;
                index: number;
                values: readonly (number | null | undefined)[];
              } => entry.values !== undefined,
            ),
    [baseline, series],
  );
  const offsetLabel =
    baseline?.label ??
    (baseline?.offset === '7d'
      ? t('component.chart.baseline.sevenDays')
      : t('component.chart.baseline.oneDay'));
  const baselineColor = baseline?.color ?? null;
  const baselineToken: ColorToken | null = baseline?.colorToken ?? null;
  const paints = useMemo(() => seriesPaints(series), [series]);

  // Values normalised once per input (null for gaps, never 0): uPlot data, tooltip and the table.
  const normalized = useMemo(() => {
    const length = ts.length;
    const values = series.map((item) => toChartValues(item.values, length));
    const baselineValues = new Map(
      baselineSeries.map((entry) => [entry.item.key, toChartValues(entry.values, length)]),
    );
    return { values, baselineValues };
  }, [ts, series, baselineSeries]);
  // uPlot draws the series in this order: bars first, so they never cover a line.
  const order = useMemo(() => seriesDrawOrder(series), [series]);
  const baselineColumns = useMemo(
    () => baselineSeries.map((entry) => normalized.baselineValues.get(entry.item.key) ?? []),
    [baselineSeries, normalized],
  );

  // Structure: a new uPlot instance when series, units, kinds, baseline or size change.
  const units = useMemo(() => [...new Set(series.map((item) => item.unit))], [series]);
  const structureKey = JSON.stringify({
    series: series.map((item) => [
      item.key,
      item.unit,
      item.kind ?? 'line',
      item.color ?? '',
      item.colorToken ?? '',
      item.dash === true,
      item.companionOf ?? '',
      item.label,
      item.defaultHidden === true,
    ]),
    baseline: baselineSeries.map((entry) => entry.item.key),
    offset: baseline?.offset ?? null,
    offsetLabel: baseline?.label ?? null,
    baselineColor,
    baselineToken,
    height,
    syncKey: syncKey ?? null,
    locale,
    partialLastBucket,
  });

  // Series that start hidden (p99) and their baselines: the legend state of a new structure.
  const defaultHidden = useMemo((): ReadonlySet<string> => {
    const keys = series
      .filter((item) => item.defaultHidden === true && item.companionOf === undefined)
      .flatMap((item) => [item.key, `${item.key}:baseline`]);
    return keys.length === 0 ? EMPTY_SET : new Set(keys);
  }, [series]);
  // Legend state belongs to one chart structure: a new structure starts from the defaults.
  const hidden = hiddenState.key === structureKey ? hiddenState.hidden : defaultHidden;
  const setHidden = (next: ReadonlySet<string>): void => {
    setHiddenState({ key: structureKey, hidden: next });
  };

  const onPointClick = useCallback((index: number, left: number, top: number) => {
    setCursor(null);
    setMenu({ index, left, top });
  }, []);

  // Inputs of the uPlot instance, read when the structure key changes.
  const structure = useRef({
    units,
    series,
    paints,
    order,
    defaultHidden,
    baselineSeries,
    baselineColumns,
    offsetLabel,
    baselineColor,
    baselineToken,
    height,
    syncKey,
    locale,
    ts,
    values: normalized.values,
    partialLastBucket,
    onPointClick,
  });
  useEffect(() => {
    structure.current = {
      units,
      series,
      paints,
      order,
      defaultHidden,
      baselineSeries,
      baselineColumns,
      offsetLabel,
      baselineColor,
      baselineToken,
      height,
      syncKey,
      locale,
      ts,
      values: normalized.values,
      partialLastBucket,
      onPointClick,
    };
  });

  useEffect(() => {
    const container = containerRef.current;
    if (container === null) {
      return undefined;
    }
    const {
      units,
      series,
      paints,
      order,
      defaultHidden,
      baselineSeries,
      baselineColumns,
      offsetLabel,
      baselineColor,
      baselineToken,
      height,
      syncKey,
      locale,
      ts,
      values,
      partialLastBucket,
      onPointClick,
    } = structure.current;
    const width = Math.max(container.clientWidth, 320);
    // Colours are functions: uPlot calls them on every draw, so a theme change only needs a redraw.
    const axisStroke = (): string => resolveColor('chart-axis', container);
    const gridStroke = (): string => resolveColor('chart-grid', container);
    const scales: uPlot.Scales = {
      x: { time: true, range: () => [latest.current.range.from, latest.current.range.to] },
    };
    // uPlot index (1-based) of each series in input order.
    const plotIndex = new Map(order.map((position, drawn) => [position, drawn + 1]));
    // The tick spacing each value scale was rounded to: the axis draws its ticks with it, so the
    // top of the range is always a labelled tick (UI review round 4: the first range is computed
    // before the plot is laid out, and uPlot then chose a wider spacing for the real height).
    const axisSteps = new Map<string, number | null>();
    // Set while a range was computed from the estimated height; the plot re-ranges once laid out.
    let rangedBeforeLayout = false;
    for (const unit of units) {
      const key = yScaleKey(unit);
      const incrs = axisIncrements(unit);
      scales[key] = {
        // From 0 to the first tick at or above the data (docs/15 §13.1): no line runs above the
        // top label. The still-filling bucket is left out of uPlot's data, so it is added here.
        range: (u, min, max) => {
          let low: number | null = Number.isFinite(min) ? min : null;
          let high: number | null = Number.isFinite(max) ? max : null;
          const partial = partialRef.current;
          if (partial !== null) {
            series.forEach((item, position) => {
              const value = partial.values[position];
              const shown = u.series[plotIndex.get(position) ?? 0]?.show !== false;
              if (item.unit === unit && value !== null && value !== undefined && shown) {
                low = low === null ? value : Math.min(low, value);
                high = high === null ? value : Math.max(high, value);
              }
            });
          }
          const laidOut = u.bbox.height > 0;
          if (!laidOut) {
            rangedBeforeLayout = true;
          }
          const plotHeight = laidOut ? u.bbox.height / pixelRatio() : estimatedPlotHeight(height);
          const rounded = roundedAxisScale(low, high, incrs, plotHeight, VALUE_AXIS_SPACE);
          axisSteps.set(key, rounded.incr);
          return rounded.range;
        },
      };
    }
    const axes: uPlot.Axis[] = [
      {
        stroke: axisStroke,
        font: AXIS_FONT,
        // Horizontal grid lines only (docs/15 §13.1).
        grid: { show: false },
        ticks: { stroke: gridStroke },
        // About 90 px between labels that carry seconds, 70 px otherwise.
        space: (_u, _axisIdx, scaleMin, scaleMax, plotDim) =>
          timeAxisSpace(scaleMin, scaleMax, plotDim),
        values: (_u, splits, _axisIdx, _space, incr) => timeAxisLabels(splits, incr, locale),
      },
      ...units.slice(0, 2).map((unit, index): uPlot.Axis => {
        const key = yScaleKey(unit);
        const step = (found: number): number => axisSteps.get(key) ?? found;
        const axis: uPlot.Axis = {
          scale: key,
          stroke: axisStroke,
          font: AXIS_FONT,
          grid: { show: index === 0, stroke: gridStroke, width: 1 },
          ticks: { show: false },
          size: 64,
          space: VALUE_AXIS_SPACE,
          incrs: [...axisIncrements(unit)],
          // Ticks on the spacing the range was rounded to (uPlot's own choice only as a fallback).
          splits: (_u, _axisIdx, scaleMin, scaleMax, foundIncr) =>
            axisSplits(scaleMin, scaleMax, step(foundIncr)) ??
            axisSplits(scaleMin, scaleMax, foundIncr) ??
            [],
          // One unit and one precision for the whole axis (axisFormat.ts).
          values: (_u, splits, _axisIdx, _space, incr) =>
            axisTickLabels(splits, step(incr), unit, locale),
        };
        // uPlot.Axis.Side is an ambient const enum, which isolatedModules cannot reference:
        // the second unit goes on the right side (Side.Right = 1); the default is left.
        if (index === 1) {
          Reflect.set(axis, 'side', AXIS_SIDE_RIGHT);
        }
        return axis;
      }),
    ];
    // The soft fill under lines when the chart has one or two solid lines (docs/15 §13.2).
    const filledLines = lineFillApplies(series, paints);
    const uSeries: uPlot.Series[] = [
      {},
      ...order.map((index): uPlot.Series => {
        const item = series[index] as ChartSeries;
        const paint = paints[index] ?? NO_PAINT;
        const color = (): string => paintColor(paint, container);
        const base: uPlot.Series = {
          label: item.label,
          scale: yScaleKey(item.unit),
          stroke: color,
          width: 1.5,
          spanGaps: false,
          show: !defaultHidden.has(item.companionOf ?? item.key),
          points: { show: false },
          ...(paint.dashed ? { dash: [...SERIES_DASH] } : {}),
        };
        if (item.kind === 'area') {
          return {
            ...base,
            fill: (u: uPlot) => verticalFill(u, color(), AREA_FILL_TOP, AREA_FILL_BOTTOM),
          };
        }
        if (item.kind !== 'bar' && !paint.dashed && filledLines) {
          return { ...base, fill: (u: uPlot) => verticalFill(u, color(), LINE_FILL_TOP, 0) };
        }
        if (item.kind === 'bar') {
          // Thin translucent bars behind the lines (they are drawn first). When the buckets are
          // too many for bars of MIN_BAR_PX (a long range: 180 GC pause bars in 280 px read as a
          // comb, round 4) the same values are drawn as a stepped translucent area instead.
          const bars = uPlot.paths.bars?.({ size: [...BAR_SIZE] });
          const steps = uPlot.paths.stepped?.({ align: 1 });
          const paths: uPlot.Series.PathBuilder | undefined =
            bars === undefined
              ? undefined
              : (u, seriesIdx, idx0, idx1) => {
                  const buckets = Math.max(1, idx1 - idx0 + 1);
                  const barWidth = (u.bbox.width / pixelRatio() / buckets) * BAR_SIZE[0];
                  return steps !== undefined && barWidth < MIN_BAR_PX
                    ? steps(u, seriesIdx, idx0, idx1)
                    : bars(u, seriesIdx, idx0, idx1);
                };
          return {
            ...base,
            width: 1,
            stroke: () => withAlpha(color(), BAR_STROKE_ALPHA),
            fill: () => withAlpha(color(), BAR_FILL_ALPHA),
            paths,
          };
        }
        return base;
      }),
      ...baselineSeries.map((entry) => ({
        ...baselineSeriesOptions(
          `${entry.item.label} (${offsetLabel})`,
          () =>
            baselineColor ??
            resolveColor(baselineToken ?? (paints[entry.index] ?? NO_PAINT).token, container),
          yScaleKey(entry.item.unit),
        ),
        show: !defaultHidden.has(`${entry.item.key}:baseline`),
      })),
    ];
    // The still-filling last bucket: a dashed segment from the previous bucket and a hollow end
    // point (a bar: a dashed outline), in the series colour, over the plot area.
    const partialPlugin: uPlot.Plugin = {
      hooks: {
        draw: (u: uPlot) => {
          const partial = partialRef.current;
          const ctx = u.ctx as CanvasRenderingContext2D | null;
          if (partial === null || ctx === null || typeof ctx.save !== 'function') {
            return;
          }
          const ratio = pixelRatio();
          const xs = u.data[0];
          const x = u.valToPos(xs[partial.index] ?? Number.NaN, 'x', true);
          const xPrev = u.valToPos(xs[partial.index - 1] ?? Number.NaN, 'x', true);
          if (!Number.isFinite(x)) {
            return;
          }
          ctx.save();
          ctx.beginPath();
          ctx.rect(u.bbox.left, u.bbox.top, u.bbox.width, u.bbox.height);
          ctx.clip();
          series.forEach((item, position) => {
            const value = partial.values[position];
            const drawn = plotIndex.get(position) ?? 0;
            if (value === null || value === undefined || u.series[drawn]?.show === false) {
              return;
            }
            const color = paintColor(paints[position] ?? NO_PAINT, container);
            const scale = yScaleKey(item.unit);
            const y = u.valToPos(value, scale, true);
            ctx.strokeStyle = color;
            ctx.lineWidth = 1.5 * ratio;
            ctx.setLineDash(PARTIAL_DASH.map((step) => step * ratio));
            if (item.kind === 'bar') {
              const slot = Number.isFinite(xPrev) ? Math.abs(x - xPrev) : BAR_SIZE[1] * ratio;
              const barWidth = Math.min(BAR_SIZE[1] * ratio, slot * BAR_SIZE[0]);
              const zero = u.valToPos(0, scale, true);
              ctx.strokeRect(x - barWidth / 2, Math.min(y, zero), barWidth, Math.abs(zero - y));
              return;
            }
            const before = partial.previous[position];
            if (before !== null && before !== undefined && Number.isFinite(xPrev)) {
              ctx.beginPath();
              ctx.moveTo(xPrev, u.valToPos(before, scale, true));
              ctx.lineTo(x, y);
              ctx.stroke();
            }
            ctx.setLineDash([]);
            ctx.beginPath();
            ctx.arc(x, y, 2.5 * ratio, 0, Math.PI * 2);
            ctx.fillStyle = resolveColor('color-bg', container);
            ctx.fill();
            ctx.stroke();
          });
          ctx.restore();
        },
      },
    };
    const initialPartial = findPartial(ts, values, paints, partialLastBucket, Date.now());
    partialRef.current = initialPartial;
    const data = plotData(ts, values, order, baselineColumns, initialPartial);
    const options: uPlot.Options = {
      width,
      height,
      ms: 1,
      scales,
      axes,
      series: uSeries,
      legend: { show: false },
      cursor: {
        drag: { x: true, y: false, setScale: false },
        sync: cursorSyncOptions(syncKey),
        points: { size: 6 },
      },
      hooks: {
        setSelect: [
          (u) => {
            const selection = u.select;
            if (selection.width > 2) {
              const from = u.posToVal(selection.left, 'x');
              const to = u.posToVal(selection.left + selection.width, 'x');
              latest.current.onZoom?.(Math.round(from), Math.round(to));
            }
            u.setSelect({ left: 0, top: 0, width: 0, height: 0 }, false);
          },
        ],
        setCursor: [
          (u) => {
            const index = u.cursor.idx;
            const left = u.cursor.left ?? -1;
            if (index === null || index === undefined || left < 0) {
              setCursor(null);
            } else {
              const partial = partialRef.current?.index === index;
              setCursor({ index, left, top: u.cursor.top ?? 0, partial });
            }
          },
        ],
      },
      plugins: [
        markersPlugin({
          getMarkers: () => latest.current.markers,
          getEmphasizedId: () => latest.current.emphasizedMarkerId,
          isQuiet: () => latest.current.quietMarkers,
          colorOf: (marker) => resolveColor(markerColorToken(marker), container),
          onLayout: (groups) => {
            setMarkerGroups((current) => (sameMarkerLayout(current, groups) ? current : groups));
          },
        }),
        gapShadingPlugin({
          getOutages: () => latest.current.outages,
          getRange: () => latest.current.range,
          onLayout: (rects) => {
            setOutageBoxes((current) => (sameOutageLayout(current, rects) ? current : rects));
          },
        }),
        clickMenuPlugin({ onPointClick }),
        partialPlugin,
        {
          hooks: {
            ready: (u: uPlot) => {
              setOver(u.over);
              // The first ranges used the estimated plot height: range again with the real one
              // (a redraw re-ranges the value scales; after this commit, not inside it).
              if (rangedBeforeLayout) {
                rangedBeforeLayout = false;
                queueMicrotask(() => {
                  if (plotRef.current === u) {
                    u.redraw();
                  }
                });
              }
            },
          },
        },
      ],
    };
    const plot = new uPlot(options, data, container);
    plotRef.current = plot;
    const stopThemeWatch = watchTheme(() => {
      plot.redraw(false, true);
    });

    let observer: ResizeObserver | undefined;
    if (typeof ResizeObserver === 'function') {
      observer = new ResizeObserver((entries) => {
        const entry = entries[0];
        if (entry !== undefined) {
          plot.setSize({ width: Math.max(Math.floor(entry.contentRect.width), 320), height });
        }
      });
      observer.observe(container);
    }
    return () => {
      observer?.disconnect();
      stopThemeWatch();
      plot.destroy();
      plotRef.current = null;
    };
    // The instance is rebuilt only when the structure changes; data and range go through setData.
  }, [structureKey]);

  // Data and range updates; the still-filling bucket is found against the clock here.
  useEffect(() => {
    const plot = plotRef.current;
    if (plot === null) {
      return;
    }
    const partial = findPartial(ts, normalized.values, paints, partialLastBucket, Date.now());
    partialRef.current = partial;
    plot.setData(plotData(ts, normalized.values, order, baselineColumns, partial));
  }, [ts, normalized, paints, order, baselineColumns, partialLastBucket, range]);

  // Marker and outage inputs change without new data: redraw so the plugins lay them out again.
  useEffect(() => {
    plotRef.current?.redraw(false, false);
  }, [markers, quietMarkers, outages, emphasizedMarkerId]);

  const applyVisibility = (next: ReadonlySet<string>): void => {
    setHidden(next);
    const plot = plotRef.current;
    if (plot === null) {
      return;
    }
    order.forEach((index, drawn) => {
      const item = series[index];
      if (item !== undefined) {
        // A companion (a maximum next to its "used" line) follows its parent.
        plot.setSeries(drawn + 1, { show: !next.has(item.companionOf ?? item.key) });
      }
    });
    baselineKeys.forEach((key, index) => {
      plot.setSeries(series.length + index + 1, { show: !next.has(key) });
    });
  };
  const baselineKeys = baselineSeries.map((entry) => `${entry.item.key}:baseline`);
  const primarySeries = series
    .map((item, index) => ({ item, index }))
    .filter(({ item }) => item.companionOf === undefined);
  const hasCompanions = primarySeries.length < series.length;
  const legendKeys = [...primarySeries.map(({ item }) => item.key), ...baselineKeys];
  const onLegendClick = (key: string, event: ReactMouseEvent<HTMLButtonElement>): void => {
    if (event.shiftKey) {
      const othersHidden = legendKeys.every(
        (candidate) => candidate === key || hidden.has(candidate),
      );
      applyVisibility(
        othersHidden && !hidden.has(key)
          ? new Set()
          : new Set(legendKeys.filter((candidate) => candidate !== key)),
      );
      return;
    }
    const next = new Set(hidden);
    if (next.has(key)) {
      next.delete(key);
    } else {
      next.add(key);
    }
    applyVisibility(next);
  };

  const markerLabel = (type: MarkerType): string => t(MARKER_LABEL_KEYS[type]);

  const overWidth = over?.clientWidth ?? 0;
  // Right of the cursor; flipped to its left near the right edge, but never past the chart's own
  // left edge (the y axis, offsetLeft of the plot area): a tooltip flipped out of a narrow chart
  // would cover the side menu or the next card.
  const tooltipLeft =
    cursor === null
      ? 0
      : cursor.left + 12 + TOOLTIP_WIDTH > overWidth && overWidth > 0
        ? Math.max(-(over?.offsetLeft ?? 0), cursor.left - TOOLTIP_WIDTH - 12)
        : cursor.left + 12;
  const tooltip =
    cursor === null || menu !== null || ts[cursor.index] === undefined ? null : (
      <div
        className="chart-tooltip"
        role="tooltip"
        data-testid="chart-tooltip"
        style={{
          left: tooltipLeft,
          top: Math.max(0, cursor.top - 8),
        }}
      >
        <div className="chart-tooltip__time">
          {formatDateTime(ts[cursor.index] ?? 0, locale)}
          {cursor.partial === true ? (
            <span className="chart-tooltip__partial"> · {t('component.chart.partialBucket')}</span>
          ) : null}
        </div>
        <table className="chart-tooltip__table">
          <tbody>
            {series.map((item, index) => {
              if (hidden.has(item.companionOf ?? item.key)) {
                return null;
              }
              const paint = paints[index] ?? NO_PAINT;
              const value = normalized.values[index]?.[cursor.index] ?? null;
              const baseValues = normalized.baselineValues.get(item.key);
              const baseValue =
                baseValues === undefined ? undefined : (baseValues[cursor.index] ?? null);
              const difference =
                baseValue === undefined ? null : baselineDifference(value, baseValue);
              return (
                <tr key={item.key}>
                  <td>
                    <SeriesSwatch paint={paint} />
                    <SafeText value={item.label} />
                  </td>
                  <td className="chart-tooltip__value">
                    <ValueText value={value} unit={item.unit} />
                    {item.limitNote === undefined ? null : (
                      <span className="chart-tooltip__limit" data-testid="chart-tooltip-limit">
                        {item.limitNote.label}{' '}
                        <ValueText value={item.limitNote.value} unit={item.unit} />
                      </span>
                    )}
                  </td>
                  {baseline === undefined || baseline === null ? null : (
                    <td className="chart-tooltip__baseline">
                      {baseValue === undefined ? null : (
                        <>
                          <ValueText value={baseValue} unit={item.unit} />
                          {difference === null ? null : (
                            <span className="chart-tooltip__diff">
                              {t('component.chart.vsBaseline', {
                                diff: formatSignedPercent(difference, locale),
                                offset: offsetLabel,
                              })}
                            </span>
                          )}
                        </>
                      )}
                    </td>
                  )}
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    );

  const clickTs = menu === null ? undefined : ts[menu.index];
  const menuNode =
    menu === null ||
    clickTs === undefined ||
    (onOpenXLog === undefined && onRelatedList === undefined) ? null : (
      <Popup
        open
        role="menu"
        label={t('component.chart.menu')}
        onClose={() => {
          setMenu(null);
        }}
        className="chart-menu"
        style={{ left: menu.left, top: menu.top }}
        data-testid="chart-click-menu"
      >
        <p className="chart-menu__time">{formatDateTime(clickTs, locale)}</p>
        {onOpenXLog === undefined ? null : (
          <button
            type="button"
            role="menuitem"
            className="popup__menu-item"
            onClick={() => {
              setMenu(null);
              onOpenXLog(clickMenuRange(clickTs, range));
            }}
            data-testid="chart-menu-xlog"
          >
            {t('component.chart.openXLog')}
          </button>
        )}
        {onRelatedList === undefined ? null : (
          <button
            type="button"
            role="menuitem"
            className="popup__menu-item"
            onClick={() => {
              setMenu(null);
              onRelatedList(clickTs);
            }}
            data-testid="chart-menu-related"
          >
            {t('component.chart.related')}
          </button>
        )}
      </Popup>
    );

  const markerLayer = markerGroups.map((group) => {
    const lead = group.lead;
    const more = group.markers.length - 1;
    // A quiet chart shows a tick; the `alert=` marker keeps its glyph on every chart.
    const quiet = quietMarkers && !group.emphasized;
    const label = [
      markerLabel(lead.type),
      lead.title ?? '',
      formatDateTime(lead.ts, locale),
      more > 0 ? t('component.chart.moreMarkers', { count: more }) : '',
    ]
      .filter((part) => part !== '')
      .join(' · ');
    return (
      <Hint
        key={`${lead.id}:${String(group.left)}`}
        title={
          <div>
            {group.markers.length > 1 ? (
              <p className="chart-marker-tip__count">
                {t('component.chart.markerCount', { count: group.markers.length })}
              </p>
            ) : null}
            <ul className="chart-marker-tip">
              {group.markers.slice(0, 10).map((marker) => (
                <li key={marker.id}>
                  <strong>{markerLabel(marker.type)}</strong>{' '}
                  <SafeText value={marker.title ?? null} peek={false} />
                  {marker.version === undefined || marker.version === null ? null : (
                    <>
                      {' '}
                      <SafeText value={marker.version} peek={false} mono />
                    </>
                  )}
                  <span className="chart-marker-tip__time">
                    {formatDateTime(marker.ts, locale)}
                  </span>
                </li>
              ))}
            </ul>
          </div>
        }
      >
        <button
          type="button"
          className={`chart-marker chart-marker--${markerShape(lead.type)}${group.emphasized ? ' chart-marker--emphasized' : ''}${
            quiet ? ' chart-marker--quiet' : ''
          }${
            lead.severity === 'critical'
              ? ' chart-marker--critical'
              : lead.severity === 'warn' || lead.type === 'alert'
                ? ' chart-marker--warn'
                : ''
          }`}
          style={{ left: group.left }}
          aria-label={label}
          data-testid="chart-marker"
          data-marker-id={lead.id}
          data-marker-type={lead.type}
          data-emphasized={group.emphasized ? 'true' : undefined}
          data-count={group.markers.length}
        >
          {quiet ? (
            <span className="chart-marker__tick" aria-hidden="true" />
          ) : (
            <svg viewBox="0 0 10 10" width="10" height="10" aria-hidden="true">
              <MarkerGlyph shape={markerShape(lead.type)} />
            </svg>
          )}
          {more > 0 && !quiet ? (
            <span className="chart-marker__more">
              {t('component.chart.moreMarkers', { count: more })}
            </span>
          ) : null}
        </button>
      </Hint>
    );
  });

  const outageLayer = outageBoxes.map((box, index) => (
    <div
      key={`${String(box.outage.from)}:${String(index)}`}
      className={
        box.outage.kind === 'maintenance'
          ? 'chart-outage chart-outage--maintenance'
          : box.outage.kind === 'pause'
            ? 'chart-outage chart-outage--pause'
            : 'chart-outage'
      }
      style={{ left: box.left, width: box.width }}
      data-testid={
        box.outage.kind === 'maintenance'
          ? 'chart-maintenance'
          : box.outage.kind === 'pause'
            ? 'chart-pause'
            : 'chart-outage'
      }
      data-from={box.outage.from}
      data-to={box.outage.to ?? undefined}
      aria-hidden="true"
    />
  ));

  // Event markers in the range: one legend entry per type, so the shapes explain themselves.
  // Quiet charts list no marker types (their ticks explain themselves in the tooltip).
  const legendMarkers = useMemo(
    () => (quietMarkers || markerLegendPlace === 'none' ? [] : markerLegend(markers, range)),
    [quietMarkers, markerLegendPlace, markers, range],
  );
  // The legend counts the outages that overlap the shown range, like the shading.
  const shown = outages.filter(
    (outage) => (outage.to ?? range.to) > range.from && outage.from < range.to,
  );
  const outagesInRange = shown.filter(
    (outage) => outage.kind !== 'maintenance' && outage.kind !== 'pause',
  ).length;
  // Maintenance windows (ADR-0010 C-285 (2)) and pauses (BUSY, ADR-0011 C-321) have their own
  // legend entries.
  const maintenanceInRange = shown.filter((outage) => outage.kind === 'maintenance').length;
  const pausesInRange = shown.filter((outage) => outage.kind === 'pause').length;
  // The hidden data table changes with the data only, not with every cursor move.
  const a11yTable = useMemo(() => {
    const rows = downsampleIndices(ts.length);
    return (
      <table className="visually-hidden" data-testid="chart-a11y-table">
        <caption>{t('component.chart.tableCaption', { title })}</caption>
        <thead>
          <tr>
            <th scope="col">{t('component.chart.time')}</th>
            {series.map((item) => (
              <th key={item.key} scope="col">
                <SafeText value={item.label} peek={false} />
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((rowIndex) => (
            <tr key={rowIndex}>
              <th scope="row">{formatDateTime(ts[rowIndex] ?? 0, locale)}</th>
              {series.map((item, index) => (
                <td key={item.key}>
                  <ValueText
                    value={normalized.values[index]?.[rowIndex] ?? null}
                    unit={item.unit}
                  />
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    );
  }, [t, title, series, ts, locale, normalized]);
  return (
    <figure className="ts-chart" aria-label={title} data-testid={testId ?? 'time-series-chart'}>
      <div ref={containerRef} className="ts-chart__plot" />
      {over === null
        ? null
        : createPortal(
            <>
              {outageLayer}
              {markerLayer}
              {tooltip}
              {menuNode}
            </>,
            over,
          )}
      {source === '1h' || source === '1m' ? (
        <p className="ts-chart__source" data-testid="chart-source">
          {source === '1h' ? t('component.chart.source1h') : t('component.chart.source1m')}
        </p>
      ) : null}
      <ul
        className="chart-legend"
        aria-label={t('component.chart.legend')}
        hidden={legend === 'none'}
      >
        {primarySeries.map(({ item, index }) => (
          <li key={item.key}>
            <button
              type="button"
              className="chart-legend__item"
              aria-pressed={!hidden.has(item.key)}
              title={t('component.chart.legendHint')}
              onClick={(event) => {
                onLegendClick(item.key, event);
              }}
              data-testid="chart-legend-item"
              data-series={item.key}
            >
              <SeriesSwatch paint={paints[index] ?? NO_PAINT} />
              <SafeText value={item.label} />
              {item.legendValue === undefined ? null : (
                <ValueText
                  value={item.legendValue}
                  unit={item.unit}
                  className="chart-legend__value"
                  data-testid="chart-legend-value"
                />
              )}
              {item.limitNote === undefined ? null : (
                <span className="chart-legend__limit" data-testid="chart-legend-limit">
                  {item.limitNote.label} <ValueText value={item.limitNote.value} unit={item.unit} />
                </span>
              )}
            </button>
          </li>
        ))}
        {baselineSeries.map((entry, position) => {
          const key = baselineKeys[position] ?? entry.item.key;
          return (
            <li key={key}>
              <button
                type="button"
                className="chart-legend__item"
                aria-pressed={!hidden.has(key)}
                title={t('component.chart.legendHint')}
                onClick={(event) => {
                  onLegendClick(key, event);
                }}
                data-testid="chart-legend-item"
                data-series={key}
              >
                <span
                  className="chart-swatch chart-swatch--dashed chart-swatch--baseline"
                  style={{
                    borderColor:
                      baselineColor ??
                      (baselineToken === null
                        ? paintCss(paints[entry.index] ?? NO_PAINT)
                        : `var(--${baselineToken})`),
                  }}
                  aria-hidden="true"
                />
                <SafeText value={entry.item.label} />
                <span className="chart-legend__suffix">{offsetLabel}</span>
              </button>
            </li>
          );
        })}
        {hasCompanions ? (
          <li className="chart-legend__note" data-testid="chart-legend-companion">
            <span
              className="chart-swatch chart-swatch--dashed chart-swatch--note"
              aria-hidden="true"
            />
            {companionLabel ?? t('component.chart.companion')}
          </li>
        ) : null}
        {legendMarkers.map((entry) => (
          <MarkerLegendEntry key={entry.type} entry={entry} label={markerLabel(entry.type)} />
        ))}
        {outagesInRange > 0 ? (
          <li className="chart-legend__outages" data-testid="chart-outage-legend">
            <span className="chart-swatch chart-swatch--hatch" aria-hidden="true" />
            {t('component.chart.outages', { count: outagesInRange })}
          </li>
        ) : null}
        {maintenanceInRange > 0 ? (
          <li className="chart-legend__outages" data-testid="chart-maintenance-legend">
            <span className="chart-swatch chart-swatch--maintenance" aria-hidden="true" />
            {t('component.chart.maintenance', { count: maintenanceInRange })}
          </li>
        ) : null}
        {pausesInRange > 0 ? (
          <li className="chart-legend__outages" data-testid="chart-pause-legend">
            <span className="chart-swatch chart-swatch--pause" aria-hidden="true" />
            {t('component.chart.pauses', { count: pausesInRange })}
          </li>
        ) : null}
      </ul>
      {/* A table keeps the height of its rows whatever `height: 1px` says, so the hidden table
          alone would stretch the page below the chart; the 1 px block around it clips it. */}
      <div className="visually-hidden" data-testid="chart-a11y-table-box">
        {a11yTable}
      </div>
    </figure>
  );
}
