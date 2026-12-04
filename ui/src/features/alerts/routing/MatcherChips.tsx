// SPDX-License-Identifier: Apache-2.0
//
// Read-only conditions of a policy or an inhibition rule: one chip per matcher, `label op value`
// (values of `in` joined). Labels and values are entered text and render through SafeText.
import { useTranslation } from 'react-i18next';

import type { AlertLabelMatcher } from '../../../api/alertRouting';
import { SafeText } from '../../../components/SafeText';

import { useRoutingLabels } from './useRoutingLabels';

export interface MatcherChipsProps {
  readonly matchers: readonly AlertLabelMatcher[];
  /** Text when there is no matcher (a policy without conditions matches everything). */
  readonly emptyText?: string;
  readonly 'data-testid'?: string;
}

export function MatcherChips({ matchers, emptyText, 'data-testid': testId }: MatcherChipsProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const labels = useRoutingLabels();
  if (matchers.length === 0) {
    return (
      <span className="alerts-muted" data-testid={testId}>
        {emptyText ?? t('alerts:routing.policies.matchAll')}
      </span>
    );
  }
  return (
    <span className="routing-chips" data-testid={testId}>
      {matchers.map((m, index) => (
        <span
          key={index}
          className="routing-chip"
          data-op={m.op}
          title={labels.op(m.op)}
          data-testid="routing-matcher-chip"
        >
          <SafeText value={m.label} mono />
          <span className="routing-chip__op">{m.op}</span>
          {m.op === 'in' ? (
            <span className="routing-chip__values">
              {(m.values ?? []).map((value, i) => (
                <SafeText key={i} value={value} mono />
              ))}
            </span>
          ) : m.value === null ? null : (
            <SafeText value={m.value} mono />
          )}
        </span>
      ))}
    </span>
  );
}
