// SPDX-License-Identifier: Apache-2.0
//
// Status summary of the overview header (docs/15 §9.13 "머리 줄에 상태 요약 알약"): applications,
// up, warning, down, suspected down (stale) and busy applications, and instances up of total, over the
// rows on screen (the same environment and group filter). A status pill takes its tone only when
// its count is above 0 (colour for signals only, docs/15 §13.1); an unknown status is listed only
// when some application has one. Each pill keeps its number in `data-value` for tests.
import { useTranslation } from 'react-i18next';

import { STATUS_LABEL_KEYS } from '../../components/StatusBadge';
import { useFormat } from '../../i18n/format';

import type { StatusSummary as Summary } from './model';
import { StatusPill, type PillTone } from './StatusPill';

export interface StatusSummaryProps {
  readonly summary: Summary;
  readonly className?: string;
}

interface PillSpec {
  readonly id: 'apps' | 'up' | 'warn' | 'down' | 'stale' | 'busy' | 'unknown' | 'instances';
  readonly tone: PillTone;
  readonly label: string;
  readonly value: string;
  readonly count: string;
}

export function StatusSummary({ summary, className }: StatusSummaryProps) {
  const { t } = useTranslation(['common', 'overview']);
  const format = useFormat();
  const toned = (count: number, tone: PillTone): PillTone => (count > 0 ? tone : 'neutral');
  const status = (
    id: 'up' | 'warn' | 'down' | 'stale' | 'busy' | 'unknown',
    count: number,
    label: string,
  ): PillSpec => ({
    id,
    tone: toned(count, id),
    label,
    value: String(count),
    count: format.number(count),
  });
  const pills: PillSpec[] = [
    {
      id: 'apps',
      tone: 'neutral',
      label: t('overview:summary.apps'),
      value: String(summary.apps),
      count: format.number(summary.apps),
    },
    status('up', summary.up, t(STATUS_LABEL_KEYS.UP)),
    status('warn', summary.warn, t(STATUS_LABEL_KEYS.WARN)),
    status('down', summary.down, t(STATUS_LABEL_KEYS.DOWN)),
    status('stale', summary.stale, t(STATUS_LABEL_KEYS.STALE)),
    // ADR-0011 C-321: listed when some application is BUSY (like unknown), so the usual header
    // keeps its pills.
    ...(summary.busy > 0 ? [status('busy', summary.busy, t(STATUS_LABEL_KEYS.BUSY))] : []),
    ...(summary.unknown > 0
      ? [status('unknown', summary.unknown, t(STATUS_LABEL_KEYS.UNKNOWN))]
      : []),
    {
      id: 'instances',
      tone: summary.instancesUp < summary.instancesTotal ? 'warn' : 'neutral',
      label: t('overview:summary.instances'),
      value: `${String(summary.instancesUp)}/${String(summary.instancesTotal)}`,
      count: t('overview:summary.instancesCount', {
        up: summary.instancesUp,
        total: summary.instancesTotal,
      }),
    },
  ];
  return (
    <ul
      className={`overview-summary${className === undefined ? '' : ` ${className}`}`}
      aria-label={t('overview:summary.label')}
      data-testid="overview-summary"
    >
      {pills.map((pill) => (
        <li key={pill.id} className="overview-summary__item">
          <StatusPill
            tone={pill.tone}
            dot={pill.id !== 'apps' && pill.id !== 'instances'}
            className="status-pill--count"
            label={
              <>
                {pill.label} <span className="overview-summary__count">{pill.count}</span>
              </>
            }
            data-testid={`overview-summary-${pill.id}`}
            data-value={pill.value}
          />
        </li>
      ))}
    </ul>
  );
}
