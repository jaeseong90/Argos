// SPDX-License-Identifier: Apache-2.0
//
// A key figure (docs/15 §13.1, §13.2 "핵심 수치는 26px 700"): the number at --fs-kpi bold, the
// unit after it at 14px muted ("286" + "ms", "1.02" + "%", "110.5" + "/s"). A missing value is the
// muted dash with the "No data" tooltip of ValueText (D-23); 0 is a value. Durations with two parts
// ("3m 12s") and other texts without a single trailing unit stay one piece at the figure size.
//
//   <KpiValue value={tile.p95_ms} unit="ms" />
//   <KpiValue text="5/7" />                     // a pre-formatted figure
import { useTranslation } from 'react-i18next';

import type { ValueUnit } from '../utils/format';

import { useFormattedValue } from './ValueText';

import './surfaces.css';

/** Units split off a formatted value (anything else stays with the number). */
const UNIT_PATTERN =
  /^([+\-−]?[\d.,]+(?:[KMBT천만억조])?)\s?(ms|s|m|h|d|%|\/s|B|KiB|MiB|GiB|TiB|PiB)$/u;

/** A formatted figure split into number and unit, or the whole text as the number. */
export function splitFigure(text: string): { readonly number: string; readonly unit: string } {
  const match = UNIT_PATTERN.exec(text);
  if (match === null) {
    return { number: text, unit: '' };
  }
  return { number: match[1] ?? text, unit: match[2] ?? '' };
}

export interface KpiValueProps {
  /** The value to format in `unit` (null/undefined = no data). Ignored when `text` is given. */
  readonly value?: number | null;
  readonly unit?: ValueUnit;
  /** false when the server says the value could not be measured. */
  readonly measured?: boolean | null;
  /** A figure formatted by the caller ("5/7"); `suffix` is then its unit. */
  readonly text?: string;
  readonly suffix?: string;
  /** 36px figure for a single large value (custom dashboard number widget). */
  readonly size?: 'default' | 'large';
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** A key figure: big bold number, small muted unit. */
export function KpiValue({
  value,
  unit = 'none',
  measured,
  text,
  suffix,
  size = 'default',
  className,
  'data-testid': testId,
}: KpiValueProps) {
  const { t } = useTranslation();
  const formatted = useFormattedValue(text === undefined ? value : 0, unit, measured);
  const missing = text === undefined && formatted.reason !== 'none';
  const parts =
    text !== undefined
      ? { number: text, unit: suffix ?? '' }
      : missing
        ? { number: formatted.text, unit: '' }
        : splitFigure(formatted.text);
  const classes = ['kpi-value'];
  if (size === 'large') {
    classes.push('kpi-value--large');
  }
  if (missing) {
    classes.push('kpi-value--missing');
  }
  if (className !== undefined) {
    classes.push(className);
  }
  return (
    <span
      className={classes.join(' ')}
      title={missing && formatted.reason === 'noData' ? t('component.missing.noData') : undefined}
      data-missing={missing ? formatted.reason : undefined}
      data-testid={testId}
    >
      <span className="kpi-value__number">{parts.number}</span>
      {parts.unit === '' ? null : <span className="kpi-value__unit">{parts.unit}</span>}
    </span>
  );
}
