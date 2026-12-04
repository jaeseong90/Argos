// SPDX-License-Identifier: Apache-2.0
//
// One-hour sparkline of an overview row (05 §2.10 "1시간 스파크라인(TPS·p95·에러율)"): an inline
// SVG polyline of the 60 per-minute values of `GET /overview`. Numbers only (no collected text, no
// chart library: the overview chunk stays small, docs/15 §14). Minutes without a value (null)
// break the line instead of drawing a fake 0 (T-UI-007); the accessible name gives the lowest,
// highest and latest value.
import { useTranslation } from 'react-i18next';

import { useFormattedValue } from '../../components/ValueText';
import type { ValueUnit } from '../../utils/format';

import { finite } from './model';

export const SPARK_WIDTH = 36;
export const SPARK_HEIGHT = 14;
/** Inset so the stroke is not clipped at the top and bottom edges. */
const PAD = 1.5;

/** The polyline segments of the values (runs of non-null values), in SVG coordinates. */
export function sparkSegments(
  values: readonly (number | null)[],
  width = SPARK_WIDTH,
  height = SPARK_HEIGHT,
): string[] {
  const numbers = values.map(finite);
  const present = numbers.filter((v): v is number => v !== null);
  if (present.length === 0) {
    return [];
  }
  const min = Math.min(...present);
  const max = Math.max(...present);
  const span = max - min;
  const stepX = numbers.length > 1 ? width / (numbers.length - 1) : 0;
  const y = (v: number): number =>
    // A flat series sits in the middle.
    span === 0 ? height / 2 : PAD + (1 - (v - min) / span) * (height - 2 * PAD);
  const segments: string[] = [];
  let current: string[] = [];
  numbers.forEach((v, i) => {
    if (v === null) {
      if (current.length > 0) {
        segments.push(current.join(' '));
      }
      current = [];
      return;
    }
    current.push(`${(i * stepX).toFixed(1)},${y(v).toFixed(1)}`);
  });
  if (current.length > 0) {
    segments.push(current.join(' '));
  }
  return segments;
}

export interface SparklineProps {
  readonly values: readonly (number | null)[];
  readonly unit: ValueUnit;
  /** Translated name of the series ("TPS, last hour"). */
  readonly label: string;
  /**
   * 'inline' (default): the fixed 36×14 table sparkline. 'fill': the width of its box (the tile
   * trends, docs/15 §9.13), drawn in a 200-unit wide view box stretched to the box; 'area' adds a
   * faint fill under the line.
   */
  readonly variant?: 'inline' | 'fill' | 'area';
  /** Height of a 'fill' or 'area' sparkline in CSS px (default 14). */
  readonly height?: number;
  /** Width of an 'inline' sparkline in CSS px (default 36). */
  readonly width?: number;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** View box width of the stretched variants (only the ratio to the height matters). */
const FILL_WIDTH = 200;

/** A closed polygon under one polyline segment (the 'area' variant). */
function areaPoints(segment: string, height: number): string {
  const points = segment.split(' ');
  const first = points[0]?.split(',')[0] ?? '0';
  const last = points.at(-1)?.split(',')[0] ?? '0';
  return `${first},${String(height)} ${segment} ${last},${String(height)}`;
}

export function Sparkline({
  values,
  unit,
  label,
  variant = 'inline',
  height: fillHeight = SPARK_HEIGHT,
  width: inlineWidth = SPARK_WIDTH,
  className,
  'data-testid': testId,
}: SparklineProps) {
  const { t } = useTranslation(['common', 'overview']);
  const present = values.map(finite).filter((v): v is number => v !== null);
  const min = present.length === 0 ? null : Math.min(...present);
  const max = present.length === 0 ? null : Math.max(...present);
  const last =
    [...values]
      .reverse()
      .map(finite)
      .find((v) => v !== null) ?? null;
  const minText = useFormattedValue(min, unit).text;
  const maxText = useFormattedValue(max, unit).text;
  const lastText = useFormattedValue(last, unit).text;
  const name =
    present.length === 0
      ? t('overview:spark.empty', { label })
      : t('overview:spark.summary', { label, min: minText, max: maxText, last: lastText });
  const stretched = variant !== 'inline';
  const width = stretched ? FILL_WIDTH : inlineWidth;
  const height = stretched ? fillHeight : SPARK_HEIGHT;
  const segments = sparkSegments(values, width, height);
  const classes = `overview-spark${stretched ? ' overview-spark--fill' : ''}${className === undefined ? '' : ` ${className}`}`;
  return (
    <svg
      className={classes}
      width={stretched ? undefined : inlineWidth}
      height={height}
      viewBox={`0 0 ${String(width)} ${String(height)}`}
      preserveAspectRatio={stretched ? 'none' : undefined}
      role="img"
      aria-label={name}
      data-points={present.length}
      data-last={last === null ? 'null' : String(last)}
      data-testid={testId}
    >
      <title>{name}</title>
      {variant === 'area'
        ? segments
            .filter((points) => points.includes(' '))
            .map((points, index) => (
              <polygon
                key={`area-${String(index)}`}
                className="overview-spark__area"
                points={areaPoints(points, height)}
              />
            ))
        : null}
      {segments.map((points, index) =>
        points.includes(' ') ? (
          <polyline
            key={index}
            className="overview-spark__line"
            points={points}
            vectorEffect={stretched ? 'non-scaling-stroke' : undefined}
          />
        ) : (
          // A lone minute between gaps: a dot, so it is not invisible.
          <circle
            key={index}
            className="overview-spark__dot"
            cx={Number(points.split(',')[0])}
            cy={Number(points.split(',')[1])}
            r={1.2}
          />
        ),
      )}
    </svg>
  );
}
