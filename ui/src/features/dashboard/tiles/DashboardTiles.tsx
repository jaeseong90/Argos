// SPDX-License-Identifier: Apache-2.0
//
// The six key metrics of the dashboard (05 §2.3-1, docs/15 §6.2, §9.2 top line, §9.13 "핵심 지표
// 6개를 한 카드 안 칸 나눔"): TPS, average, p95 and p99 response time, error rate and active
// transactions as the cells of one card, separated by vertical rules. Each cell shows its value,
// the change against the global `tileRef` basis (previous period or 7 days ago) and a small trend
// of the range with the baseline drawn dashed behind it when the baseline toggle is on. The server
// gives TPS, average, p95, p99 and active transactions as relative changes and the error rate as an
// absolute difference (docs/14 dashboard_get, ADR-0010 C-212 (1): the active change compares the
// live count with the basis range's mean, so it is missing for a range that does not end now). A
// missing value is the dash, never 0 (T-UI-007). A missing delta (no or 0 comparison value) reads
// "No comparison data", and a relative change beyond ±999 % is clamped with both raw values in its
// tooltip (ADR-0010 C-211 (3), tileDelta.ts). A cell is a button that scrolls to its chart. Each
// cell keeps its raw value in `data-value` ("null" when missing) and its delta and basis on the
// `…-delta` element, so tests compare the screen with the API.
import { useTranslation } from 'react-i18next';

import { DeltaValue, type GoodDirection } from '../../../components/DeltaValue';
import { ValueText } from '../../../components/ValueText';
import type { ValueUnit } from '../../../utils/format';
import { isMissing, MISSING_DASH } from '../../../utils/missing';
import type { PanelId } from '../charts/panels';
import type { BaselineKey, DashboardModel, SeriesValues } from '../data/model';

import { formatTileRaw, pointsTileDelta, relativeTileDelta, tileGoodWhen } from './tileDelta';

export type TileId = 'tps' | 'avg' | 'p95' | 'p99' | 'error-rate' | 'active';

interface TileSpec {
  readonly id: TileId;
  readonly value: number | null;
  readonly unit: ValueUnit;
  readonly sparkline: SeriesValues;
  /** The baseline series of the same metric (only while the baseline toggle is on). */
  readonly baseline: SeriesValues | null;
  readonly panel: PanelId;
  readonly delta: { readonly value: number | null; readonly mode: 'relative' | 'absolute' } | null;
  readonly goodWhen: GoodDirection;
}

function baselineOf(model: DashboardModel, key: BaselineKey): SeriesValues | null {
  return model.baseline?.values[key] ?? null;
}

/** The tiles of a model (pure, tested): values, units, deltas and the panel each tile opens. */
export function tileSpecs(model: DashboardModel): TileSpec[] {
  const { tiles, delta, series } = model;
  return [
    {
      id: 'tps',
      value: tiles.tps,
      unit: 'rate',
      sparkline: series.tps,
      baseline: baselineOf(model, 'tps'),
      panel: 'tps',
      delta: { value: delta.tps, mode: 'relative' },
      goodWhen: 'neutral',
    },
    {
      id: 'avg',
      value: tiles.avg_ms,
      unit: 'ms',
      sparkline: series.avg,
      baseline: baselineOf(model, 'avg'),
      panel: 'response',
      delta: { value: delta.avg_ms, mode: 'relative' },
      goodWhen: 'down',
    },
    {
      id: 'p95',
      value: tiles.p95_ms,
      unit: 'ms',
      sparkline: series.p95,
      baseline: baselineOf(model, 'p95'),
      panel: 'response',
      delta: { value: delta.p95_ms, mode: 'relative' },
      goodWhen: 'down',
    },
    {
      id: 'p99',
      value: tiles.p99_ms,
      unit: 'ms',
      sparkline: series.p99,
      baseline: baselineOf(model, 'p99'),
      panel: 'response',
      delta: { value: delta.p99_ms, mode: 'relative' },
      goodWhen: 'down',
    },
    {
      id: 'error-rate',
      value: tiles.error_rate,
      unit: 'ratio',
      sparkline: series.error_rate,
      baseline: baselineOf(model, 'error_rate'),
      panel: 'error-rate',
      delta: { value: delta.error_rate, mode: 'absolute' },
      goodWhen: 'down',
    },
    {
      id: 'active',
      value: tiles.active,
      unit: 'count',
      sparkline: series.active,
      baseline: null,
      panel: 'active',
      delta: { value: delta.active, mode: 'relative' },
      goodWhen: 'neutral',
    },
  ];
}

/** `data-value` of a raw number: the number as JSON, "null" when missing. */
export function rawValue(value: number | null): string {
  return value === null ? 'null' : String(value);
}

const TREND_WIDTH = 100;
const TREND_HEIGHT = 24;

/**
 * SVG paths of a cell trend: the series and its baseline on one shared scale (so the two are
 * comparable), null breaking either line (D-09, D-16), and the soft fill under each run of the
 * series (`area`, visual language v2, docs/15 §13.2). Empty strings when there is nothing to draw.
 */
export function trendPaths(
  values: SeriesValues,
  baseline: SeriesValues | null,
): { readonly line: string; readonly base: string; readonly area: string } {
  const all = [...values, ...(baseline ?? [])].filter(
    (v): v is number => v !== null && Number.isFinite(v),
  );
  if (all.length === 0) {
    return { line: '', base: '', area: '' };
  }
  const min = Math.min(...all);
  const max = Math.max(...all);
  const span = max - min || 1;
  const path = (list: SeriesValues): string => {
    const step = list.length > 1 ? TREND_WIDTH / (list.length - 1) : 0;
    let out = '';
    let penDown = false;
    list.forEach((value, index) => {
      if (value === null || !Number.isFinite(value)) {
        penDown = false;
        return;
      }
      const x = (index * step).toFixed(2);
      // A flat series sits in the middle.
      const y = (
        max === min
          ? TREND_HEIGHT / 2
          : TREND_HEIGHT - 1 - ((value - min) / span) * (TREND_HEIGHT - 2)
      ).toFixed(2);
      out += `${penDown ? 'L' : 'M'}${x} ${y}`;
      penDown = true;
    });
    return out;
  };
  // Each run of present values closed down to the bottom edge (a gap stays empty, D-09).
  const area = (list: SeriesValues): string => {
    const step = list.length > 1 ? TREND_WIDTH / (list.length - 1) : 0;
    const bottom = String(TREND_HEIGHT);
    let out = '';
    let run: string[] = [];
    const close = (): void => {
      if (run.length > 1) {
        const first = run[0]?.split(' ')[0] ?? '0';
        const last = run[run.length - 1]?.split(' ')[0] ?? '0';
        out += `M${first} ${bottom}L${run.join('L')}L${last} ${bottom}Z`;
      }
      run = [];
    };
    list.forEach((value, index) => {
      if (value === null || !Number.isFinite(value)) {
        close();
        return;
      }
      const y =
        max === min
          ? TREND_HEIGHT / 2
          : TREND_HEIGHT - 1 - ((value - min) / span) * (TREND_HEIGHT - 2);
      run.push(`${(index * step).toFixed(2)} ${y.toFixed(2)}`);
    });
    close();
    return out;
  };
  return {
    line: path(values),
    base: baseline === null ? '' : path(baseline),
    area: area(values),
  };
}

export interface DashboardTilesProps {
  readonly model: DashboardModel;
  /** Scrolls to a tile's chart (docs/15 §6.2 "클릭 → 관련 차트로 스크롤"). */
  readonly onOpenPanel: (panel: PanelId) => void;
}

export function DashboardTiles({ model, onOpenPanel }: DashboardTilesProps) {
  const { t, i18n } = useTranslation(['common', 'dashboard']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const label = (id: TileId): string => {
    switch (id) {
      case 'tps':
        return t('dashboard:tiles.tps');
      case 'avg':
        return t('dashboard:tiles.avg');
      case 'p95':
        return t('dashboard:tiles.p95');
      case 'p99':
        return t('dashboard:tiles.p99');
      case 'error-rate':
        return t('dashboard:tiles.errorRate');
      case 'active':
        return t('dashboard:tiles.active');
    }
  };
  const short = (id: TileId): string => {
    switch (id) {
      case 'tps':
        return t('dashboard:kpi.tps');
      case 'avg':
        return t('dashboard:kpi.avg');
      case 'p95':
        return t('dashboard:kpi.p95');
      case 'p99':
        return t('dashboard:kpi.p99');
      case 'error-rate':
        return t('dashboard:kpi.errorRate');
      case 'active':
        return t('dashboard:kpi.active');
    }
  };
  const basis = model.delta.basis;
  const basisLabel =
    basis === '7d' ? t('dashboard:tileRef.sevenDays') : t('dashboard:tileRef.prev');
  const basisText =
    basis === '7d' ? t('component.statTile.basis.sevenDays') : t('component.statTile.basis.prev');
  const shown = (value: number | null, unit: ValueUnit): string =>
    value === null || !Number.isFinite(value) ? MISSING_DASH : formatTileRaw(value, unit, locale);
  const deltaProps = (tile: TileSpec) => {
    if (tile.delta === null) {
      return {};
    }
    const base = { value: tile.delta.value, mode: tile.delta.mode, noBasisText: true };
    if (tile.delta.mode !== 'relative') {
      // The error rate: a difference of two ratios, in percentage points (round 4).
      const change = tile.delta.value;
      if (change === null || !Number.isFinite(change)) {
        return { delta: base, display: null };
      }
      const points = pointsTileDelta(change, locale);
      return {
        delta: {
          ...base,
          value: points.value,
          text: t('dashboard:tileDelta.points', { value: points.number }),
        },
        display: null,
      };
    }
    const display = relativeTileDelta(tile.delta.value, tile.value, locale);
    if (display.kind !== 'value' || !display.clamped || display.text === null) {
      return { delta: base, display };
    }
    const detail = t('dashboard:tileDelta.detail', {
      current: shown(tile.value, tile.unit),
      basis: basisLabel,
      previous: shown(display.previous, tile.unit),
    });
    return { delta: { ...base, text: display.text, detail }, display };
  };
  return (
    <ul className="dashboard-kpis" aria-label={t('dashboard:tiles.label')}>
      {tileSpecs(model).map((tile) => {
        const { delta, display } = deltaProps(tile);
        const missing = isMissing(tile.value);
        const paths = trendPaths(tile.sparkline, tile.baseline);
        return (
          <li
            key={tile.id}
            className="dashboard-kpi"
            data-testid={`dashboard-tile-${tile.id}`}
            data-value={rawValue(tile.value)}
          >
            <button
              type="button"
              className={`dashboard-kpi__button dashboard-kpi--${tile.id}`}
              onClick={() => {
                onOpenPanel(tile.panel);
              }}
              data-testid={`dashboard-tile-${tile.id}-stat`}
              data-missing={missing ? 'true' : undefined}
            >
              <span className="dashboard-kpi__head">
                <span className="dashboard-kpi__label" aria-hidden="true">
                  {short(tile.id)}
                </span>
                <span className="visually-hidden">{label(tile.id)}</span>
                {delta === undefined ? null : (
                  <DeltaValue
                    value={delta.value}
                    goodWhen={tileGoodWhen(tile.delta?.value, delta.mode, tile.goodWhen)}
                    mode={delta.mode}
                    unit={tile.unit}
                    noBasisText={delta.noBasisText}
                    text={'text' in delta ? delta.text : undefined}
                    detail={'detail' in delta ? delta.detail : undefined}
                  />
                )}
              </span>
              <span
                className="dashboard-kpi__value"
                title={missing ? t('component.missing.noData') : undefined}
              >
                <ValueText value={tile.value} unit={tile.unit} />
              </span>
              <span className="visually-hidden">{basisText}</span>
              {paths.line === '' && paths.base === '' ? (
                <span className="dashboard-kpi__trend dashboard-kpi__trend--empty" />
              ) : (
                <svg
                  className="dashboard-kpi__trend"
                  viewBox={`0 0 ${String(TREND_WIDTH)} ${String(TREND_HEIGHT)}`}
                  preserveAspectRatio="none"
                  aria-hidden="true"
                  data-testid="stat-tile-sparkline"
                >
                  {paths.area === '' ? null : (
                    <path className="dashboard-kpi__area" d={paths.area} />
                  )}
                  {paths.base === '' ? null : (
                    <path
                      className="dashboard-kpi__baseline"
                      d={paths.base}
                      vectorEffect="non-scaling-stroke"
                      data-testid="dashboard-kpi-baseline"
                    />
                  )}
                  <path
                    className="dashboard-kpi__line"
                    d={paths.line}
                    vectorEffect="non-scaling-stroke"
                  />
                </svg>
              )}
            </button>
            {tile.delta === null ? null : (
              // The raw delta and its basis for tests and tooling; the cell shows them formatted.
              <span
                hidden
                data-testid={`dashboard-tile-${tile.id}-delta`}
                data-basis={basis}
                data-value={rawValue(tile.delta.value)}
                data-clamped={display?.kind === 'value' && display.clamped ? 'true' : 'false'}
                data-previous={display?.kind === 'value' ? rawValue(display.previous) : 'null'}
              />
            )}
          </li>
        );
      })}
    </ul>
  );
}
