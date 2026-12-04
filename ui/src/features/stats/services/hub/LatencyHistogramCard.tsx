// SPDX-License-Identifier: Apache-2.0
//
// Latency distribution of the service hub (docs/15 §9.13 "응답시간 분포 히스토그램", ADR-0010
// C-265 (1)): a histogram computed in the browser from the XLog points of the service in the raw
// window (the last 24 h of the range at most; `GET /xlog` takes 24 h), with p50 and p95 marked and
// the link "1 s or slower: N → explore". The time axis is logarithmic (response times spread over
// orders of magnitude; equal widths put almost every request into the first two bins), and the
// p50 / p95 lines are the header's server figures when the points cover the whole range, so the
// two never disagree. Bars below the application's slow threshold use the
// normal XLog point colour, bars from it the slow colour, and the failed requests of a bar sit on
// top in the error colour (docs/15 §13.1 XLog point colours). When the server sampled the points
// the counts are estimates ("≈"). The chart has a hidden table of its bins (docs/15 §13 차트 대체 표).
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { errorInfo } from '../../../../api/errors';
import type { StatsRange } from '../../../../api/stats';
import { ErrorState } from '../../../../components/ErrorState';
import { SafeLink } from '../../../../components/SafeLink';
import { useFormat } from '../../../../i18n/format';
import type { StatsQueryResult } from '../../common/data';

import { histogramPosition, histogramTicks, type LatencyHistogram } from './hubModel';

const PLOT_WIDTH = 500;
const PLOT_HEIGHT = 150;
const BAR_GAP = 0.18;

export interface LatencyHistogramCardProps {
  readonly query: StatsQueryResult<LatencyHistogram>;
  /** The window of the points (the raw window), null when there is none. */
  readonly window: StatsRange | null;
  /** The window is shorter than the selected range (the last 24 h of it). */
  readonly clipped: boolean;
  /** The explorer with this service and ≥ 1 s over the histogram's window. */
  readonly slowHref: string;
  /**
   * The server's p50 and p95 of the service over the range (the header's figures). The marker
   * lines use them when the points cover the whole range, so the histogram and the header never
   * disagree; otherwise (a clipped window, no services row) the points' own percentiles are drawn
   * and the legend says so.
   */
  readonly serverP50?: number | null;
  readonly serverP95?: number | null;
}

/**
 * A short duration for the histogram's axis and legend without trailing zeros ("50ms", "1s",
 * "2.5s", "≥ 5s" rather than "1.00s"); a minute or more as the shared duration ("1m 30s").
 */
export function histogramDuration(
  ms: number,
  locale: string,
  long: (ms: number) => string,
): string {
  if (!Number.isFinite(ms) || ms >= 60_000) {
    return long(ms);
  }
  if (ms < 1000) {
    return `${new Intl.NumberFormat(locale, { maximumFractionDigits: ms < 10 ? 1 : 0 }).format(ms)}ms`;
  }
  return `${new Intl.NumberFormat(locale, { maximumFractionDigits: 2 }).format(ms / 1000)}s`;
}

export function LatencyHistogramCard({
  query,
  window,
  clipped,
  slowHref,
  serverP50 = null,
  serverP95 = null,
}: LatencyHistogramCardProps) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  const tick = (ms: number): string =>
    histogramDuration(ms, format.locale, (value) => format.duration(value));
  const navigate = useNavigate();
  const histogram = query.data;
  const approx = histogram?.sampled === true || histogram?.truncated === true;
  const count = (value: number): string =>
    approx
      ? t('stats:hub.histogram.approx', { value: format.number(Math.round(value)) })
      : format.number(Math.round(value));

  let body;
  if (window === null) {
    body = (
      <p className="hub-notice" data-testid="service-hub-histogram-none">
        {t('stats:rawWindow.none')}
      </p>
    );
  } else if (query.status === 'loading' || histogram === null) {
    body =
      query.status === 'error' ? (
        <ErrorState
          compact
          error={errorInfo(query.error)}
          onRetry={query.retry}
          data-testid="service-hub-histogram-error"
        />
      ) : (
        <span
          className="hub-skeleton__bar hub-skeleton__bar--plot"
          aria-hidden="true"
          data-testid="service-hub-histogram-loading"
        />
      );
  } else if (histogram.points === 0) {
    body = (
      <p className="hub-notice" data-testid="service-hub-histogram-empty">
        {t('stats:hub.histogram.empty')}
      </p>
    );
  } else {
    const slots = histogram.bins.length;
    const slotWidth = PLOT_WIDTH / slots;
    let peak = 0;
    for (const bin of histogram.bins) peak = Math.max(peak, bin.count);
    const height = (value: number): number => (peak <= 0 ? 0 : (value / peak) * (PLOT_HEIGHT - 4));
    const threshold = histogram.slowThresholdMs;
    // The header's figures when they describe the same requests, the points' own otherwise.
    const fromServer = !clipped && serverP50 !== null && serverP95 !== null;
    const p50 = fromServer ? serverP50 : histogram.p50;
    const p95 = fromServer ? serverP95 : histogram.p95;
    const ticks = histogramTicks(histogram);
    const p50At = p50 === null ? null : histogramPosition(p50, histogram);
    const p95At = p95 === null ? null : histogramPosition(p95, histogram);
    const label = t('stats:hub.histogram.label', {
      p50: p50 === null ? '—' : format.duration(p50),
      p95: p95 === null ? '—' : format.duration(p95),
      slow: count(histogram.slowCount),
    });
    body = (
      <>
        <div
          className="hub-histogram"
          data-testid="service-hub-histogram"
          data-bins={slots}
          data-min-ms={histogram.minMs}
          data-max-ms={histogram.maxMs}
          data-scale="log"
          data-percentiles={fromServer ? 'server' : 'points'}
        >
          {p50At === null || p50 === null ? null : (
            <span
              className={`hub-histogram__label${p50At > 80 ? ' hub-histogram__label--end' : ''}`}
              style={{ left: `${String(p50At)}%` }}
              data-testid="service-hub-histogram-p50"
              data-value={String(p50)}
            >
              {t('stats:hub.histogram.p50', { value: format.duration(p50) })}
            </span>
          )}
          {p95At === null || p95 === null ? null : (
            <span
              className={`hub-histogram__label hub-histogram__label--p95${p95At > 80 ? ' hub-histogram__label--end' : ''}${p50At !== null && p95At - p50At < 14 ? ' hub-histogram__label--second' : ''}`}
              style={{ left: `${String(p95At)}%` }}
              data-testid="service-hub-histogram-p95"
              data-value={String(p95)}
            >
              {t('stats:hub.histogram.p95', { value: format.duration(p95) })}
            </span>
          )}
          <svg
            className="hub-histogram__plot"
            viewBox={`0 0 ${String(PLOT_WIDTH)} ${String(PLOT_HEIGHT)}`}
            preserveAspectRatio="none"
            role="img"
            aria-label={label}
          >
            {histogram.bins.map((bin, index) => {
              const total = height(bin.count);
              const failed = Math.min(total, height(bin.errors));
              const x = index * slotWidth + (slotWidth * BAR_GAP) / 2;
              const width = slotWidth * (1 - BAR_GAP);
              const slow = threshold !== null && bin.fromMs >= threshold;
              return (
                <g
                  key={bin.fromMs}
                  data-testid="service-hub-histogram-bin"
                  data-count={bin.count}
                  data-errors={bin.errors}
                >
                  {total - failed > 0 ? (
                    <rect
                      className={`hub-histogram__bar${slow ? ' hub-histogram__bar--slow' : ''}`}
                      x={x}
                      y={PLOT_HEIGHT - total}
                      width={width}
                      height={total - failed}
                    />
                  ) : null}
                  {failed > 0 ? (
                    <rect
                      className="hub-histogram__bar hub-histogram__bar--error"
                      x={x}
                      y={PLOT_HEIGHT - failed}
                      width={width}
                      height={failed}
                    />
                  ) : null}
                </g>
              );
            })}
            <line
              className="hub-histogram__baseline"
              x1={0}
              y1={PLOT_HEIGHT - 0.5}
              x2={PLOT_WIDTH}
              y2={PLOT_HEIGHT - 0.5}
              vectorEffect="non-scaling-stroke"
            />
            {p50At === null ? null : (
              <line
                className="hub-histogram__marker"
                x1={(p50At / 100) * PLOT_WIDTH}
                y1={0}
                x2={(p50At / 100) * PLOT_WIDTH}
                y2={PLOT_HEIGHT}
                vectorEffect="non-scaling-stroke"
              />
            )}
            {p95At === null ? null : (
              <line
                className="hub-histogram__marker hub-histogram__marker--p95"
                x1={(p95At / 100) * PLOT_WIDTH}
                y1={0}
                x2={(p95At / 100) * PLOT_WIDTH}
                y2={PLOT_HEIGHT}
                vectorEffect="non-scaling-stroke"
              />
            )}
          </svg>
          <div className="hub-histogram__axis" aria-hidden="true">
            <span className="hub-histogram__tick" style={{ left: '0%' }}>
              {tick(histogram.minMs)}
            </span>
            {ticks.map((value) => (
              <span
                key={value}
                className="hub-histogram__tick hub-histogram__tick--mid"
                style={{ left: `${String(histogramPosition(value, histogram))}%` }}
              >
                {tick(value)}
              </span>
            ))}
            <span className="hub-histogram__tick hub-histogram__tick--end">
              {t('stats:hub.histogram.open', { value: tick(histogram.maxMs) })}
            </span>
          </div>
        </div>
        <ul className="hub-legend" aria-hidden="true">
          <li>
            <span className="hub-swatch hub-swatch--block hub-swatch--normal" />
            {t('stats:hub.histogram.normal')}
          </li>
          <li>
            <span className="hub-swatch hub-swatch--block hub-swatch--slow" />
            {threshold === null
              ? t('stats:hub.histogram.slow')
              : t('stats:hub.histogram.slowFrom', { value: tick(threshold) })}
          </li>
          <li>
            <span className="hub-swatch hub-swatch--block hub-swatch--error" />
            {t('stats:hub.histogram.errors')}
          </li>
          <li className="hub-legend__note" data-testid="service-hub-histogram-source">
            {fromServer
              ? t('stats:hub.histogram.percentilesServer')
              : t('stats:hub.histogram.percentilesPoints')}
          </li>
          <li className="hub-legend__note">{t('stats:hub.histogram.logAxis')}</li>
        </ul>
        <table className="visually-hidden" data-testid="service-hub-histogram-table">
          <caption>{t('stats:hub.histogram.title')}</caption>
          <thead>
            <tr>
              <th scope="col">{t('stats:hub.histogram.bin')}</th>
              <th scope="col">{t('stats:columns.countRequests')}</th>
              <th scope="col">{t('stats:columns.errors')}</th>
            </tr>
          </thead>
          <tbody>
            {histogram.bins.map((bin) => (
              <tr key={bin.fromMs}>
                <td>
                  {bin.toMs === null
                    ? t('stats:hub.histogram.open', { value: tick(bin.fromMs) })
                    : t('stats:hub.histogram.binRange', {
                        from: tick(bin.fromMs),
                        to: tick(bin.toMs),
                      })}
                </td>
                <td>{count(bin.count)}</td>
                <td>{format.number(bin.errors)}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {approx ? (
          <p className="hub-notice" data-testid="service-hub-histogram-sampled">
            {histogram.truncated
              ? t('stats:hub.histogram.truncated')
              : t('stats:hub.histogram.sampled')}
          </p>
        ) : null}
      </>
    );
  }

  return (
    <section
      className="hub-card"
      aria-labelledby="service-hub-histogram-title"
      data-testid="service-hub-distribution"
    >
      <div className="hub-card__head">
        <h2 id="service-hub-histogram-title" className="hub-card__title">
          {t('stats:hub.histogram.title')}
        </h2>
        {histogram !== null && histogram.points > 0 ? (
          <SafeLink
            href={slowHref}
            onNavigate={(path) => {
              void navigate(path);
            }}
            className="hub-card__link"
            data-testid="service-hub-slow-link"
          >
            <span
              data-value={String(Math.round(histogram.slowCount))}
              data-testid="service-hub-slow-count"
            >
              {t('stats:hub.histogram.slowLink', { value: count(histogram.slowCount) })}
            </span>
          </SafeLink>
        ) : null}
      </div>
      <p className="hub-card__subtitle">
        {clipped ? t('stats:hub.histogram.windowClipped') : t('stats:hub.histogram.window')}
      </p>
      {body}
    </section>
  );
}
