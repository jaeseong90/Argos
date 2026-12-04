// SPDX-License-Identifier: Apache-2.0
//
// The headline of the Services, SQL and External calls lists (ADR-0010 C-271, round 3 review
// P3 1): key-figure tiles a manager reads first (requests / executions / calls with the change
// against the previous range and the rate per second, the error rate with its change in points and
// the error count, the average time, the total time), computed from the rows the list received
// (headlineModel.ts), then a muted subtitle with what the tiles cannot say: the basis of the
// changes, the row that took most of the time and the biggest p95 rise. A part whose figures are
// not available is left out; the names are collected text (SafeText).
//
// With the application's trend (`trend`, the services list: the same request as the trend strip,
// round 4 review P3 1), the tiles get sparklines of the range (requests per second, error rate,
// average), the Average tile its change against the previous range and a p95 tile is added with
// its own change: both changes come from the server's comparison of the whole application (the
// rows carry no previous average).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { Dashboard } from '../../../api/dashboard';
import type { StatsRange } from '../../../api/stats';
import type { Untrusted } from '../../../api/untrusted';
import { metricColorToken } from '../../../charts/metricColors';
import { DeltaValue } from '../../../components/DeltaValue';
import { SafeText } from '../../../components/SafeText';
import {
  formatDuration,
  formatNumber,
  formatPercent,
  formatSignedPercent,
  formatSignedPoints,
  formatValue,
  roundPointsChange,
} from '../../../utils/format';

import { fillSlots, HeadlineChange, StatsHeadline, type HeadlinePart } from './Headline';
import { errorRateRose, rangeSpan, summarizeList, type HeadlineRow } from './headlineModel';
import { KeyFigures, type KeyFigure } from './KeyFigures';
import { Sparkline } from './Sparkline';

export type ListHeadlineKind = 'services' | 'sql' | 'external';

export interface ListHeadlineProps<Row extends HeadlineRow> {
  readonly kind: ListHeadlineKind;
  readonly rows: readonly Row[];
  readonly range: StatsRange;
  /** The collected name of a row (service, normalized SQL, host). */
  readonly name: (row: Row) => Untrusted | string | null;
  /**
   * The application's dashboard of the same range and kind (services list only: its requests are
   * the list's): sparklines, the Average change and a p95 tile with its change.
   */
  readonly trend?: Dashboard | null;
}

/** A relative change of the whole application against the previous range, or null. */
function trendChange(
  trend: Dashboard | null | undefined,
  field: 'avg_ms' | 'p95_ms',
): number | null {
  const delta = trend?.tiles.delta;
  if (delta === undefined || delta.basis !== 'prev') {
    return null;
  }
  const value = delta[field];
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

function Figure({ children }: { readonly children: ReactNode }) {
  return <strong>{children}</strong>;
}

export function ListHeadline<Row extends HeadlineRow>({
  kind,
  rows,
  range,
  name,
  trend,
}: ListHeadlineProps<Row>) {
  const { t, i18n } = useTranslation(['common', 'stats']);
  const locale = i18n.resolvedLanguage ?? 'en';
  if (rows.length === 0) {
    return null;
  }
  const summary = summarizeList(rows);
  const span = rangeSpan(range.to - range.from);
  const spanText = t(`stats:headline.span.${span.unit}`, { count: span.count });
  const seconds = Math.max(1, (range.to - range.from) / 1000);
  const sample = { current: summary.count, previous: summary.previousCount };
  const nameNode = (row: Row | undefined): ReactNode => (
    <span className="stats-headline__name">
      <SafeText value={row === undefined ? null : name(row)} mono maxLines={1} />
    </span>
  );

  const errorChange = summary.errorRateChange;
  const series = trend?.series;
  const spark = (
    values: readonly (number | null)[] | undefined,
    metric: 'tps' | 'error_rate' | 'avg' | 'p95',
    figure: string,
  ) =>
    values === undefined ? undefined : (
      <Sparkline
        values={values}
        colorToken={metricColorToken(metric)}
        label={t('stats:headline.sparkLabel', { name: figure })}
        data-testid={`key-figure-spark-${metric}`}
      />
    );
  const avgChange = trendChange(trend, 'avg_ms');
  const p95Change = trendChange(trend, 'p95_ms');
  const countLabel = t(`stats:headline.tile.count.${kind}`);
  const errorLabel = t('stats:headline.tile.errorRate');
  const avgLabel = t('stats:headline.tile.avg');
  const p95Label = t('stats:headline.tile.p95');
  const figures: KeyFigure[] = [
    {
      key: 'count',
      label: countLabel,
      spark: spark(series?.tps, 'tps', countLabel),
      value: summary.count,
      unit: 'count',
      change:
        summary.countChange === null ? undefined : (
          <DeltaValue
            value={summary.countChange}
            goodWhen="neutral"
            sample={sample}
            data-testid="key-figure-count-change"
          />
        ),
      note: t('stats:headline.tile.perSecond', {
        rate: formatValue(summary.count / seconds, 'rate', locale),
      }),
    },
    {
      key: 'error_rate',
      label: errorLabel,
      spark: spark(series?.error_rate, 'error_rate', errorLabel),
      value: summary.errorRate,
      unit: 'ratio',
      // The figure stays neutral; only a rise that shows (≥ 0.1pp after rounding) colours it, the
      // change itself carries the direction (round 4 review P1).
      tone: errorRateRose(errorChange) ? 'bad' : 'default',
      change:
        errorChange === null ? undefined : (
          <DeltaValue
            value={roundPointsChange(errorChange)}
            goodWhen="down"
            mode="absolute"
            unit="ratio"
            text={t('stats:delta.points', { value: formatSignedPoints(errorChange, locale) })}
            sample={sample}
            data-testid="key-figure-error-rate-change"
          />
        ),
      note: t('stats:headline.tile.errors', {
        count: summary.errors,
        value: formatNumber(summary.errors, locale),
      }),
    },
    {
      key: 'avg_ms',
      label: avgLabel,
      value: summary.count > 0 ? summary.sumMs / summary.count : null,
      unit: 'ms',
      change:
        avgChange === null ? undefined : (
          <DeltaValue value={avgChange} goodWhen="down" data-testid="key-figure-avg-change" />
        ),
      spark: spark(series?.avg_ms, 'avg', avgLabel),
    },
    ...(trend === undefined || trend === null
      ? []
      : [
          {
            key: 'p95_ms',
            label: p95Label,
            value: trend.tiles.p95_ms,
            unit: 'ms',
            change:
              p95Change === null ? undefined : (
                <DeltaValue value={p95Change} goodWhen="down" data-testid="key-figure-p95-change" />
              ),
            note: t('stats:headline.tile.wholeApp'),
            spark: spark(series?.p95_ms, 'p95', p95Label),
          } satisfies KeyFigure,
        ]),
    {
      key: 'sum_ms',
      label: t(`stats:headline.tile.total.${kind}`),
      value: summary.sumMs,
      unit: 'ms',
      note: t('stats:headline.tile.inRange', { span: spanText }),
    },
  ];

  const parts: HeadlinePart[] = [
    {
      key: 'basis',
      content:
        summary.countChange === null
          ? t('stats:headline.noBasis', { span: spanText })
          : t('stats:headline.basis', { span: spanText }),
    },
  ];
  if (summary.top !== null && rows.length > 1) {
    parts.push({
      key: 'top',
      content: fillSlots(t(`stats:headline.top.${kind}`), {
        name: nameNode(rows[summary.top.index]),
        time: <Figure>{formatDuration(rows[summary.top.index]?.sum_ms ?? 0, locale)}</Figure>,
        share: formatPercent(summary.top.share, locale, 0),
      }),
    });
  }
  if (summary.rise !== null) {
    parts.push({
      key: 'rise',
      content: fillSlots(t('stats:headline.rise'), {
        name: nameNode(rows[summary.rise.index]),
        change: (
          <HeadlineChange tone="bad">
            {formatSignedPercent(summary.rise.change, locale)}
          </HeadlineChange>
        ),
      }),
    });
  }

  return (
    <KeyFigures
      label={t('stats:headline.label')}
      figures={figures}
      subtitle={
        <StatsHeadline label={t('stats:headline.subtitleLabel')} parts={parts} variant="subtitle" />
      }
    />
  );
}
