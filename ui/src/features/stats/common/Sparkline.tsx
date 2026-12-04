// SPDX-License-Identifier: Apache-2.0
//
// A small trend line under a key figure (round 4 review P3 1): the values of the range on one y
// scale from 0 (from the maximum to the bottom), no axis, the metric's colour token (docs/15 §13.1:
// the same metric has the same colour everywhere), missing buckets break the line (D-09). It is
// an image with its name; the figure above it carries the value.
import { tokenVar } from '../../../charts/metricColors';
import type { ColorToken } from '../../../styles/tokens';

import './headline.css';

const WIDTH = 120;
const HEIGHT = 24;
const PAD = 2;

/** Polyline point lists of `values` (one list per run without a gap), or [] without a value. */
export function sparkPoints(values: readonly (number | null | undefined)[]): string[] {
  let max = 0;
  let known = 0;
  for (const value of values) {
    if (typeof value === 'number' && Number.isFinite(value)) {
      max = Math.max(max, value);
      known += 1;
    }
  }
  if (known === 0) {
    return [];
  }
  const step = values.length > 1 ? WIDTH / (values.length - 1) : 0;
  const runs: string[] = [];
  let run: string[] = [];
  values.forEach((value, index) => {
    if (typeof value !== 'number' || !Number.isFinite(value)) {
      if (run.length > 0) runs.push(run.join(' '));
      run = [];
      return;
    }
    const x = values.length > 1 ? index * step : WIDTH / 2;
    const y =
      max > 0 ? HEIGHT - PAD - (Math.max(0, value) / max) * (HEIGHT - 2 * PAD) : HEIGHT - PAD;
    run.push(`${x.toFixed(1)},${y.toFixed(1)}`);
  });
  if (run.length > 0) runs.push(run.join(' '));
  return runs;
}

export interface SparklineProps {
  readonly values: readonly (number | null | undefined)[];
  readonly colorToken: ColorToken;
  /** Accessible name ("Requests/s over the selected range"). */
  readonly label: string;
  readonly 'data-testid'?: string;
}

export function Sparkline({ values, colorToken, label, 'data-testid': testId }: SparklineProps) {
  const runs = sparkPoints(values);
  if (runs.length === 0) {
    return null;
  }
  // The label is text beside a hidden drawing: screen readers read the label, and the list's
  // security check (no SVG or image that is not hidden, T-E2E-stats-28) keeps holding.
  return (
    <>
      <span className="visually-hidden">{label}</span>
      <svg
        className="stats-spark"
        viewBox={`0 0 ${String(WIDTH)} ${String(HEIGHT)}`}
        preserveAspectRatio="none"
        aria-hidden="true"
        focusable="false"
        style={{ color: tokenVar(colorToken) }}
        data-testid={testId}
        data-points={values.length}
      >
        {runs.map((points, index) =>
          points.includes(' ') ? (
            <polyline
              key={index}
              className="stats-spark__line"
              points={points}
              vectorEffect="non-scaling-stroke"
            />
          ) : (
            <circle
              key={index}
              className="stats-spark__dot"
              cx={Number(points.split(',')[0])}
              cy={Number(points.split(',')[1])}
              r={1.5}
            />
          ),
        )}
      </svg>
    </>
  );
}
