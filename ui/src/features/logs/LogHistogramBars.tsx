// SPDX-License-Identifier: Apache-2.0
//
// Log lines per level over time (docs/15 §9.18, ADR-0010 C-280 (7)): one stacked bar per bucket of
// the server's histogram (error, warning, info from the bottom, so the rare levels sit on the
// baseline where they are seen), heights relative to the largest bucket; empty buckets are gaps.
// Design round 5 (audit S-05): a value axis (the largest bucket and 0, 12px, "lines per 2 min"),
// time labels under the bars (24-hour clock, the day where it changes), and a click on a bar
// narrows the range to that bucket. The level toggles above the bars are the legend (colour, name,
// count). Each bar has its counts as the accessible name and as the tooltip (numbers and times,
// not collected text), so the chart is readable without the colours (docs/15 §13).
import { useTranslation } from 'react-i18next';

import type { LogHistogram } from '../../api/logs';
import { timeAxisLabels } from '../../charts/timeAxis';
import { useFormat } from '../../i18n/format';

import { formatLogTime } from './LogList';

export interface LogHistogramBarsProps {
  readonly histogram: LogHistogram | null;
  readonly from: number;
  readonly to: number;
  /** Narrows the range to one bucket (a click on its bar); absent: the bars are not clickable. */
  readonly onZoom?: (from: number, to: number) => void;
}

/** The shortest range a bar click sets (the time picker's minimum, RANGE_MIN_MS). */
const MIN_ZOOM_MS = 60_000;

/** Time labels under the bars. */
const MAX_TIME_LABELS = 6;

/** The bucket starts of the range (epoch ms) on the histogram's step. */
export function bucketStarts(from: number, to: number, stepSeconds: number): number[] {
  const step = Math.max(1, stepSeconds) * 1000;
  const first = Math.floor(from / step) * step;
  const out: number[] = [];
  for (let t = first; t < to && out.length < 500; t += step) {
    out.push(t);
  }
  return out;
}

/** Indexes of the buckets that carry a time label: evenly spaced, the first one included. */
export function labelledBuckets(count: number, max: number = MAX_TIME_LABELS): number[] {
  if (count <= 0) {
    return [];
  }
  const every = Math.max(1, Math.ceil(count / max));
  const out: number[] = [];
  for (let i = 0; i < count; i += every) {
    out.push(i);
  }
  return out;
}

/** Totals per level over the whole histogram (the counts of the level toggles). */
export function levelTotals(histogram: LogHistogram | null): {
  readonly error: number;
  readonly warn: number;
  readonly info: number;
} | null {
  if (histogram === null) {
    return null;
  }
  let error = 0;
  let warn = 0;
  let info = 0;
  for (const bucket of histogram.buckets) {
    error += bucket.error;
    warn += bucket.warn;
    info += bucket.info;
  }
  return { error, warn, info };
}

export function LogHistogramBars({ histogram, from, to, onZoom }: LogHistogramBarsProps) {
  const { t, i18n } = useTranslation(['common', 'logs']);
  const format = useFormat();
  if (histogram === null) {
    return null;
  }
  const byStart = new Map<number, { error: number; warn: number; info: number }>();
  for (const bucket of histogram.buckets) {
    byStart.set(Date.parse(bucket.ts), {
      error: bucket.error,
      warn: bucket.warn,
      info: bucket.info,
    });
  }
  const starts = bucketStarts(from, to, histogram.step_seconds);
  let max = 0;
  for (const counts of byStart.values()) {
    max = Math.max(max, counts.error + counts.warn + counts.info);
  }
  if (max === 0) {
    return (
      <p className="logs-histogram__empty" data-testid="logs-histogram-empty">
        {t('logs:histogram.empty')}
      </p>
    );
  }
  const stepMs = Math.max(1, histogram.step_seconds) * 1000;
  const labelled = labelledBuckets(starts.length);
  const labelIndex = new Set(labelled);
  const labels = timeAxisLabels(
    labelled.map((index) => starts[index] ?? Number.NaN),
    stepMs * Math.max(1, Math.ceil(starts.length / MAX_TIME_LABELS)),
    i18n.language,
  );
  let nextLabel = 0;
  return (
    <figure className="logs-histogram" data-testid="logs-histogram">
      <figcaption className="logs-histogram__caption">
        {t('logs:histogram.per', { step: format.duration(stepMs) })}
        {onZoom === undefined ? null : (
          <span className="logs-histogram__hint">{t('logs:histogram.zoomHint')}</span>
        )}
      </figcaption>
      <div className="logs-histogram__plot">
        <div className="logs-histogram__axis" aria-hidden="true">
          <span>{format.number(max)}</span>
          <span>0</span>
        </div>
        <div className="logs-histogram__bars" role="group" aria-label={t('logs:histogram.label')}>
          {starts.map((start, index) => {
            const counts = byStart.get(start) ?? { error: 0, warn: 0, info: 0 };
            const pct = (n: number): string => `${String((n / max) * 100)}%`;
            const name = t('logs:histogram.bucket', {
              time: formatLogTime(new Date(start).toISOString()),
              error: format.number(counts.error),
              warn: format.number(counts.warn),
              info: format.number(counts.info),
            });
            // One line under the bar: "00:00 12/04" where the day changes.
            const label = labelIndex.has(index)
              ? (labels[nextLabel++] ?? '').replace('\n', ' ')
              : null;
            const total = counts.error + counts.warn + counts.info;
            const zoomable = onZoom !== undefined && total > 0;
            const stack = (
              <span className="logs-histogram__stack">
                <span
                  className={`logs-histogram__part--error${counts.error > 0 ? ' logs-histogram__part--seen' : ''}`}
                  style={{ height: pct(counts.error) }}
                />
                <span
                  className={`logs-histogram__part--warn${counts.warn > 0 ? ' logs-histogram__part--seen' : ''}`}
                  style={{ height: pct(counts.warn) }}
                />
                <span className="logs-histogram__part--info" style={{ height: pct(counts.info) }} />
              </span>
            );
            return (
              <div
                key={start}
                className={`logs-histogram__bar${zoomable ? ' logs-histogram__bar--zoom' : ''}`}
                data-testid="logs-histogram-bar"
                data-start={start}
              >
                {/* Numbers and times only (no collected text) in the name and the tooltip. */}
                {zoomable ? (
                  <button
                    type="button"
                    className="logs-histogram__hit"
                    aria-label={t('logs:histogram.zoomTo', { bucket: name })}
                    title={name}
                    onClick={() => {
                      // The bucket, at least the shortest range of the time picker (1 minute).
                      onZoom(start, start + Math.max(stepMs, MIN_ZOOM_MS));
                    }}
                    data-testid="logs-histogram-zoom"
                  >
                    {stack}
                  </button>
                ) : (
                  <span className="logs-histogram__hit" role="img" aria-label={name} title={name}>
                    {stack}
                  </span>
                )}
                {label === null ? null : (
                  <span className="logs-histogram__tick" aria-hidden="true">
                    {label}
                  </span>
                )}
              </div>
            );
          })}
        </div>
      </div>
    </figure>
  );
}
