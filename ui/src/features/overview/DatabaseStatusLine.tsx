// SPDX-License-Identifier: Apache-2.0
//
// The database line of the overview (docs/26 §2.4 "전체 현황 → DB", ADR-0011 C-326): the
// monitored databases that are critical or warning, those whose collection failed, and the longest
// blocking now with its database, linking to the Database Monitoring overview (filtered to the
// worst status when there is one). It reads the area's status (the same counts as the status band
// of `/databases`, team filter applied) every 30 seconds and shows nothing when the user sees no
// monitored database or the status cannot be read, like the network line next to it.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { useDbmFleetStatus, type DbmFleetStatus } from '../../api/dbmFleet';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useTeamFilter } from '../../state/teamFilter';

/** The tone of the line: critical databases are critical; warnings and failed collection warn. */
export function databaseLineTone(status: DbmFleetStatus): 'critical' | 'warn' | 'ok' {
  if ((status.statuses.critical ?? 0) > 0) {
    return 'critical';
  }
  return (status.statuses.warning ?? 0) > 0 || (status.statuses.collection_failed ?? 0) > 0
    ? 'warn'
    : 'ok';
}

/** Where the line links: the overview filtered to the worst status, else unfiltered. */
export function databaseLineHref(status: DbmFleetStatus): string {
  if ((status.statuses.critical ?? 0) > 0) {
    return '/databases?status=critical';
  }
  if ((status.statuses.warning ?? 0) > 0) {
    return '/databases?status=warning';
  }
  if ((status.statuses.collection_failed ?? 0) > 0) {
    return '/databases?status=collection_failed';
  }
  return '/databases';
}

export function DatabaseStatusLine() {
  const { t } = useTranslation(['common', 'overview']);
  const format = useFormat();
  const team = useTeamFilter();
  const scope = useMemo(() => (team.param === undefined ? {} : { team: team.param }), [team.param]);
  const query = useDbmFleetStatus(scope, team.ready);
  const status = query.data?.data;
  if (status === undefined || status.monitored <= 0) {
    return null;
  }
  const critical = status.statuses.critical ?? 0;
  const warning = status.statuses.warning ?? 0;
  const failed = status.statuses.collection_failed ?? 0;
  const tone = databaseLineTone(status);
  const parts: string[] = [];
  if (critical > 0) parts.push(t('overview:database.critical', { count: critical }));
  if (warning > 0) parts.push(t('overview:database.warning', { count: warning }));
  if (failed > 0) parts.push(t('overview:database.collection', { count: failed }));
  const blocking = status.longest_blocking_seconds ?? null;
  return (
    <p
      className={`overview-network overview-network--${tone} overview-database`}
      data-testid="overview-database"
      data-tone={tone}
      data-critical={critical}
      data-warning={warning}
      data-collection-failed={failed}
      data-blocking={blocking ?? undefined}
    >
      <span className="overview-network__label">{t('overview:database.label')}</span>
      <Link to={databaseLineHref(status)} data-testid="overview-database-link">
        {parts.length === 0
          ? t('overview:database.allOk', { count: status.monitored })
          : parts.join(' · ')}
      </Link>
      {blocking !== null && blocking > 0 && status.longest_blocking_entity_id !== null && (
        <>
          {' · '}
          <Link
            to={`/databases/${status.longest_blocking_entity_id}?tab=sessions`}
            data-testid="overview-database-blocking"
          >
            {t('overview:database.blocking', { time: format.duration(blocking * 1000) })}{' '}
            <SafeText value={status.longest_blocking_name} />
          </Link>
        </>
      )}
    </p>
  );
}
