// SPDX-License-Identifier: Apache-2.0
//
// A small bar chart of one trend series of a report (docs/15 §9.17): one bar per local hour (daily)
// or local day (weekly), labelled in the report's time zone, so the hours read as the report's
// days whatever the browser's zone. An SVG of plain rectangles (no script, no inline style
// attribute; prints crisply on paper), colours from the metric tokens of docs/15 §13.1 by class.
// The values are also in a visually hidden table (docs/15 §13 "차트 대체 표"); empty buckets
// (no requests: no rate, no mean) draw no bar.
// Design round 5 (audit S-08): a value axis at the left (the top of the scale in the series' unit
// and 0, 12px) with a faint line at the top, and hour labels with their unit ("14:00").
import { useTranslation } from 'react-i18next';

import { ValueText } from '../../components/ValueText';
import { formatValue, type ValueUnit } from '../../utils/format';

import { seriesMax } from './model';

export interface TrendBarsProps {
  readonly title: string;
  readonly labels: readonly string[];
  readonly values: readonly (number | null)[];
  readonly unit: ValueUnit;
  /** Colour role: request counts, errors and error rates, response times. */
  readonly tone: 'count' | 'error' | 'time';
  readonly 'data-testid'?: string;
}

const BAR = 10;
const GAP = 4;
const HEIGHT = 96;

/** Which labels to show under the bars: every one up to 12 bars, else every third. */
export function labelEvery(count: number): number {
  return count <= 12 ? 1 : 3;
}

export function TrendBars({
  title,
  labels,
  values,
  unit,
  tone,
  'data-testid': testId,
}: TrendBarsProps) {
  const { i18n } = useTranslation();
  const locale = i18n.resolvedLanguage ?? 'en';
  const max = seriesMax(values);
  const width = Math.max(1, values.length * (BAR + GAP) - GAP);
  const every = labelEvery(labels.length);
  return (
    <figure className="report-trend" data-testid={testId}>
      <figcaption className="report-trend__title">
        <span>{title}</span>
      </figcaption>
      <div className="report-trend__body">
        <div className="report-trend__scale" aria-hidden="true">
          <span className="report-trend__max">
            {max > 0 ? formatValue(max, unit, locale) : '0'}
          </span>
          <span>0</span>
        </div>
        <svg
          className="report-trend__plot"
          viewBox={`0 0 ${String(width)} ${String(HEIGHT)}`}
          preserveAspectRatio="none"
          role="img"
          aria-label={title}
        >
          <line className="report-trend__grid" x1={0} x2={width} y1={1} y2={1} />
          <line className="report-trend__axis" x1={0} x2={width} y1={HEIGHT} y2={HEIGHT} />
          {values.map((v, i) => {
            if (v === null || v <= 0 || max <= 0) {
              return null;
            }
            const h = Math.max(1, (v / max) * (HEIGHT - 2));
            return (
              <rect
                // Buckets keep their position: the index is the key.
                key={i}
                className={`report-trend__bar report-trend__bar--${tone}`}
                x={i * (BAR + GAP)}
                y={HEIGHT - h}
                width={BAR}
                height={h}
              />
            );
          })}
        </svg>
        <span />
        <div className="report-trend__labels" aria-hidden="true">
          {labels.map((label, i) => (
            <span key={label + String(i)} className="report-trend__label">
              {i % every === 0 ? label : ''}
            </span>
          ))}
        </div>
      </div>
      <table className="report-sr-only">
        <caption>{title}</caption>
        <tbody>
          {labels.map((label, i) => (
            <tr key={label + String(i)}>
              <th scope="row">{label}</th>
              <td>
                <ValueText value={values[i] ?? null} unit={unit} />
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </figure>
  );
}
