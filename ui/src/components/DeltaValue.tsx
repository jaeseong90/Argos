// SPDX-License-Identifier: Apache-2.0
//
// Change against a comparison basis (docs/15 §6.2 StatTile delta, §6.3 delta columns, 05 §2.5).
// An arrow and a signed number carry the direction; the colour (good/bad per metric) only repeats
// it, and screen readers get "better"/"worse" as text (never colour alone, docs/15 §13). The change
// is rounded to the precision it is shown with before the sign, the arrow and the colour are
// chosen: a change shown as "0%" or "0pp" is neutral and has no arrow (docs/15 §13.1). A change of
// ten times or more reads as a multiple ("▲ ×12", formatRelativeChange). A change measured on
// few samples (`sample`: fewer than 30 in either period) is shown muted, without the good/bad
// colour, and says so: a statement run 3 times that now runs 20 times is not an incident.
import { Tooltip } from 'antd';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  formatCount,
  formatRelativeChange,
  formatValue,
  roundAbsoluteChange,
  roundRelativeChange,
  type ValueUnit,
} from '../utils/format';
import { MISSING_DASH } from '../utils/missing';

import './badges.css';

/** Which direction is an improvement: error rate and p95 get worse when they go up. */
export type GoodDirection = 'up' | 'down' | 'neutral';

const ARROW_UP = '▲';
const ARROW_DOWN = '▼';

/** Below this many samples in either period a change is shown muted (DeltaValue `sample`). */
export const SMALL_SAMPLE_MIN = 30;

/** The sample sizes behind a change: the counts of the current and the comparison period. */
export interface DeltaSample {
  readonly current: number | null | undefined;
  readonly previous: number | null | undefined;
}

/** A sample count for the tooltip, the dash when it is unknown. */
function countText(count: number | null | undefined, locale: string): string {
  return typeof count === 'number' && Number.isFinite(count)
    ? formatCount(count, locale)
    : MISSING_DASH;
}

/** True when either period counted fewer than `min` samples (unknown counts do not count). */
export function isSmallSample(sample: DeltaSample, min: number = SMALL_SAMPLE_MIN): boolean {
  return [sample.current, sample.previous].some(
    (count) => typeof count === 'number' && Number.isFinite(count) && count < min,
  );
}

export interface DeltaValueProps {
  /**
   * The change: a relative ratio (0.12 = +12 %) by default, or an absolute difference in `unit`
   * when `mode` is 'absolute'. null/undefined render the dash.
   */
  readonly value: number | null | undefined;
  readonly goodWhen: GoodDirection;
  readonly mode?: 'relative' | 'absolute';
  readonly unit?: ValueUnit;
  /** Without a value, say "No comparison data" as text instead of the dash (ADR-0010 C-211 (3)). */
  readonly noBasisText?: boolean;
  /**
   * Without a value, render nothing visible (a table that says once that it has no comparison
   * data, instead of a dash or a sentence in every cell). Screen readers still get the reason.
   */
  readonly hideMissing?: boolean;
  /**
   * The change as already formatted text (e.g. a clamped ">+999%" or "+0.14pp"), instead of
   * formatting it. `value` must then be rounded to the same precision (roundPointsChange).
   */
  readonly text?: string;
  /** A tooltip with the details of the change (e.g. both raw values of a clamped change). */
  readonly detail?: string;
  /**
   * The counts behind the change (executions, requests, calls of both periods): with fewer than
   * SMALL_SAMPLE_MIN in either, the change is shown muted and its tooltip gives both counts.
   */
  readonly sample?: DeltaSample;
  /** Shows the change muted (grey, no good/bad colour) whatever `sample` says. */
  readonly muted?: boolean;
  readonly 'data-testid'?: string;
}

/** Classifies a change as good, bad or neutral for a metric's good direction. */
export function deltaTone(value: number, goodWhen: GoodDirection): 'good' | 'bad' | 'neutral' {
  if (value === 0 || goodWhen === 'neutral' || Number.isNaN(value)) {
    return 'neutral';
  }
  const up = value > 0;
  return up === (goodWhen === 'up') ? 'good' : 'bad';
}

/**
 * The change rounded to the precision it is shown with: relative changes to 0.1 % (1 % from
 * 10 %), absolute changes to what formatValue shows. Given text is shown as is (the caller rounds).
 */
export function shownChange(
  value: number,
  mode: 'relative' | 'absolute',
  unit: ValueUnit,
  locale: string,
  givenText: boolean,
): number {
  if (givenText) {
    return value;
  }
  return mode === 'relative'
    ? roundRelativeChange(value)
    : roundAbsoluteChange(value, unit, locale);
}

/** Arrow, signed change and tone colour. */
export function DeltaValue({
  value,
  goodWhen,
  mode = 'relative',
  unit = 'none',
  noBasisText = false,
  hideMissing = false,
  text: givenText,
  detail,
  sample,
  muted: mutedProp = false,
  'data-testid': testId,
}: DeltaValueProps) {
  const { t, i18n } = useTranslation();
  const locale = i18n.resolvedLanguage ?? 'en';
  if (value === null || value === undefined || Number.isNaN(value)) {
    if (hideMissing) {
      return (
        <span className="delta delta--neutral" data-testid={testId ?? 'delta'} data-missing="true">
          <span className="visually-hidden">{t('component.delta.noBasis')}</span>
        </span>
      );
    }
    return (
      <span
        className="delta delta--neutral delta--missing"
        title={t('component.delta.noBasis')}
        data-testid={testId ?? 'delta'}
        data-missing="true"
      >
        {noBasisText ? t('component.delta.noBasis') : MISSING_DASH}
      </span>
    );
  }
  const shown = shownChange(value, mode, unit, locale, givenText !== undefined);
  const tone = deltaTone(shown, goodWhen);
  const text =
    givenText ??
    (mode === 'relative'
      ? formatRelativeChange(value, locale)
      : `${shown > 0 ? '+' : shown < 0 ? '−' : ''}${formatValue(Math.abs(shown), unit, locale)}`);
  const arrow = shown > 0 ? ARROW_UP : shown < 0 ? ARROW_DOWN : null;
  const smallSample = sample !== undefined && isSmallSample(sample);
  const muted = mutedProp || smallSample;
  const toneText = muted
    ? t('component.delta.smallSample')
    : tone === 'good'
      ? t('component.delta.better')
      : tone === 'bad'
        ? t('component.delta.worse')
        : shown === 0
          ? t('component.delta.unchanged')
          : '';
  const sampleText =
    sample !== undefined && smallSample
      ? t('component.delta.smallSampleDetail', {
          current: countText(sample.current, locale),
          previous: countText(sample.previous, locale),
        })
      : undefined;
  const tip = [detail, sampleText].filter((part) => part !== undefined).join(' ');
  const node = (
    <span
      className={`delta delta--${tone}${muted ? ' delta--muted' : ''}`}
      data-tone={tone}
      data-muted={muted ? 'true' : undefined}
      data-testid={testId ?? 'delta'}
    >
      {arrow === null ? null : <span aria-hidden="true">{arrow}</span>}
      <span>{text}</span>
      {toneText === '' ? null : <span className="visually-hidden">{toneText}</span>}
      {tip === '' ? null : <span className="visually-hidden">{tip}</span>}
    </span>
  );
  return tip === '' ? node : <Tooltip title={tip}>{node}</Tooltip>;
}

/** Width of the change slot after a table value ("▲ +0.14pp" fits; DataTable `delta` uses it too). */
export const DELTA_SLOT_PX = 64;

/**
 * A change after a value in a table cell, in a slot of fixed width (readability audit X-04): the
 * values of the column stay right-aligned whatever their change shows ("0%", "▲ +12%", "×12") or
 * when a row has none. For cells with their own `render`; a DataTable column can use `delta`
 * instead (the same slot).
 *
 *   <ValueWithDelta value={<ValueText value={row.count} unit="count" />}>
 *     <DeltaValue value={row.count_change} goodWhen="neutral" />
 *   </ValueWithDelta>
 */
export function ValueWithDelta({
  value,
  children,
  'data-testid': testId,
}: {
  /** The formatted value (ValueText or similar). */
  readonly value: ReactNode;
  /** The change (DeltaValue), or nothing: the slot keeps its width either way. */
  readonly children?: ReactNode;
  readonly 'data-testid'?: string;
}) {
  return (
    <span className="value-with-delta" data-testid={testId}>
      <span className="value-with-delta__value">{value}</span>
      <span className="delta-slot">{children}</span>
    </span>
  );
}
