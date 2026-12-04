// SPDX-License-Identifier: Apache-2.0
//
// Log lines per level over time (docs/15 §9.18, ADR-0010 C-280 (7)): one stacked bar per bucket of
// the server's histogram (error, warning, info from the bottom), heights relative to the largest
// bucket; empty buckets are gaps. Each bar has its counts as the accessible name, so the chart is
// readable without the colours (docs/15 §13).
import { useTranslation } from 'react-i18next';

import type { LogHistogram } from '../../api/logs';

import { formatLogTime } from './LogList';

export interface LogHistogramBarsProps {
  readonly histogram: LogHistogram | null;
  readonly from: number;
  readonly to: number;
}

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

export function LogHistogramBars({ histogram, from, to }: LogHistogramBarsProps) {
  const { t } = useTranslation(['common', 'logs']);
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
  return (
    <div
      className="logs-histogram"
      role="img"
      aria-label={t('logs:histogram.label')}
      data-testid="logs-histogram"
    >
      {starts.map((start) => {
        const counts = byStart.get(start) ?? { error: 0, warn: 0, info: 0 };
        const pct = (n: number): string => `${String((n / max) * 100)}%`;
        return (
          <div
            key={start}
            className="logs-histogram__bar"
            data-testid="logs-histogram-bar"
            aria-label={t('logs:histogram.bucket', {
              time: formatLogTime(new Date(start).toISOString()),
              error: counts.error,
              warn: counts.warn,
              info: counts.info,
            })}
          >
            <span className="logs-histogram__part--error" style={{ height: pct(counts.error) }} />
            <span className="logs-histogram__part--warn" style={{ height: pct(counts.warn) }} />
            <span className="logs-histogram__part--info" style={{ height: pct(counts.info) }} />
          </div>
        );
      })}
    </div>
  );
}
