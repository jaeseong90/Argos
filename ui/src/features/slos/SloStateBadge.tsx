// SPDX-License-Identifier: Apache-2.0
//
// The status of an SLO (docs/15 §9.19): the status badge's dot and label colours (badges.css) by
// tone (budget spent red, at risk amber, healthy green, no data grey), the full explanation as the
// tooltip (UI text only).
import { useTranslation } from 'react-i18next';

import type { SloState } from '../../api/slos';

import { stateTone } from './model';

import '../../components/badges.css';

const TONE_CLASS = {
  critical: 'status-badge--down',
  warn: 'status-badge--stale',
  ok: 'status-badge--up',
  muted: 'status-badge--unknown',
} as const;

export function SloStateBadge({
  state,
  'data-testid': testId = 'slo-state',
}: {
  readonly state: SloState;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'slos']);
  return (
    <span
      className={`status-badge ${TONE_CLASS[stateTone(state)]}`}
      title={t(`slos:stateHint.${state}`)}
      data-state={state}
      data-testid={testId}
    >
      <span className="status-badge__dot" aria-hidden="true" />
      {t(`slos:state.${state}`)}
    </span>
  );
}
