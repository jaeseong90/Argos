// SPDX-License-Identifier: Apache-2.0
//
// Cells of the statistics tables (docs/15 §6.3, 05 §2.5): a number keeps its raw API value in
// `data-value` ('' plus `data-missing` when null, never 0: T-UI-007, D-23) for tests and tooling
// (`stats-value`); a change against the previous range of the same length (`stats-delta-<field>`)
// follows ADR-0010 C-211 (3): beyond ±999 % → ">+999%" with both raw values in the tooltip; count
// and p95 are relative, the error rate is an absolute difference in percentage points, rounded to
// the shown 0.01 pp before its sign (a change shown as "0pp" is neutral). Without a comparison
// value the cell shows nothing (`data-missing`, the reason for screen readers): the table says it
// once (NoComparisonNote), not in every cell. The change sits in a fixed slot after the value
// (`.stats-delta`), so the values of a column stay right-aligned. The estimated badge marks
// bucket-estimated percentiles (C-14). A change measured on few samples (fewer than 30 executions,
// requests or calls in either range, `sample`) is shown muted without the good/bad colour
// (DeltaValue `sample`): a statement run 3 times that now runs 20 times is not an incident.
import { useTranslation } from 'react-i18next';

import { DeltaValue, type DeltaSample, type GoodDirection } from '../../../components/DeltaValue';
import { ValueText } from '../../../components/ValueText';
import { formatSignedPoints, roundPointsChange, type ValueUnit } from '../../../utils/format';
import { formatTileRaw, relativeTileDelta } from '../../dashboard/tiles/tileDelta';

import { finite, rawValue } from './model';

export interface StatsValueProps {
  readonly value: number | null | undefined;
  readonly unit: ValueUnit;
  /** false when the server reports the value as not measured (shows "Not measurable"). */
  readonly measured?: boolean | null;
  readonly 'data-testid'?: string;
}

/** A number with its unit and its raw API value (`data-value`). */
export function StatsValue({
  value,
  unit,
  measured,
  'data-testid': testId = 'stats-value',
}: StatsValueProps) {
  const number = finite(value);
  return (
    <span
      className="stats-value"
      data-testid={testId}
      data-value={rawValue(number)}
      data-missing={number === null ? 'true' : undefined}
    >
      <ValueText value={number} unit={unit} measured={measured} />
    </span>
  );
}

/** Relative change (ratio) or absolute change in percentage points (error rate). */
export type DeltaMode = 'relative' | 'points';

export interface StatsDeltaProps {
  /** API field of the change (`count`, `p95_ms`, `error_rate`): `stats-delta-<field>`. */
  readonly field: string;
  /** The server's change: a ratio (relative) or a ratio difference (points); null = no basis. */
  readonly value: number | null | undefined;
  /** The current value (recovers the previous one for the tooltip of a clamped change). */
  readonly current: number | null | undefined;
  readonly unit: ValueUnit;
  readonly mode: DeltaMode;
  readonly goodWhen: GoodDirection;
  /** The counts of both ranges behind the change (countSample): few → muted. */
  readonly sample?: DeltaSample;
}

/**
 * The counts of the current and the previous range of a row (executions, requests, calls), the
 * previous one recovered from the relative change of the count: previous = count / (1 + change).
 * Without a count change the previous count is unknown (and so not "few").
 */
export function countSample(
  count: number | null | undefined,
  countChange: number | null | undefined,
): DeltaSample {
  const current = finite(count);
  const change = finite(countChange);
  const previous =
    current === null || change === null || change <= -1 ? null : current / (1 + change);
  return { current, previous: previous === null ? null : Math.round(previous) };
}

/** "+1.20" number of a ratio difference (0.012) in percentage points, rounded to 0.01 pp. */
export function formatPoints(difference: number, locale: string): string {
  return formatSignedPoints(difference, locale);
}

/** The change of a statistics row against the previous range (C-211 (3)). */
export function StatsDelta({
  field,
  value,
  current,
  unit,
  mode,
  goodWhen,
  sample,
}: StatsDeltaProps) {
  const { t, i18n } = useTranslation(['common', 'stats']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const change = finite(value);
  const testId = `stats-delta-${field}`;
  const attributes = {
    className: 'stats-delta',
    'data-testid': testId,
    'data-value': rawValue(change),
    'data-missing': change === null ? 'true' : undefined,
  };
  if (change === null) {
    return (
      <span {...attributes}>
        <DeltaValue value={null} goodWhen={goodWhen} hideMissing data-testid={`${testId}-text`} />
      </span>
    );
  }
  if (mode === 'points') {
    return (
      <span {...attributes}>
        <DeltaValue
          value={roundPointsChange(change)}
          goodWhen={goodWhen}
          mode="absolute"
          text={t('stats:delta.points', { value: formatPoints(change, locale) })}
          {...(sample === undefined ? {} : { sample })}
          data-testid={`${testId}-text`}
        />
      </span>
    );
  }
  const display = relativeTileDelta(change, finite(current), locale);
  if (display.kind !== 'value' || !display.clamped || display.text === null) {
    return (
      <span {...attributes}>
        <DeltaValue
          value={change}
          goodWhen={goodWhen}
          {...(sample === undefined ? {} : { sample })}
          data-testid={`${testId}-text`}
        />
      </span>
    );
  }
  const shown = (raw: number | null): string =>
    raw === null || !Number.isFinite(raw) ? '—' : formatTileRaw(raw, unit, locale);
  return (
    <span {...attributes} data-clamped="true">
      <DeltaValue
        value={change}
        goodWhen={goodWhen}
        text={display.text}
        detail={t('stats:delta.detail', {
          current: shown(finite(current)),
          previous: shown(display.previous),
        })}
        {...(sample === undefined ? {} : { sample })}
        data-testid={`${testId}-text`}
      />
    </span>
  );
}

/** "Estimated" mark of bucket-estimated percentiles (C-14); render it only when estimated. */
export function EstimatedBadge({ className }: { readonly className?: string }) {
  const { t } = useTranslation(['common', 'stats']);
  return (
    <span
      className={`stats-badge stats-badge--estimated${className === undefined ? '' : ` ${className}`}`}
      title={t('stats:estimated.tooltip')}
      data-testid="estimated-badge"
    >
      {t('stats:estimated.label')}
    </span>
  );
}

/**
 * The one line a statistics table shows when none of its rows has a comparison value (C-211 (3)),
 * instead of a dash or "No comparison data" in every change cell; for the table toolbar.
 */
export function NoComparisonNote() {
  const { t } = useTranslation(['common', 'stats']);
  return (
    <span className="data-table__note" data-testid="stats-no-comparison">
      {t('stats:delta.noComparison')}
    </span>
  );
}
