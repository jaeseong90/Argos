// SPDX-License-Identifier: Apache-2.0
//
// Dependencies of the service hub (docs/15 §9.13 오른쪽 열): who calls the service and what it
// calls. Callers per service are not recorded by the API (traces give application-to-application
// edges only, on the application map), so that part says so and links to the map. Callees: the
// databases of the service's SQL statements (JDBC targets from the SQL list) and the outgoing call
// hosts (a sample of profiled transactions), each with what is known about it and its problem
// badges. A time share is shown only where it is exact: for the only database (SQL time share) or
// the only host (external time share) of the service. Failures are coloured by their rate (1 % /
// 5 %, like every error rate), never by their count, and every error figure reads the same way:
// "Errors <rate> (<count>)". The first five dependencies are listed, the rest behind "Show all"
// (round 3 review P2). Names are collected strings (SafeText).
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { DbTargetName } from '../../../../components/DbTargetName';
import { SafeLink } from '../../../../components/SafeLink';
import { SafeText } from '../../../../components/SafeText';
import { useFormat } from '../../../../i18n/format';
import { formatPercent } from '../../../../utils/format';

import type { DatabaseDependency, DependencyFlag, HostDependency } from './hubModel';

export interface DependenciesProps {
  readonly databases: readonly DatabaseDependency[];
  readonly hosts: readonly HostDependency[];
  /** The SQL list that names the databases is still loading. */
  readonly loadingDatabases: boolean;
  readonly mapHref: string;
  readonly databaseHref: (dbId: string) => string;
  readonly hostHref: (hostId: string) => string;
}

function Flag({ flag }: { readonly flag: DependencyFlag }) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  switch (flag.kind) {
    case 'errors':
      // Red or orange only when the error rate signals a problem; a few failures among many
      // executions are a muted fact.
      return (
        <span
          className={`hub-flag hub-flag--${flag.tone === 'neutral' ? 'muted' : flag.tone}`}
          data-flag="errors"
          data-tone={flag.tone}
        >
          {flag.rate === null
            ? t('stats:hub.deps.flagErrors', { value: format.number(flag.count) })
            : t('stats:hub.deps.flagErrorsRate', {
                value: format.number(flag.count),
                rate: formatPercent(flag.rate, format.locale),
              })}
        </span>
      );
    case 'slowSql':
      return (
        <span className="hub-flag hub-flag--warn" data-flag="slow-sql">
          {t('stats:hub.deps.flagSlowSql', { value: format.duration(flag.avgMs) })}
        </span>
      );
    case 'errorRate':
      return (
        <span
          className={`hub-flag hub-flag--${flag.tone === 'down' ? 'down' : 'warn'}`}
          data-flag="error-rate"
        >
          {flag.count === null
            ? t('stats:hub.deps.flagErrorRate', { value: formatPercent(flag.rate, format.locale) })
            : t('stats:hub.deps.flagErrorsRate', {
                value: format.number(flag.count),
                rate: formatPercent(flag.rate, format.locale),
              })}
        </span>
      );
    case 'slowCalls':
      return (
        <span className="hub-flag hub-flag--warn" data-flag="slow-calls">
          {t('stats:hub.deps.flagSlowCalls', { value: format.duration(flag.avgMs) })}
        </span>
      );
  }
}

/** Dependencies listed before "Show all". */
export const DEPENDENCIES_SHOWN = 5;

export function Dependencies({
  databases,
  hosts,
  loadingDatabases,
  mapHref,
  databaseHref,
  hostHref,
}: DependenciesProps) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  const navigate = useNavigate();
  const onNavigate = (path: string): void => {
    void navigate(path);
  };
  const share = (value: number): string => formatPercent(value, format.locale);
  const [showAll, setShowAll] = useState(false);
  const items: { readonly key: string; readonly node: ReactNode }[] = [
    ...databases.map((db) => ({
      key: `db-${db.dbId}`,
      node: (
        <SafeLink
          href={databaseHref(db.dbId)}
          onNavigate={onNavigate}
          className="hub-dep"
          data-testid="service-hub-dep-db"
        >
          <span className="hub-dep__head">
            <span className="hub-dep__name">
              <DbTargetName db={db.db} />
            </span>
            <span className="hub-dep__kind">
              <SafeText value={db.db.vendor ?? t('stats:hub.deps.database')} />
            </span>
          </span>
          <span className="hub-dep__facts">
            <span data-value={db.timeShare === null ? '' : String(db.timeShare)}>
              {db.timeShare === null
                ? t('stats:hub.deps.statements', { count: db.statements })
                : t('stats:hub.deps.sqlTime', { value: share(db.timeShare) })}
            </span>
            {db.flags.map((flag) => (
              <Flag key={flag.kind} flag={flag} />
            ))}
          </span>
        </SafeLink>
      ),
    })),
    ...hosts.map((host) => ({
      key: `host-${host.hostId}`,
      node: (
        <SafeLink
          href={hostHref(host.hostId)}
          onNavigate={onNavigate}
          className="hub-dep"
          data-testid="service-hub-dep-host"
        >
          <span className="hub-dep__head">
            <span className="hub-dep__name">
              <SafeText value={host.name ?? host.hostId} mono />
            </span>
            <span className="hub-dep__kind">{t('stats:hub.deps.host')}</span>
          </span>
          <span className="hub-dep__facts">
            <span data-value={host.timeShare === null ? '' : String(host.timeShare)}>
              {host.timeShare === null
                ? t('stats:hub.deps.calls', { value: format.number(host.calls) })
                : t('stats:hub.deps.extTime', { value: share(host.timeShare) })}
            </span>
            {host.flags.map((flag) => (
              <Flag key={flag.kind} flag={flag} />
            ))}
          </span>
        </SafeLink>
      ),
    })),
  ];
  const shown = showAll ? items : items.slice(0, DEPENDENCIES_SHOWN);
  return (
    <aside
      className="hub-card hub-deps"
      aria-labelledby="service-hub-deps-title"
      data-testid="service-hub-deps"
    >
      <h2 id="service-hub-deps-title" className="hub-card__title">
        {t('stats:hub.deps.title')}
      </h2>
      <p className="hub-deps__label">{t('stats:hub.deps.callers')}</p>
      <p className="hub-muted" data-testid="service-hub-callers">
        {t('stats:hub.deps.callersNone')}{' '}
        <SafeLink href={mapHref} onNavigate={onNavigate} data-testid="service-hub-map-link">
          {t('stats:hub.deps.openMap')}
        </SafeLink>
      </p>
      <p className="hub-deps__label">{t('stats:hub.deps.callees')}</p>
      {loadingDatabases && databases.length === 0 ? (
        <span className="hub-skeleton__bar hub-skeleton__bar--row" aria-hidden="true" />
      ) : null}
      {databases.length === 0 && hosts.length === 0 && !loadingDatabases ? (
        <p className="hub-muted" data-testid="service-hub-callees-empty">
          {t('stats:hub.deps.calleesNone')}
        </p>
      ) : (
        <>
          <ul className="hub-deps__list">
            {shown.map((item) => (
              <li key={item.key}>{item.node}</li>
            ))}
          </ul>
          {items.length > DEPENDENCIES_SHOWN ? (
            <button
              type="button"
              className="hub-deps__more"
              aria-expanded={showAll}
              onClick={() => {
                setShowAll((value) => !value);
              }}
              data-testid="service-hub-deps-more"
            >
              {showAll
                ? t('stats:hub.deps.showFewer')
                : t('stats:hub.deps.showAll', { count: items.length })}
            </button>
          ) : null}
        </>
      )}
    </aside>
  );
}
