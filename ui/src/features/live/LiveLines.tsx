// SPDX-License-Identifier: Apache-2.0
//
// The four one-second live lines of the console (docs/15 §9.24, ADR-0011 C-329 (2)): TPS, average
// response time, errors and running transactions over the last 10 minutes, one line per chosen
// application (its console colour; applications 9 to 12 dashed, the palette has eight colours) or
// one total line. A second without a window is a gap (pulseModel.liveLines). The charts share one
// cursor (syncKey) and leave out their own legends: the status strip names the applications in
// the same colours, and each chart's hidden table lists the values for assistive technology.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import type { ChartSeries } from '../../charts/chartModel';
import { metricColorToken, seriesToken } from '../../charts/metricColors';
import { TimeSeriesChart } from '../../charts/TimeSeriesChart';
import { ValueText } from '../../components/ValueText';
import type { ValueUnit } from '../../utils/format';

import { lastValue, LIVE_METRICS, type LiveLines as Lines, type LiveMetric } from './pulseModel';

const UNITS = {
  tps: 'rate',
  avg: 'ms',
  errors: 'count',
  active: 'count',
} as const satisfies Record<LiveMetric, ValueUnit>;

const TITLE_KEYS = {
  tps: 'live:lines.tps',
  avg: 'live:lines.avg',
  errors: 'live:lines.errors',
  active: 'live:lines.active',
} as const satisfies Record<LiveMetric, string>;

const TOTAL_TOKENS = {
  tps: metricColorToken('tps'),
  avg: metricColorToken('avg'),
  errors: metricColorToken('errors'),
  active: metricColorToken('active'),
} as const;

/** Palette slots before the colours repeat (the later applications get dashed lines). */
const PALETTE = 8;

export interface LiveLinesProps {
  readonly lines: Lines;
  /** Application names by id (chart labels: collected text, rendered as text). */
  readonly names: ReadonlyMap<number, string>;
  /** Console colour slot of each application id. */
  readonly slots: ReadonlyMap<number, number>;
  readonly height: number;
}

export function LiveLines({ lines, names, slots, height }: LiveLinesProps) {
  const { t } = useTranslation(['common', 'live']);
  const range = useMemo(() => {
    const first = lines.ts[0] ?? 0;
    const last = lines.ts[lines.ts.length - 1] ?? first + 1;
    return { from: first, to: last };
  }, [lines.ts]);
  return (
    <div className="live-lines" data-testid="live-lines">
      {LIVE_METRICS.map((metric) => {
        const series: ChartSeries[] = lines.lines[metric].map((line) => {
          if (line.appId === null) {
            return {
              key: line.key,
              label: t('live:lines.total'),
              unit: UNITS[metric],
              values: line.values,
              colorToken: TOTAL_TOKENS[metric],
            };
          }
          const slot = slots.get(line.appId) ?? 0;
          return {
            key: line.key,
            label: names.get(line.appId) ?? String(line.appId),
            unit: UNITS[metric],
            values: line.values,
            colorToken: seriesToken(slot),
            dash: slot >= PALETTE,
          };
        });
        const total = lines.lines[metric];
        const newest =
          metric === 'avg' || total.length !== 1 ? null : lastValue(total[0]?.values ?? []);
        return (
          <section
            key={metric}
            className="live-lines__chart"
            aria-label={t(TITLE_KEYS[metric])}
            data-testid={`live-line-${metric}`}
            data-points={lines.ts.length}
          >
            <header className="live-lines__head">
              <h3 className="live-lines__title">{t(TITLE_KEYS[metric])}</h3>
              {newest === null ? null : (
                <ValueText
                  value={newest}
                  unit={UNITS[metric]}
                  className="live-lines__value"
                  data-testid={`live-line-${metric}-value`}
                />
              )}
            </header>
            <TimeSeriesChart
              title={t(TITLE_KEYS[metric])}
              ts={lines.ts}
              series={series}
              range={range}
              height={height}
              syncKey="live-console"
              partialLastBucket={false}
              legend="none"
              data-testid={`live-chart-${metric}`}
            />
          </section>
        );
      })}
    </div>
  );
}
