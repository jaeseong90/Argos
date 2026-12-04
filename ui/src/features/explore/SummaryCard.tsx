// SPDX-License-Identifier: Apache-2.0
//
// The summary card of the transaction explorer (docs/15 §9.13 "요약 카드"): the number of matching
// transactions, p50 and p95 of their response time (model/explore.ts matchPercentile: exact from the
// rows, else the summary's, marked when estimated, else the dash with the reason), the errors with their rate, and the average time composition (SQL /
// external / code, time-weighted over the listed rows; "of the listed rows" when the list holds
// only part of the matches). KPI values 22px bold with tabular numbers, the dash for a value the data
// does not determine (T-UI-007); loading is a skeleton of the five cells (docs/15 §13.1). Figures
// are KpiValue (22px number, 14px muted unit), the card the shared Card.
import { useTranslation } from 'react-i18next';

import { Card } from '../../components/Card';
import {
  CompositionBar,
  CompositionSwatch,
  type CompositionPart,
} from '../../components/CompositionBar';
import { KpiValue } from '../../components/KpiValue';
import { formatPercent } from '../../utils/format';

import type { MatchPercentile } from './model/explore';

export interface SummaryFigures {
  readonly count: number | null;
  /** Nearest-rank percentiles; `estimated` for the server's t-digest values (ADR-0010 C-270). */
  readonly p50: MatchPercentile;
  readonly p95: MatchPercentile;
  readonly errors: number | null;
  readonly composition: readonly CompositionPart[] | null;
  /** The composition is averaged over every match (false: over the listed rows only). */
  readonly compositionComplete: boolean;
}

export interface SummaryCardProps {
  readonly loading: boolean;
  readonly figures: SummaryFigures;
}

/** The "Estimated" mark of a t-digest percentile. */
function EstimatedBadge({ 'data-testid': testId }: { readonly 'data-testid': string }) {
  const { t } = useTranslation(['common', 'explore']);
  return (
    <span
      className="explore-summary__estimated"
      title={t('explore:summary.estimatedTooltip')}
      data-testid={testId}
    >
      {t('explore:summary.estimated')}
    </span>
  );
}

export function SummaryCard({ loading, figures }: SummaryCardProps) {
  const { t, i18n } = useTranslation(['common', 'explore']);
  const locale = i18n.resolvedLanguage ?? 'en';
  if (loading) {
    return (
      <Card aria-label={t('explore:summary.label')} className="explore-summary-card">
        <div
          className="explore-summary"
          role="status"
          aria-busy="true"
          data-testid="explore-summary-loading"
        >
          <span className="visually-hidden">{t('common:component.loading.label')}</span>
          {[0, 1, 2, 3, 4].map((cell) => (
            <span key={cell} className="explore-summary__cell" aria-hidden="true">
              <span className="explore-skeleton__bar explore-skeleton__bar--label" />
              <span className="explore-skeleton__bar explore-skeleton__bar--kpi" />
            </span>
          ))}
        </div>
      </Card>
    );
  }
  const { count, errors, composition, compositionComplete } = figures;
  const p50 = figures.p50.value;
  const p95 = figures.p95.value;
  const rate = errors !== null && count !== null && count > 0 ? errors / count : null;
  const names: Record<string, string> = {
    sql: t('explore:summary.sql'),
    ext: t('explore:summary.ext'),
    rest: t('explore:summary.rest'),
  };
  const percentileNote =
    count !== null && count > 0 && (p50 === null || p95 === null)
      ? t('explore:summary.percentileUnknown')
      : undefined;
  return (
    <Card aria-label={t('explore:summary.label')} className="explore-summary-card">
      <div className="explore-summary" data-testid="explore-summary">
        <div
          className="explore-summary__cell"
          data-testid="explore-summary-count"
          data-value={count ?? ''}
        >
          <span className="explore-summary__label">{t('explore:summary.count')}</span>
          <KpiValue value={count} unit="count" />
        </div>
        <div
          className="explore-summary__cell"
          data-testid="explore-summary-p50"
          data-value={p50 ?? ''}
          title={p50 === null ? percentileNote : undefined}
        >
          <span className="explore-summary__label">
            {t('explore:summary.p50')}
            {figures.p50.estimated && p50 !== null ? (
              <EstimatedBadge data-testid="explore-summary-p50-estimated" />
            ) : null}
          </span>
          <KpiValue value={p50} unit="ms" />
        </div>
        <div
          className="explore-summary__cell"
          data-testid="explore-summary-p95"
          data-value={p95 ?? ''}
          title={p95 === null ? percentileNote : undefined}
        >
          <span className="explore-summary__label">
            {t('explore:summary.p95')}
            {figures.p95.estimated && p95 !== null ? (
              <EstimatedBadge data-testid="explore-summary-p95-estimated" />
            ) : null}
          </span>
          <KpiValue value={p95} unit="ms" />
        </div>
        <div
          className="explore-summary__cell"
          data-testid="explore-summary-errors"
          data-value={errors ?? ''}
        >
          <span className="explore-summary__label">{t('explore:summary.errors')}</span>
          {/* The figure stays neutral like every error figure of the analysis screens (round 4
              review P1): colour belongs to a change, and this summary has no previous range. */}
          <span className="explore-summary__errors">
            <KpiValue value={errors} unit="count" />
            {rate === null ? null : (
              <span className="explore-summary__rate">{formatPercent(rate, locale)}</span>
            )}
          </span>
        </div>
        <div
          className="explore-summary__cell explore-summary__cell--wide"
          data-testid="explore-summary-composition"
        >
          <span className="explore-summary__label">
            {compositionComplete
              ? t('explore:summary.composition')
              : t('explore:summary.compositionListed')}
          </span>
          {composition === null ? (
            <KpiValue value={null} unit="ms" />
          ) : (
            <>
              <CompositionBar
                parts={composition}
                size="md"
                label={t('explore:summary.compositionAria', {
                  parts: composition
                    .map((part) =>
                      t('explore:summary.part', {
                        name: names[part.key] ?? part.key,
                        share: formatPercent(part.share, locale, 0),
                      }),
                    )
                    .join(', '),
                })}
              />
              <span className="explore-summary__legend">
                {composition.map((part) => (
                  <span key={part.key} data-part={part.key} data-share={part.share}>
                    <CompositionSwatch tone={part.tone} /> {names[part.key] ?? part.key}{' '}
                    {formatPercent(part.share, locale, 0)}
                  </span>
                ))}
              </span>
            </>
          )}
        </div>
      </div>
    </Card>
  );
}
