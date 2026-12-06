// SPDX-License-Identifier: Apache-2.0
//
// "Declare incident" as a row action of the alert history (docs/15 §9.20, ADR-0010 C-285 (8)): the
// "⋯" menu item of an alert row and the dialog it opens, prefilled from that alert. Operators and
// administrators only; for anybody else `item` answers null and nothing is added.
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { RowAction } from '../../components/RowActions';
import { useCan } from '../../state/permissions';

import { DeclareIncidentDialog, type DeclareFromAlert } from './DeclareIncidentButton';

export interface DeclareIncidentAction {
  /** The menu item of an alert row, or null when the user may not declare. */
  readonly item: (alert: DeclareFromAlert) => RowAction | null;
  /** The dialog while one is open (render it once in the page). */
  readonly dialog: ReactNode;
}

export function useDeclareIncidentAction(): DeclareIncidentAction {
  const { t } = useTranslation(['common', 'incidents']);
  const allowed = useCan('incidents.manage');
  const [from, setFrom] = useState<DeclareFromAlert | null>(null);
  return {
    item: (alert) =>
      allowed
        ? {
            label: t('incidents:declare.button'),
            onClick: () => {
              setFrom(alert);
            },
            'data-testid': 'alerts-action-declare-incident',
          }
        : null,
    dialog:
      from === null ? null : (
        <DeclareIncidentDialog
          key={from.eventId}
          alert={from}
          onClose={() => {
            setFrom(null);
          }}
        />
      ),
  };
}

/**
 * The declaration prefill of an alert event (a history row or a pinned active alert): its id, the
 * rule's name (shown as text and as the default title), its severity and application.
 */
export function declareFromAlert(event: {
  readonly event_id: string;
  readonly rule: { readonly name: string };
  readonly severity: string | null;
  readonly app: { readonly id: number } | null;
}): DeclareFromAlert {
  return {
    eventId: event.event_id,
    ruleName: event.rule.name,
    severity: event.severity,
    appId: event.app?.id ?? null,
  };
}
