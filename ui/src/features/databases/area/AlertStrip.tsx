// SPDX-License-Identifier: Apache-2.0
//
// The alert intervals of one database drawn on the time range (docs/26 §2.1.1 and §2.2, ADR-0011
// C-326): one strip as wide as the chart under it, a band for each interval in which an alert rule
// fired (warning plain, critical hatched, so severity is not colour alone). The accessible name
// lists every interval with its severity and times.
import { useTranslation } from 'react-i18next';

import type { DbmRange } from '../../../api/dbm';
import type { DbmAlertBand } from '../../../api/dbmFleet';
import { useFormat } from '../../../i18n/format';

import './area.css';

/** The part of an alert band inside the range, as percentages of its width (null: outside). */
export function bandSpan(
  band: DbmAlertBand,
  range: DbmRange,
  now: number,
): { readonly left: number; readonly width: number } | null {
  const span = range.to - range.from;
  if (span <= 0) {
    return null;
  }
  const from = Math.max(range.from, band.from);
  const to = Math.min(range.to, band.to ?? Math.min(now, range.to));
  if (to <= from) {
    return null;
  }
  return { left: ((from - range.from) / span) * 100, width: ((to - from) / span) * 100 };
}

export function AlertStrip({
  bands,
  range,
  now,
  'data-testid': testId = 'db-alert-strip',
}: {
  readonly bands: readonly DbmAlertBand[];
  readonly range: DbmRange;
  readonly now: number;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['dbm']);
  const format = useFormat();
  if (bands.length === 0) {
    return (
      <span className="dbm-muted" data-testid={`${testId}-none`}>
        {t('dbm:area.load.noAlerts')}
      </span>
    );
  }
  return (
    <span
      className="db-alert-strip"
      role="img"
      aria-label={bands
        .map((b) =>
          t('dbm:area.load.band', {
            severity: t(`dbm:area.severity.${b.severity === 'critical' ? 'critical' : 'warn'}`),
            from: format.dateTime(b.from),
            to: b.to === null ? t('dbm:area.load.ongoing') : format.dateTime(b.to),
          }),
        )
        .join('; ')}
      data-testid={testId}
      data-bands={bands.length}
    >
      {bands.map((b, i) => {
        const span = bandSpan(b, range, now);
        return span === null ? null : (
          <span
            key={`${b.rule_id}-${String(i)}`}
            className={`db-alert-strip__band db-alert-strip__band--${b.severity === 'critical' ? 'critical' : 'warn'}`}
            style={{
              left: `${String(span.left)}%`,
              width: `${String(Math.max(span.width, 0.5))}%`,
            }}
            data-testid="db-alert-band"
            data-severity={b.severity}
          />
        );
      })}
    </span>
  );
}
