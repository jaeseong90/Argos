// SPDX-License-Identifier: Apache-2.0
//
// Transaction kind filter (docs/15 §6.5, D-20, 05 §2.0-6): Requests / Batch / Messages, default
// Requests. Values are the docs/14 §6 kinds (C-166). When the app has no batch data the batch
// option is disabled with a tooltip. Arrow keys move between options (radio group pattern, the
// shared Segmented control).
import { useTranslation } from 'react-i18next';

import { Segmented, type SegmentedOption } from './Segmented';

import './controls.css';

export const KINDS = ['HTTP', 'BATCH', 'MESSAGE', 'ALL'] as const;
export type Kind = (typeof KINDS)[number];

export interface KindFilterProps {
  readonly value: Kind;
  readonly onChange: (kind: Kind) => void;
  /** false when the app has no batch transactions: the option is disabled with a tooltip. */
  readonly batchAvailable?: boolean;
  /** Adds the "All" option (screens that allow kind=ALL). */
  readonly showAll?: boolean;
  /** Every option disabled (a screen that does not use the kind, docs/15 §3.2). */
  readonly disabled?: boolean;
}

/** Segmented kind selector (the shared Segmented control). */
export function KindFilter({
  value,
  onChange,
  batchAvailable = true,
  showAll = false,
  disabled = false,
}: KindFilterProps) {
  const { t } = useTranslation();
  const options: SegmentedOption<Kind>[] = [
    { value: 'HTTP', label: t('component.kind.http'), 'data-testid': 'kind-filter-http' },
    {
      value: 'BATCH',
      label: t('component.kind.batch'),
      disabled: !batchAvailable,
      disabledReason: t('component.kind.batchUnavailable'),
      'data-testid': 'kind-filter-batch',
    },
    { value: 'MESSAGE', label: t('component.kind.message'), 'data-testid': 'kind-filter-message' },
  ];
  if (showAll) {
    options.push({
      value: 'ALL',
      label: t('component.kind.all'),
      'data-testid': 'kind-filter-all',
    });
  }
  return (
    <Segmented
      ariaLabel={t('component.kind.label')}
      value={value}
      options={options}
      disabled={disabled}
      onChange={onChange}
      data-testid="kind-filter"
    />
  );
}
