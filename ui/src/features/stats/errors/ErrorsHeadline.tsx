// SPDX-License-Identifier: Apache-2.0
//
// The headline of the error groups list (round 3 review P2 "Errors list headline", P3 1): key-figure
// tiles computed from the groups the list received (the status filter and Top N of the screen):
// occurrences with the change against the previous range of the same length (the previous count
// of a group is recovered from its relative change, a group without one did not occur there), the
// number of groups, the new groups (first seen ever inside the range) and the regressed groups;
// then a muted subtitle with the basis of the change and the most frequent group. The class is
// collected text (SafeText).
import { useTranslation } from 'react-i18next';

import type { ErrorGroup, StatsRange } from '../../../api/stats';
import { DeltaValue } from '../../../components/DeltaValue';
import { SafeText } from '../../../components/SafeText';
import { formatPercent } from '../../../utils/format';
import { fillSlots, StatsHeadline, type HeadlinePart } from '../common/Headline';
import { rangeSpan } from '../common/headlineModel';
import { KeyFigures, type KeyFigure } from '../common/KeyFigures';
import { splitClassName } from '../common/names';

export interface ErrorsSummary {
  readonly count: number;
  /** Occurrences of the previous range; null when no group carries a change. */
  readonly previousCount: number | null;
  readonly countChange: number | null;
  readonly groups: number;
  readonly newGroups: number;
  readonly regressed: number;
  /** The group with the most occurrences and its share of all listed occurrences. */
  readonly top: { readonly index: number; readonly share: number } | null;
}

/** The headline figures of the listed groups (see the file comment). */
export function summarizeErrors(rows: readonly ErrorGroup[]): ErrorsSummary {
  let count = 0;
  let previous = 0;
  let compared = false;
  let newGroups = 0;
  let regressed = 0;
  let topIndex = -1;
  let topCount = -1;
  for (const [index, row] of rows.entries()) {
    count += row.count;
    const change = row.delta?.count;
    if (typeof change === 'number' && Number.isFinite(change)) {
      compared = true;
      previous += change <= -1 ? 0 : row.count / (1 + change);
    }
    if (row.is_new) {
      newGroups += 1;
    }
    if (row.regressed) {
      regressed += 1;
    }
    if (row.count > topCount) {
      topIndex = index;
      topCount = row.count;
    }
  }
  return {
    count,
    previousCount: compared ? Math.round(previous) : null,
    countChange: compared && previous > 0 ? count / previous - 1 : null,
    groups: rows.length,
    newGroups,
    regressed,
    top: topIndex < 0 || count === 0 ? null : { index: topIndex, share: topCount / count },
  };
}

export interface ErrorsHeadlineProps {
  readonly rows: readonly ErrorGroup[];
  readonly range: StatsRange;
}

export function ErrorsHeadline({ rows, range }: ErrorsHeadlineProps) {
  const { t, i18n } = useTranslation(['common', 'stats']);
  const locale = i18n.resolvedLanguage ?? 'en';
  if (rows.length === 0) {
    return null;
  }
  const summary = summarizeErrors(rows);
  const span = rangeSpan(range.to - range.from);
  const spanText = t(`stats:headline.span.${span.unit}`, { count: span.count });
  const figures: KeyFigure[] = [
    {
      key: 'count',
      label: t('stats:errors.headline.count'),
      value: summary.count,
      unit: 'count',
      change:
        summary.countChange === null ? undefined : (
          <DeltaValue
            value={summary.countChange}
            goodWhen="down"
            sample={{ current: summary.count, previous: summary.previousCount }}
            data-testid="key-figure-count-change"
          />
        ),
    },
    {
      key: 'groups',
      label: t('stats:errors.headline.groups'),
      value: summary.groups,
      unit: 'count',
    },
    {
      key: 'new',
      label: t('stats:errors.headline.new'),
      value: summary.newGroups,
      unit: 'count',
      note: t('stats:errors.headline.newNote'),
    },
    {
      key: 'regressed',
      label: t('stats:errors.headline.regressed'),
      value: summary.regressed,
      unit: 'count',
      tone: summary.regressed > 0 ? 'bad' : 'default',
      note: t('stats:errors.headline.regressedNote'),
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
  const top = summary.top;
  const topRow = top === null ? undefined : rows[top.index];
  if (top !== null && topRow !== undefined && rows.length > 1) {
    const simple = topRow.error_class === null ? null : splitClassName(topRow.error_class).simple;
    parts.push({
      key: 'top',
      content: fillSlots(t('stats:errors.headline.top'), {
        name: (
          <span className="stats-headline__name">
            <SafeText value={simple} mono maxLines={1} />
          </span>
        ),
        share: <strong>{formatPercent(top.share, locale, 0)}</strong>,
      }),
    });
  }
  return (
    <KeyFigures
      label={t('stats:errors.headline.label')}
      figures={figures}
      subtitle={
        <StatsHeadline label={t('stats:headline.subtitleLabel')} parts={parts} variant="subtitle" />
      }
    />
  );
}
