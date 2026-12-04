// SPDX-License-Identifier: Apache-2.0
//
// The four key signal cards of the service hub (docs/15 §9.13 "핵심 신호 4카드"): requests, error
// rate, response time (p50/p95/p99) and Apdex (its rating and where it sits on the 0..1 scale; the
// time composition reads in the headline and in "Where the time went", round 3 review P2). Each
// value comes with its change against the previous range of the same length (the server's
// compare_prev) and a small trend of the range with the deploys as dashed lines (primary colour,
// docs/15 §13.1). The series colours are fixed per metric (requests series-1, p95 series-5, error
// rate status-down). The requests trend is per second like its figure ("75.7/s"), and the response
// time trend draws p95 only: p99 spikes flattened it (round 4 review; p99 is in the trend chart
// below, off by default). There is no p50 or Apdex series. Missing values are '—', never 0.
import { useTranslation } from 'react-i18next';

import type { ServiceStats, StatsRange, StatsSeries } from '../../../../api/stats';
import type { ChartMarker } from '../../../../charts/chartModel';
import { KpiValue } from '../../../../components/KpiValue';
import { SafeText } from '../../../../components/SafeText';
import { ValueText } from '../../../../components/ValueText';
import { useFormat } from '../../../../i18n/format';
import { StatsDelta } from '../../common/cells';
import { finite, rawValue } from '../../common/model';

import { apdexTone, deployMarkers, errorRateTone, perSecond } from './hubModel';

/** The usual Apdex ratings: excellent ≥ 0.94, good ≥ 0.85, fair ≥ 0.70, poor ≥ 0.50. */
export function apdexRating(
  apdex: number,
): 'excellent' | 'good' | 'fair' | 'poor' | 'unacceptable' {
  if (apdex >= 0.94) return 'excellent';
  if (apdex >= 0.85) return 'good';
  if (apdex >= 0.7) return 'fair';
  if (apdex >= 0.5) return 'poor';
  return 'unacceptable';
}

const SPARK_WIDTH = 240;
const SPARK_HEIGHT = 64;
const SPARK_PAD = 3;

export interface SparkLine {
  readonly key: string;
  readonly values: readonly (number | null)[];
  /** Colour class of the metric (hub-color--requests, --p95, --p99, --errors). */
  readonly colorClass: string;
}

/** Polyline segments of one line on a shared y scale; nulls break the line (D-09). */
export function sparkSegments(
  times: readonly number[],
  values: readonly (number | null)[],
  range: StatsRange,
  max: number,
): string[] {
  const span = range.to - range.from;
  if (span <= 0 || max <= 0) {
    return [];
  }
  const segments: string[] = [];
  let current: string[] = [];
  values.forEach((raw, index) => {
    const value = finite(raw);
    const ts = times[index];
    if (value === null || ts === undefined || !Number.isFinite(ts)) {
      if (current.length > 0) segments.push(current.join(' '));
      current = [];
      return;
    }
    const x = ((ts - range.from) / span) * SPARK_WIDTH;
    const y =
      SPARK_HEIGHT - SPARK_PAD - (Math.max(0, value) / max) * (SPARK_HEIGHT - 2 * SPARK_PAD);
    current.push(`${x.toFixed(1)},${y.toFixed(1)}`);
  });
  if (current.length > 0) segments.push(current.join(' '));
  return segments;
}

interface SignalSparkProps {
  readonly times: readonly number[];
  readonly lines: readonly SparkLine[];
  readonly range: StatsRange;
  readonly deploys: readonly number[];
  readonly label: string;
  readonly 'data-testid': string;
}

/** A small trend of the range: lines on one y scale from 0, deploys as dashed lines. */
function SignalSpark({
  times,
  lines,
  range,
  deploys,
  label,
  'data-testid': testId,
}: SignalSparkProps) {
  let max = 0;
  for (const line of lines) {
    for (const value of line.values) {
      const number = finite(value);
      if (number !== null) max = Math.max(max, number);
    }
  }
  const span = range.to - range.from;
  return (
    <svg
      className="hub-spark"
      viewBox={`0 0 ${String(SPARK_WIDTH)} ${String(SPARK_HEIGHT)}`}
      preserveAspectRatio="none"
      role="img"
      aria-label={label}
      data-testid={testId}
      data-deploys={deploys.length}
    >
      <line
        className="hub-spark__axis"
        x1={0}
        y1={SPARK_HEIGHT - 0.5}
        x2={SPARK_WIDTH}
        y2={SPARK_HEIGHT - 0.5}
        vectorEffect="non-scaling-stroke"
      />
      {span <= 0
        ? null
        : deploys.map((ts) => {
            const x = ((ts - range.from) / span) * SPARK_WIDTH;
            return (
              <line
                key={ts}
                className="hub-spark__deploy"
                x1={x}
                y1={0}
                x2={x}
                y2={SPARK_HEIGHT}
                vectorEffect="non-scaling-stroke"
                data-testid="service-hub-spark-deploy"
              />
            );
          })}
      {lines.flatMap((line) =>
        sparkSegments(times, line.values, range, max).map((points, index) =>
          points.includes(' ') ? (
            <polyline
              key={`${line.key}-${String(index)}`}
              className={`hub-spark__line ${line.colorClass}`}
              points={points}
              vectorEffect="non-scaling-stroke"
            />
          ) : (
            <circle
              key={`${line.key}-${String(index)}`}
              className={`hub-spark__dot ${line.colorClass}`}
              cx={Number(points.split(',')[0])}
              cy={Number(points.split(',')[1])}
              r={1.5}
            />
          ),
        ),
      )}
    </svg>
  );
}

interface LegendItem {
  readonly label: string;
  readonly colorClass: string;
}

function Legend({ items }: { readonly items: readonly LegendItem[] }) {
  return (
    <span className="hub-signal__legend" aria-hidden="true">
      {items.map((item) => (
        <span key={item.label}>
          <span className={`hub-swatch ${item.colorClass}`} />
          {item.label}
        </span>
      ))}
    </span>
  );
}

export interface SignalCardsProps {
  readonly series: StatsSeries;
  readonly range: StatsRange;
  /** The service's row of the services list (null: not known). */
  readonly row: ServiceStats | null;
  readonly markers: readonly ChartMarker[];
  /** Total calls and failed calls of the series. */
  readonly count: number;
  readonly errors: number | null;
  readonly requestRate: number | null;
  readonly errorRate: number | null;
}

export function SignalCards({
  series,
  range,
  row,
  markers,
  count,
  errors,
  requestRate,
  errorRate,
}: SignalCardsProps) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  const times = series.ts.map((iso) => Date.parse(iso));
  const deploys = deployMarkers(markers);
  const deployTimes = deploys.map((marker) => marker.ts);
  const latest = deploys.at(-1);
  const foot =
    latest === undefined ? null : (
      <>
        {t('stats:hub.signals.deployLine', {
          count: deploys.length,
          time: format.time(latest.ts),
        })}{' '}
        {latest.version === null || latest.version === undefined ? null : (
          <SafeText value={latest.version} mono />
        )}
      </>
    );
  const tone = errorRateTone(errorRate);
  const p95 = finite(row?.p95_ms);
  const apdex = finite(row?.apdex);
  const apdexToneValue = apdexTone(apdex);
  return (
    <section
      className="hub-signals"
      aria-label={t('stats:hub.signals.label')}
      data-testid="service-hub-signals"
    >
      <article className="hub-card hub-signal" data-testid="service-hub-signal-requests">
        <div className="hub-card__head">
          <h2 className="hub-signal__title">{t('stats:hub.signals.requests')}</h2>
          <Legend
            items={[
              { label: t('stats:hub.signals.requestsLegend'), colorClass: 'hub-color--requests' },
            ]}
          />
        </div>
        <div
          className="hub-signal__value"
          data-testid="service-hub-rate"
          data-value={rawValue(requestRate)}
        >
          <KpiValue value={requestRate} unit="rate" />
        </div>
        <div className="hub-signal__sub">
          <span data-testid="service-hub-count" data-value={String(count)}>
            {t('stats:hub.signals.requestsTotal', { value: format.number(count) })}
          </span>
          {row === null ? null : (
            <StatsDelta
              field="count"
              value={row.delta?.count}
              current={row.count}
              unit="count"
              mode="relative"
              goodWhen="neutral"
            />
          )}
        </div>
        <SignalSpark
          times={times}
          lines={[
            {
              key: 'rate',
              values: perSecond(times, series.count),
              colorClass: 'hub-color--requests',
            },
          ]}
          range={range}
          deploys={deployTimes}
          label={t('stats:hub.signals.sparkLabel', { name: t('stats:hub.signals.requests') })}
          data-testid="service-hub-spark-requests"
        />
        <div className="hub-signal__foot">{foot}</div>
      </article>

      <article className="hub-card hub-signal" data-testid="service-hub-signal-errors">
        <div className="hub-card__head">
          <h2 className="hub-signal__title">{t('stats:hub.signals.errorRate')}</h2>
          <Legend
            items={[{ label: t('stats:hub.signals.errorRate'), colorClass: 'hub-color--errors' }]}
          />
        </div>
        <div
          className={`hub-signal__value${tone === 'neutral' ? '' : ` hub-signal__value--${tone}`}`}
          data-testid="service-hub-error-rate"
          data-value={rawValue(errorRate)}
        >
          <KpiValue value={errorRate} unit="ratio" />
        </div>
        <div className="hub-signal__sub">
          <span>
            {errors === null
              ? t('stats:hub.signals.errorsUnknown')
              : t('stats:hub.signals.errorsTotal', { value: format.number(errors) })}
          </span>
          {row === null ? null : (
            <StatsDelta
              field="error_rate"
              value={row.delta?.error_rate}
              current={row.error_rate}
              unit="ratio"
              mode="points"
              goodWhen="down"
            />
          )}
        </div>
        <SignalSpark
          times={times}
          lines={[
            { key: 'error_rate', values: series.error_rate ?? [], colorClass: 'hub-color--errors' },
          ]}
          range={range}
          deploys={deployTimes}
          label={t('stats:hub.signals.sparkLabel', { name: t('stats:hub.signals.errorRate') })}
          data-testid="service-hub-spark-errors"
        />
        <div className="hub-signal__foot">{foot}</div>
      </article>

      <article className="hub-card hub-signal" data-testid="service-hub-signal-latency">
        <div className="hub-card__head">
          <h2 className="hub-signal__title">{t('stats:hub.signals.latency')}</h2>
          <Legend items={[{ label: t('stats:columns.p95_ms'), colorClass: 'hub-color--p95' }]} />
        </div>
        <div className="hub-signal__value" data-testid="service-hub-p95" data-value={rawValue(p95)}>
          <span className="hub-signal__prefix">{t('stats:hub.signals.p95Prefix')}</span>{' '}
          <KpiValue value={p95} unit="ms" />
        </div>
        <div className="hub-signal__sub">
          <span data-testid="service-hub-p50" data-value={rawValue(row?.p50_ms)}>
            {t('stats:columns.p50_ms')} <ValueText value={row?.p50_ms} unit="ms" />
          </span>
          <span data-testid="service-hub-p99" data-value={rawValue(row?.p99_ms)}>
            {t('stats:columns.p99_ms')} <ValueText value={row?.p99_ms} unit="ms" />
          </span>
          {row === null ? null : (
            <StatsDelta
              field="p95_ms"
              value={row.delta?.p95_ms}
              current={row.p95_ms}
              unit="ms"
              mode="relative"
              goodWhen="down"
            />
          )}
        </div>
        <SignalSpark
          times={times}
          lines={[{ key: 'p95_ms', values: series.p95_ms ?? [], colorClass: 'hub-color--p95' }]}
          range={range}
          deploys={deployTimes}
          label={t('stats:hub.signals.sparkLabel', { name: t('stats:hub.signals.latency') })}
          data-testid="service-hub-spark-latency"
        />
        <div className="hub-signal__foot">{foot}</div>
      </article>

      {/* Apdex instead of a fourth view of the time composition (round 3 review P2: the
          composition already reads in the headline and in "Where the time went"). */}
      <article className="hub-card hub-signal" data-testid="service-hub-signal-apdex">
        <div className="hub-card__head">
          <h2 className="hub-signal__title">{t('stats:hub.signals.apdex')}</h2>
        </div>
        <div
          className={`hub-signal__value${apdexToneValue === 'neutral' ? '' : ` hub-signal__value--${apdexToneValue}`}`}
          data-testid="service-hub-apdex"
          data-value={rawValue(apdex)}
        >
          <KpiValue {...(apdex === null ? { value: null } : { text: format.number(apdex, 2) })} />
        </div>
        <div className="hub-signal__sub">
          <span data-testid="service-hub-apdex-rating">
            {apdex === null
              ? t('stats:hub.signals.apdexNone')
              : t(`stats:hub.signals.apdexRating.${apdexRating(apdex)}`)}
          </span>
        </div>
        <div className="hub-apdex" aria-hidden="true">
          <span className="hub-apdex__zone hub-apdex__zone--poor" />
          <span className="hub-apdex__zone hub-apdex__zone--fair" />
          <span className="hub-apdex__zone hub-apdex__zone--good" />
          {apdex === null ? null : (
            <span
              className="hub-apdex__mark"
              style={{ left: `${String(Math.min(100, Math.max(0, apdex * 100)))}%` }}
            />
          )}
        </div>
        <div className="hub-signal__foot">{t('stats:hub.signals.apdexFoot')}</div>
      </article>
    </section>
  );
}
