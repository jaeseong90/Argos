// SPDX-License-Identifier: Apache-2.0
//
// The share bar of the total-time column of the lists (ADR-0010 C-271): the listed total and
// the screen-reader text of a share.
import { useCallback } from 'react';
import { useTranslation } from 'react-i18next';

import { formatPercent } from '../../../utils/format';

/** The total time of the listed rows. */
export function listTotalMs(rows: readonly { readonly sum_ms: number }[]): number {
  return rows.reduce((total, row) => total + (Number.isFinite(row.sum_ms) ? row.sum_ms : 0), 0);
}

/** "58% of the listed total time" for a share (0..1). */
export function useShareText(): (share: number) => string {
  const { t, i18n } = useTranslation(['common', 'stats']);
  const locale = i18n.resolvedLanguage ?? 'en';
  return useCallback(
    (share: number) => t('stats:share.ofTotal', { share: formatPercent(share, locale, 0) }),
    [t, locale],
  );
}
