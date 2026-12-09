// SPDX-License-Identifier: Apache-2.0
//
// Database load chart (docs/21 §3.4, §8 (2) "부하(대기 묶음 누적)", ADR-0011 C-306): average active
// sessions per step as stacked columns, one colour per wait group (waitGroups.ts, the same on every
// screen), with the database's CPU count as a dashed line when known (load above it means sessions
// queue for CPU). A step without a snapshot is a hatched gap, never a zero column.
//
// It answers "is it the database, and what is it waiting for?" at a glance; pointing at a column
// shows its time and every group's value, and a click (or Enter on the focused column) picks the
// step: the activity tab opens the snapshot of that time (docs/21 §8 (5)). Keyboard: the chart is
// one tab stop, Left/Right/Home/End move between columns.
//
// Drawn as SVG scaled to its box (no canvas, no measuring): the bars in a viewBox stretched to the
// width, the axis texts as HTML around it. Colours are CSS classes on the theme tokens. Accessible
// name and a visually hidden table (at most 100 rows) give the values to screen readers.
import { useId, useMemo, useState, type KeyboardEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { axisTickLabels } from '../../../charts/axisFormat';
import { timeAxisLabels } from '../../../charts/timeAxis';
import { useFormat } from '../../../i18n/format';

import {
  niceAxis,
  stackLoad,
  summarizeLoad,
  WAIT_GROUPS,
  type StackColumn,
  type WaitGroupKey,
  type WaitLoad,
} from './waitGroups';

/** Height of the plot in px. */
const DEFAULT_HEIGHT = 160;
/** Plot coordinate height (the viewBox is 100 units high). */
const PLOT = 100;
/** Most rows of the hidden table. */
const TABLE_ROWS = 100;
const TIME_STEPS_MS = [
  60_000,
  5 * 60_000,
  10 * 60_000,
  15 * 60_000,
  30 * 60_000,
  3_600_000,
  2 * 3_600_000,
  3 * 3_600_000,
  6 * 3_600_000,
  12 * 3_600_000,
  86_400_000,
  2 * 86_400_000,
  7 * 86_400_000,
];

/** Time ticks for a range: about `count` ticks on whole local minutes, hours or days. */
export function timeTicks(
  from: number,
  to: number,
  count = 5,
): { readonly ticks: number[]; readonly increment: number } {
  const span = Math.max(1, to - from);
  const increment = TIME_STEPS_MS.find((step) => span / step <= count) ?? 30 * 86_400_000;
  const offset = -new Date(from).getTimezoneOffset() * 60_000;
  const first = Math.ceil((from + offset) / increment) * increment - offset;
  const ticks: number[] = [];
  for (let t = first; t <= to && ticks.length < 50; t += increment) {
    ticks.push(t);
  }
  return { ticks, increment };
}

export interface WaitLoadChartProps {
  /** Translated title: the accessible name and the hidden table's caption. */
  readonly title: string;
  readonly load: WaitLoad;
  /** The shown range (epoch ms). */
  readonly range: { readonly from: number; readonly to: number };
  /** The database's CPU count (a dashed line), or null when unknown. */
  readonly cpuCount?: number | null;
  /** The picked step (epoch ms), outlined. */
  readonly selectedTs?: number | null;
  /** Picks a step (click, Enter). Without it the columns only show their values. */
  readonly onSelect?: (ts: number) => void;
  readonly height?: number;
  /** Hides the legend (the list's small charts). */
  readonly legend?: boolean;
  readonly 'data-testid'?: string;
}

/** The legend name key of a group. */
export function waitGroupKey(group: WaitGroupKey) {
  return `dbm:waitGroup.${group}` as const;
}

export function WaitLoadChart({
  title,
  load,
  range,
  cpuCount = null,
  selectedTs = null,
  onSelect,
  height = DEFAULT_HEIGHT,
  legend = true,
  'data-testid': testId = 'dbm-load-chart',
}: WaitLoadChartProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const id = useId();
  const columns = useMemo(() => stackLoad(load), [load]);
  const summary = useMemo(() => summarizeLoad(load), [load]);
  const [focus, setFocus] = useState<number | null>(null);
  const maxTotal = columns.reduce((max, c) => Math.max(max, c.total ?? 0), 0);
  const axis = niceAxis(
    Math.max(maxTotal, cpuCount !== null && cpuCount <= maxTotal * 20 ? cpuCount : 0),
  );
  const ticks: number[] = [];
  for (let v = 0; v <= axis.top + 1e-9; v += axis.step) {
    ticks.push(Number(v.toFixed(6)));
  }
  const tickLabels = axisTickLabels(ticks, axis.step, 'count', format.locale);
  const n = Math.max(1, columns.length);
  const y = (value: number): number => PLOT - (value / axis.top) * PLOT;
  const span = Math.max(1, range.to - range.from);
  const xOf = (ts: number): number => ((ts - range.from) / span) * 100;
  const time = timeTicks(range.from, range.to);
  const timeLabels = timeAxisLabels(time.ticks, time.increment, format.locale);
  const cpuShown = cpuCount !== null && cpuCount > 0 && cpuCount <= axis.top;
  const hovered = focus === null ? null : (columns[focus] ?? null);
  const empty = summary.stepsWithData === 0;
  const name = (group: WaitGroupKey) => t(waitGroupKey(group));

  const move = (event: KeyboardEvent<HTMLDivElement>): void => {
    if (columns.length === 0) {
      return;
    }
    const current = focus ?? columns.length - 1;
    let next: number;
    switch (event.key) {
      case 'ArrowLeft':
        next = Math.max(0, current - 1);
        break;
      case 'ArrowRight':
        next = Math.min(columns.length - 1, current + 1);
        break;
      case 'Home':
        next = 0;
        break;
      case 'End':
        next = columns.length - 1;
        break;
      case 'Enter':
      case ' ': {
        const column = columns[current];
        if (column !== undefined && column.total !== null && onSelect !== undefined) {
          event.preventDefault();
          onSelect(column.ts);
        }
        return;
      }
      case 'Escape':
        setFocus(null);
        return;
      default:
        return;
    }
    event.preventDefault();
    setFocus(next);
  };

  const describe = (column: StackColumn): string =>
    column.total === null
      ? t('dbm:load.noSnapshot')
      : [
          `${t('dbm:load.total')} ${format.number(column.total, 2)}`,
          ...column.parts.map((p) => `${name(p.group)} ${format.number(p.value, 2)}`),
        ].join(', ');

  const focusColumn = columns[focus ?? columns.length - 1] ?? null;
  const valueText =
    focusColumn === null ? '' : `${format.time(focusColumn.ts)}: ${describe(focusColumn)}`;

  const tableRows = columns
    .filter(
      (_, i) => columns.length <= TABLE_ROWS || i % Math.ceil(columns.length / TABLE_ROWS) === 0,
    )
    .slice(0, TABLE_ROWS);

  return (
    <figure
      className="dbm-load"
      data-testid={testId}
      data-steps={columns.length}
      data-empty={empty ? 'true' : undefined}
    >
      <div className="dbm-load__frame">
        <div className="dbm-load__y" aria-hidden="true">
          {ticks
            .map((tick, i) => (
              <span
                key={tick}
                className="dbm-load__y-label"
                style={{ bottom: `${String((tick / axis.top) * 100)}%` }}
              >
                {tickLabels[i] ?? ''}
              </span>
            ))
            .reverse()}
        </div>
        {/* The focused plot is a slider over the steps: arrows move, Enter opens the snapshot. */}
        <div
          className="dbm-load__plot"
          role="slider"
          aria-orientation="horizontal"
          aria-valuemin={0}
          aria-valuemax={Math.max(0, columns.length - 1)}
          aria-valuenow={focus ?? Math.max(0, columns.length - 1)}
          aria-valuetext={valueText}
          aria-label={
            empty
              ? `${title}: ${t('dbm:load.empty')}`
              : `${title}: ${t('dbm:load.summary', {
                  average: format.number(summary.averageTotal ?? 0, 2),
                  peak: format.number(summary.peak?.total ?? 0, 2),
                })}`
          }
          tabIndex={0}
          onKeyDown={move}
          onBlur={() => {
            setFocus(null);
          }}
          onMouseLeave={() => {
            setFocus(null);
          }}
          data-testid={`${testId}-plot`}
        >
          <svg
            className="dbm-load__svg"
            viewBox={`0 0 ${String(n)} ${String(PLOT)}`}
            preserveAspectRatio="none"
            height={height}
            aria-hidden="true"
            focusable="false"
          >
            {ticks.map((tick) => (
              <line
                key={tick}
                className="dbm-load__grid"
                x1={0}
                x2={n}
                y1={y(tick)}
                y2={y(tick)}
                vectorEffect="non-scaling-stroke"
              />
            ))}
            {columns.map((column, i) =>
              column.total === null ? (
                <rect
                  key={column.ts}
                  className="dbm-load__gap"
                  x={i}
                  width={1}
                  y={0}
                  height={PLOT}
                  data-gap="true"
                />
              ) : (
                <g key={column.ts} data-ts={column.ts} data-total={column.total}>
                  {column.parts.map((part) => (
                    <rect
                      key={part.group}
                      className={`dbm-wait dbm-wait--${part.group}`}
                      x={i + 0.1}
                      width={0.8}
                      y={y(part.y1)}
                      height={Math.max(0, y(part.y0) - y(part.y1))}
                      data-group={part.group}
                    />
                  ))}
                </g>
              ),
            )}
            {cpuShown && (
              <line
                className="dbm-load__cpu"
                x1={0}
                x2={n}
                y1={y(cpuCount)}
                y2={y(cpuCount)}
                vectorEffect="non-scaling-stroke"
                data-testid={`${testId}-cpu`}
              />
            )}
            {columns.map((column, i) => (
              <rect
                key={`hit-${String(column.ts)}`}
                className={
                  selectedTs === column.ts
                    ? 'dbm-load__hit dbm-load__hit--selected'
                    : focus === i
                      ? 'dbm-load__hit dbm-load__hit--focus'
                      : 'dbm-load__hit'
                }
                x={i}
                width={1}
                y={0}
                height={PLOT}
                vectorEffect="non-scaling-stroke"
                onMouseEnter={() => {
                  setFocus(i);
                }}
                onClick={() => {
                  if (onSelect !== undefined && column.total !== null) {
                    onSelect(column.ts);
                  }
                }}
                data-testid={`${testId}-column`}
                data-ts={column.ts}
              />
            ))}
          </svg>
          {hovered !== null && (
            <div
              className="dbm-load__tip"
              style={{ left: `${String((((focus ?? 0) + 0.5) / n) * 100)}%` }}
              role="status"
              data-testid={`${testId}-tip`}
            >
              <div className="dbm-load__tip-time">{format.dateTime(hovered.ts)}</div>
              {hovered.total === null ? (
                <div>{t('dbm:load.noSnapshot')}</div>
              ) : (
                <>
                  <div className="dbm-load__tip-total">
                    {t('dbm:load.total')} <strong>{format.number(hovered.total, 2)}</strong>
                  </div>
                  {[...hovered.parts].reverse().map((part) => (
                    <div key={part.group} className="dbm-load__tip-row">
                      <span
                        className={`dbm-swatch dbm-wait-bg--${part.group}`}
                        aria-hidden="true"
                      />
                      <span>{name(part.group)}</span>
                      <span className="dbm-num">{format.number(part.value, 2)}</span>
                    </div>
                  ))}
                  {onSelect !== undefined && (
                    <div className="dbm-load__tip-hint">{t('dbm:load.pickHint')}</div>
                  )}
                </>
              )}
            </div>
          )}
          {empty && (
            <div className="dbm-load__empty" data-testid={`${testId}-empty`}>
              {t('dbm:load.empty')}
            </div>
          )}
        </div>
        <div className="dbm-load__x" aria-hidden="true">
          {time.ticks.map((tick, i) => (
            <span
              key={tick}
              className="dbm-load__x-label"
              style={{ left: `${String(xOf(tick))}%` }}
            >
              {timeLabels[i] ?? ''}
            </span>
          ))}
        </div>
      </div>
      {legend && (
        <figcaption className="dbm-load__legend" data-testid={`${testId}-legend`}>
          <span className="dbm-load__unit">{t('dbm:load.unit')}</span>
          {WAIT_GROUPS.map((group) => (
            <span key={group} className="dbm-legend-item" data-group={group}>
              <span className={`dbm-swatch dbm-wait-bg--${group}`} aria-hidden="true" />
              <span>{name(group)}</span>
              <span className="dbm-num dbm-muted">{format.number(summary.average[group], 2)}</span>
            </span>
          ))}
          {cpuCount !== null && cpuCount > 0 && (
            <span className="dbm-legend-item" data-testid={`${testId}-cpu-legend`}>
              <span className="dbm-swatch dbm-swatch--dash" aria-hidden="true" />
              <span>{t('dbm:load.cpuCount', { count: cpuCount })}</span>
            </span>
          )}
        </figcaption>
      )}
      <table className="visually-hidden" id={`${id}-table`}>
        <caption>{title}</caption>
        <thead>
          <tr>
            <th scope="col">{t('dbm:load.time')}</th>
            <th scope="col">{t('dbm:load.total')}</th>
            {WAIT_GROUPS.map((group) => (
              <th key={group} scope="col">
                {name(group)}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {tableRows.map((column) => (
            <tr key={column.ts}>
              <th scope="row">{format.dateTime(column.ts)}</th>
              <td>{column.total === null ? '—' : format.number(column.total, 2)}</td>
              {WAIT_GROUPS.map((group) => {
                const part = column.parts.find((p) => p.group === group);
                return (
                  <td key={group}>
                    {column.total === null ? '—' : format.number(part?.value ?? 0, 2)}
                  </td>
                );
              })}
            </tr>
          ))}
        </tbody>
      </table>
      <span className="visually-hidden" aria-live="polite">
        {hovered === null ? '' : `${format.dateTime(hovered.ts)}: ${describe(hovered)}`}
      </span>
    </figure>
  );
}
