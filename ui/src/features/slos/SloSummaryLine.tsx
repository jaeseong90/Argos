// SPDX-License-Identifier: Apache-2.0
//
// The SLO line of the application dashboard (docs/15 §9.3, ADR-0010 C-285 (9)): the application's
// SLOs counted by status (budget spent, at risk, healthy, no data; zero counts left out) and a link
// to the SLO list filtered to the application. One quiet line: it never pushes the dashboard's
// charts below the fold. Nothing but UI text and numbers.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { SLO_STATES, useSlos } from '../../api/slos';

import { countByState, stateTone } from './model';

import './slos.css';

export function SloSummaryLine({ appId }: { readonly appId: number }) {
  const { t } = useTranslation(['common', 'slos']);
  const list = useSlos({ app: appId });
  const href = `/slos?app=${String(appId)}`;
  if (list.isPending) {
    return null;
  }
  if (list.isError) {
    return (
      <p className="slo-summary slo-muted" data-testid="slo-summary">
        {t('slos:summary.loadFailed')}
      </p>
    );
  }
  const rows = list.data.data;
  const counts = countByState(rows);
  return (
    <p className="slo-summary" data-testid="slo-summary">
      <span className="slo-summary__label">{t('slos:summary.label')}</span>
      {rows.length === 0 ? (
        <span className="slo-muted" data-testid="slo-summary-none">
          {t('slos:summary.none')}
        </span>
      ) : (
        SLO_STATES.filter((state) => counts[state] > 0).map((state) => (
          <span
            key={state}
            className={`slo-summary__count slo-summary__count--${stateTone(state)}`}
            data-testid={`slo-summary-${state}`}
          >
            {t('slos:summary.count', { count: counts[state], state: t(`slos:state.${state}`) })}
          </span>
        ))
      )}
      <Link to={href} className="slo-summary__link" data-testid="slo-summary-link">
        {t('slos:summary.open')}
      </Link>
    </p>
  );
}
