// SPDX-License-Identifier: Apache-2.0
//
// The open incidents of the top bar (docs/15 §3.2, ADR-0010 C-285 (8)): a red count of the active
// incidents the viewer may see (stable ones are counted in the label, not in the bubble), linking
// to /incidents. No team filter: a filtered view never hides an outage. Hidden when there is none
// open, or when the API is missing or refused. Its texts are the shell's (bundled) catalog.
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { isApiError } from '../../api/errors';
import { getOpenIncidentCount, incidentKeys } from '../../api/incidents';

import './badge.css';

export function IncidentsBadge() {
  const { t } = useTranslation(['common', 'shell']);
  const query = useQuery({
    queryKey: incidentKeys.openCount(),
    queryFn: ({ signal }) => getOpenIncidentCount(signal),
    refetchInterval: 30_000,
    staleTime: 10_000,
  });
  if (
    query.isError &&
    isApiError(query.error) &&
    (query.error.status === 404 || query.error.status === 403)
  ) {
    return null;
  }
  const active = query.data?.active ?? 0;
  const stable = query.data?.stable ?? 0;
  if (active + stable === 0) {
    return null;
  }
  const label = t('shell:topbar.incidents.count', { count: active, stable });
  return (
    <Link
      to="/incidents"
      className={active > 0 ? 'incidents-badge incidents-badge--active' : 'incidents-badge'}
      aria-label={label}
      data-testid="incidents-badge"
      data-active={active}
      data-stable={stable}
    >
      <span className="incidents-badge__label">{t('shell:topbar.incidents.label')}</span>
      <span className="incidents-badge__count">{active > 0 ? active : stable}</span>
    </Link>
  );
}
