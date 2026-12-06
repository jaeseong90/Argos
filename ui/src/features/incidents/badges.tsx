// SPDX-License-Identifier: Apache-2.0
//
// Severity and status badges of incidents (docs/15 §9.20): the fixed severities with their meaning
// in the tooltip-free text (no title attribute: the meaning is part of the accessible name), and
// the three statuses. Colours come from the severity and status tokens.
import { useTranslation } from 'react-i18next';

import type { IncidentSeverity, IncidentStatus } from '../../api/incidents';

import { severityTone } from './model';

export function SeverityBadge({
  severity,
  withMeaning = false,
}: {
  readonly severity: IncidentSeverity;
  readonly withMeaning?: boolean;
}) {
  const { t } = useTranslation(['common', 'incidents']);
  const meaning = t(`incidents:severity.meaning.${severity}`);
  return (
    <span
      className={`incident-sev incident-sev--${severityTone(severity)}`}
      aria-label={`${severity} ${meaning}`}
      data-testid="incident-severity"
      data-severity={severity}
    >
      <span aria-hidden="true">{severity}</span>
      {withMeaning ? (
        <span className="incident-sev__meaning" aria-hidden="true">
          {meaning}
        </span>
      ) : null}
    </span>
  );
}

export function StatusBadge({ status }: { readonly status: IncidentStatus }) {
  const { t } = useTranslation(['common', 'incidents']);
  return (
    <span
      className={`incident-status incident-status--${status}`}
      data-testid="incident-status"
      data-status={status}
    >
      <span className="incident-status__dot" aria-hidden="true" />
      {t(`incidents:status.${status}`)}
    </span>
  );
}
