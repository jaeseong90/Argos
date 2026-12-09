// SPDX-License-Identifier: Apache-2.0
//
// Wait-group mini bar (docs/21 §8 (1) "부하 미니 막대", ADR-0011 C-306): one row's average active
// sessions split by wait group, in the fixed group colours, with the total next to it. The bar is a
// picture; its accessible name lists every non-zero group, so nothing is colour-only.
import { useTranslation } from 'react-i18next';

import { useFormat } from '../../../i18n/format';

import { groupShares, WAIT_GROUPS, type WaitGroupKey } from './waitGroups';

import './dbm.css';

export interface WaitGroupBarProps {
  /** Average active sessions per group (missing groups count as zero). */
  readonly average: Readonly<Partial<Record<WaitGroupKey, number>>> | null;
  /** The largest total among the rows, so bars compare across rows (null: each bar is full). */
  readonly scaleMax?: number | null;
  readonly 'data-testid'?: string;
}

export function WaitGroupBar({
  average,
  scaleMax = null,
  'data-testid': testId,
}: WaitGroupBarProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  if (average === null) {
    return (
      <span className="dbm-muted" data-testid={testId}>
        —
      </span>
    );
  }
  const full: Record<WaitGroupKey, number> = {
    cpu: average.cpu ?? 0,
    io: average.io ?? 0,
    lock: average.lock ?? 0,
    commit_log: average.commit_log ?? 0,
    network: average.network ?? 0,
    other: average.other ?? 0,
  };
  const total = WAIT_GROUPS.reduce((sum, g) => sum + full[g], 0);
  const shares = groupShares(full);
  const scale = scaleMax !== null && scaleMax > 0 ? Math.min(1, total / scaleMax) : 1;
  const label = [
    `${t('dbm:load.total')} ${format.number(total, 2)}`,
    ...shares.map((part) => `${t(`dbm:waitGroup.${part.group}`)} ${format.number(part.value, 2)}`),
  ].join(', ');
  return (
    <span className="dbm-waitbar-cell" data-testid={testId} data-total={total}>
      <span className="dbm-waitbar" role="img" aria-label={label}>
        {shares.map((part) => (
          <span
            key={part.group}
            className={`dbm-waitbar__part dbm-wait-bg--${part.group}`}
            style={{ width: `${String(part.share * scale * 100)}%` }}
            data-group={part.group}
          />
        ))}
      </span>
      <span className="dbm-num">{format.number(total, 2)}</span>
    </span>
  );
}
