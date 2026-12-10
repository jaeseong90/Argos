// SPDX-License-Identifier: Apache-2.0
//
// The small load trend of a database list row (docs/26 §2.1.1 "부하 미니 추이", ADR-0011 C-326):
// average active sessions in 24 steps of the global range as one line, scaled to the list's
// largest value so rows compare. A step without a sample breaks the line. The accessible name says
// the latest and the largest value.
import { useTranslation } from 'react-i18next';

import { useFormat } from '../../../i18n/format';

const WIDTH = 96;
const HEIGHT = 20;

/** The SVG path of the values (null breaks the line), scaled to `max`. */
export function sparklinePath(values: readonly (number | null | undefined)[], max: number): string {
  if (values.length === 0 || max <= 0) {
    return '';
  }
  const step = values.length > 1 ? WIDTH / (values.length - 1) : 0;
  let path = '';
  let drawing = false;
  values.forEach((v, i) => {
    if (v === null || v === undefined || !Number.isFinite(v)) {
      drawing = false;
      return;
    }
    const x = (i * step).toFixed(1);
    const y = (HEIGHT - 1 - (Math.min(v, max) / max) * (HEIGHT - 2)).toFixed(1);
    path += `${drawing ? 'L' : 'M'}${x} ${y} `;
    drawing = true;
  });
  return path.trim();
}

export function LoadSparkline({
  values,
  max,
  'data-testid': testId = 'db-load-trend',
}: {
  readonly values: readonly (number | null | undefined)[];
  /** The largest value of the list (the shared scale). */
  readonly max: number;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['dbm']);
  const format = useFormat();
  const known = values.filter(
    (v): v is number => v !== null && v !== undefined && Number.isFinite(v),
  );
  if (known.length === 0) {
    return <span className="db-muted">—</span>;
  }
  const latest = known[known.length - 1] ?? 0;
  const peak = Math.max(...known);
  return (
    <svg
      className="db-sparkline"
      width={WIDTH}
      height={HEIGHT}
      viewBox={`0 0 ${String(WIDTH)} ${String(HEIGHT)}`}
      role="img"
      aria-label={t('dbm:area.trend', {
        latest: format.number(latest, 2),
        peak: format.number(peak, 2),
      })}
      data-testid={testId}
      data-points={known.length}
    >
      <path
        d={sparklinePath(values, max > 0 ? max : peak)}
        fill="none"
        stroke="currentColor"
        strokeWidth={1.5}
      />
    </svg>
  );
}
