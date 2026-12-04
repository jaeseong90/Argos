// SPDX-License-Identifier: Apache-2.0
//
// The headline of the service hub (ADR-0010 C-271, review P3 #1): the one line a manager reads
// first, from figures the hub already has: "p95 441ms, +13% vs the previous 15 min · errors
// 0.98%, stable · biggest cost: SQL, 38% of each request (108ms) · most run statement: <SQL> (in
// 88% of requests)". The changes are the services list's compare_prev of this service; a part
// whose figures are missing is left out (never a guessed 0). The statement is collected text
// (SafeText). Word order is the translator's (fillSlots templates with [[slot]] markers).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { ServiceStats, StatsRange } from '../../../../api/stats';
import { SafeText } from '../../../../components/SafeText';
import {
  formatDuration,
  formatPercent,
  formatSignedPercent,
  formatSignedPoints,
  formatValue,
} from '../../../../utils/format';
import { fillSlots, HeadlineChange, StatsHeadline, type HeadlinePart } from '../../common/Headline';
import { rangeSpan, STABLE_POINTS, STABLE_RELATIVE } from '../../common/headlineModel';
import { finite } from '../../common/model';

import { shareMs, type HubSqlRow, type TimeComposition } from './hubModel';

/** The largest part of the average request's time, or null when the shares are not known. */
export function biggestCost(
  composition: TimeComposition,
): { readonly part: 'sql' | 'ext' | 'rest'; readonly share: number } | null {
  const { sql, ext, rest } = composition;
  if (sql === null || ext === null || rest === null) {
    return null;
  }
  const parts = [
    { part: 'sql' as const, share: sql },
    { part: 'ext' as const, share: ext },
    { part: 'rest' as const, share: rest },
  ];
  parts.sort((a, b) => b.share - a.share);
  const top = parts[0];
  return top === undefined || top.share <= 0 ? null : top;
}

export interface HubHeadlineProps {
  /** The service's row of the services list (p95, changes, Apdex), null when unknown. */
  readonly row: ServiceStats | null;
  /** Error rate of the range (the row's, else the series'). */
  readonly errorRate: number | null;
  /** Failed requests of the range (null: not reported). */
  readonly errors: number | null;
  readonly composition: TimeComposition;
  /** The service's statements, most frequent first (the SQL tab's rows). */
  readonly sqlRows: readonly HubSqlRow[];
  readonly range: StatsRange;
}

function Figure({ children }: { readonly children: ReactNode }) {
  return <strong>{children}</strong>;
}

export function HubHeadline({
  row,
  errorRate,
  errors,
  composition,
  sqlRows,
  range,
}: HubHeadlineProps) {
  const { t, i18n } = useTranslation(['common', 'stats']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const span = rangeSpan(range.to - range.from);
  const spanText = t(`stats:headline.span.${span.unit}`, { count: span.count });
  const parts: HeadlinePart[] = [];

  const p95 = finite(row?.p95_ms);
  if (p95 !== null) {
    const change = finite(row?.delta?.p95_ms);
    parts.push({
      key: 'p95',
      content: (
        <>
          {fillSlots(t('stats:hub.headline.p95'), {
            value: <Figure>{formatDuration(p95, locale)}</Figure>,
          })}
          {change === null ? null : (
            <>
              {t('stats:headline.join')}
              {Math.abs(change) < STABLE_RELATIVE ? (
                <HeadlineChange tone="neutral">
                  {fillSlots(t('stats:headline.stableVsPrevious'), { span: spanText })}
                </HeadlineChange>
              ) : (
                <HeadlineChange tone={change > 0 ? 'bad' : 'good'}>
                  {fillSlots(t('stats:headline.vsPrevious'), {
                    change: formatSignedPercent(change, locale),
                    span: spanText,
                  })}
                </HeadlineChange>
              )}
            </>
          )}
        </>
      ),
    });
  }

  const rate = finite(errorRate);
  if (rate !== null) {
    const change = finite(row?.delta?.error_rate);
    parts.push({
      key: 'errors',
      content:
        errors === 0 || rate === 0 ? (
          t('stats:headline.noErrors')
        ) : (
          <>
            {fillSlots(t('stats:headline.errorRate'), {
              rate: <Figure>{formatValue(rate, 'ratio', locale)}</Figure>,
            })}
            {change === null ? null : (
              <>
                {t('stats:headline.join')}
                {Math.abs(change) < STABLE_POINTS ? (
                  <HeadlineChange tone="neutral">{t('stats:headline.stable')}</HeadlineChange>
                ) : (
                  <HeadlineChange tone={change > 0 ? 'bad' : 'good'}>
                    {t('stats:delta.points', { value: formatSignedPoints(change, locale) })}
                  </HeadlineChange>
                )}
              </>
            )}
          </>
        ),
    });
  }

  const cost = biggestCost(composition);
  if (cost !== null) {
    const ms = shareMs(cost.share, composition.avgMs);
    parts.push({
      key: 'cost',
      content: fillSlots(
        ms === null ? t('stats:hub.headline.costNoTime') : t('stats:hub.headline.cost'),
        {
          part: <Figure>{t(`stats:hub.time.${cost.part}`)}</Figure>,
          share: <Figure>{formatPercent(cost.share, locale, 0)}</Figure>,
          time: ms === null ? null : formatDuration(ms, locale),
        },
      ),
    });
  }

  const statement = sqlRows[0];
  const statementShare = finite(statement?.share);
  if (statement !== undefined && statementShare !== null) {
    parts.push({
      key: 'sql',
      content: fillSlots(t('stats:hub.headline.topSql'), {
        name: (
          <span className="stats-headline__name">
            <SafeText value={statement.name ?? statement.id} mono maxLines={1} />
          </span>
        ),
        share: <Figure>{formatPercent(statementShare, locale, 0)}</Figure>,
      }),
    });
  }

  return (
    <StatsHeadline
      label={t('stats:hub.headline.label')}
      parts={parts}
      data-testid="service-hub-headline"
    />
  );
}
