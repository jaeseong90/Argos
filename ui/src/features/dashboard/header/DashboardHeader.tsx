// SPDX-License-Identifier: Apache-2.0
//
// Header of the application dashboard (docs/15 §9.13 "머리"): the application name as the screen
// title, the status pill with its reason, instances up of total, the running version and the last
// deploy, the firing alerts as a severity badge with the top rule (opens that alert), and on the
// right the page's own controls (delta basis, baseline). Facts come from headerModel.ts; a fact the
// server cannot give (no instance yet, no deploy in 30 days, a failed side request) is left out or
// says so, never invented. Names, versions and rule names are collected or user-entered strings
// (SafeText, never in a title attribute).
import { useQuery } from '@tanstack/react-query';
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { listApps } from '../../../api/apps';
import { useInstanceEvents, useInstances } from '../../../api/instances';
import { queryKeys } from '../../../api/queryKeys';
import { SafeText } from '../../../components/SafeText';
import { warnReasonKey } from '../../../components/StatusBadge';
import { useFormat } from '../../../i18n/format';
import { useClock } from '../../../state/useTimeRange';
import { StatusPill, statusTone } from '../../overview/StatusPill';
import type { DashboardModel } from '../data/model';
import { firingRows } from '../sections/sectionsModel';

import {
  headerFiring,
  headerStatus,
  headerVersion,
  LAST_DEPLOY_WINDOW_MS,
  lastDeploy,
} from './headerModel';

const MINUTE = 60_000;

const STATUS_LABEL_KEYS = {
  UP: 'dashboard:header.status.up',
  WARN: 'dashboard:header.status.warn',
  DOWN: 'dashboard:header.status.down',
  STALE: 'dashboard:header.status.stale',
  UNKNOWN: 'dashboard:header.status.unknown',
} as const;

export interface DashboardHeaderProps {
  readonly appId: number | null;
  /** The dashboard model (instances and firing), null while the first answer loads. */
  readonly model: DashboardModel | null;
  /** The alert history of the app, optionally one alert (the firing badge's link). */
  readonly historyHref: (alertId: string | null) => string;
  /** The page's controls (delta basis and baseline segments), on the right. */
  readonly controls: ReactNode;
}

export function DashboardHeader({ appId, model, historyHref, controls }: DashboardHeaderProps) {
  const { t } = useTranslation(['common', 'dashboard']);
  const format = useFormat();
  const clock = useClock(MINUTE);

  // The application's name from the shell's cached list (no request of its own).
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const app = appId === null ? undefined : apps.data?.data.find((a) => a.app_id === appId);

  const instances = useInstances(appId);
  const deployTo = Math.ceil(clock / MINUTE) * MINUTE;
  const deployRange = useMemo(
    () => ({ from: deployTo - LAST_DEPLOY_WINDOW_MS, to: deployTo }),
    [deployTo],
  );
  const events = useInstanceEvents(appId, deployRange);

  const status = model === null ? null : headerStatus(model.instances);
  const version = instances.data === undefined ? null : headerVersion(instances.data.data);
  const deploy = events.data === undefined ? null : lastDeploy(events.data.data);
  const firing =
    model === null || model.firing === null ? null : headerFiring(firingRows(model.firing).rows);

  let reason: ReactNode = undefined;
  if (status !== null && status.status === 'WARN' && status.warnReasons.length > 0) {
    reason = [...new Set(status.warnReasons.map((code) => t(warnReasonKey(code))))].join(', ');
  } else if (status !== null && status.notUp > 0 && status.status !== 'UP') {
    reason = t('dashboard:header.notUp', { count: status.notUp });
  }

  const facts: ReactNode[] = [];
  if (status !== null) {
    facts.push(
      <span
        key="instances"
        className={status.up < status.total ? 'dashboard-header__short' : undefined}
        data-testid="dashboard-header-instances"
        data-up={status.up}
        data-total={status.total}
      >
        {t('dashboard:header.instances', { up: status.up, total: status.total })}
      </span>,
    );
  }
  if (version !== null) {
    facts.push(
      <span key="version" data-testid="dashboard-header-version">
        <SafeText value={version.version} showTitle={false} />
        {version.others > 0
          ? ` ${t('dashboard:header.otherVersions', { count: version.others })}`
          : null}
      </span>,
    );
  }
  if (deploy !== null) {
    facts.push(
      <span
        key="deploy"
        data-testid="dashboard-header-deploy"
        data-value={new Date(deploy.ts).toISOString()}
      >
        <time
          dateTime={new Date(deploy.ts).toISOString()}
          title={format.dateTimeWithOffset(deploy.ts)}
        >
          {t('dashboard:header.deployed', { time: format.relative(deploy.ts, clock) })}
        </time>
      </span>,
    );
  } else if (events.data !== undefined) {
    facts.push(
      <span key="deploy" data-testid="dashboard-header-deploy" data-value="null">
        {t('dashboard:header.noDeploy')}
      </span>,
    );
  }

  return (
    <header className="dashboard-header" data-testid="dashboard-header">
      <div className="dashboard-header__main">
        <h1 id="dashboard-page-title" className="dashboard-header__title">
          {app === undefined ? (
            t('dashboard:page.title')
          ) : (
            <>
              <SafeText value={app.name} showTitle={false} />
              <span className="visually-hidden">
                {' · '}
                {t('dashboard:page.title')}
              </span>
            </>
          )}
        </h1>
        {status === null ? null : (
          <StatusPill
            tone={statusTone(status.status)}
            label={t(STATUS_LABEL_KEYS[status.status])}
            reason={reason}
            data-testid="dashboard-header-status"
            data-value={status.status}
          />
        )}
        {firing !== null && firing.top !== null ? (
          <Link
            to={historyHref(firing.top.id)}
            className="dashboard-header__firing"
            data-testid="dashboard-header-firing"
            data-critical={firing.critical}
            data-warn={firing.warn}
          >
            <span
              className={`dashboard-header__badge dashboard-header__badge--${firing.critical > 0 ? 'critical' : 'warn'}`}
            >
              {firing.critical > 0
                ? t('dashboard:header.critical', { count: firing.critical })
                : t('dashboard:header.warn', { count: firing.warn })}
            </span>
            {firing.top.rule === null ? null : (
              <SafeText
                value={firing.top.rule}
                showTitle={false}
                className="dashboard-header__rule"
              />
            )}
          </Link>
        ) : null}
        {facts.length === 0 ? null : (
          <span className="dashboard-header__facts">
            {facts.map((fact, index) => (
              <span key={index} className="dashboard-header__fact">
                {index > 0 ? (
                  <span className="dashboard-header__sep" aria-hidden="true">
                    ·
                  </span>
                ) : null}
                {fact}
              </span>
            ))}
          </span>
        )}
      </div>
      <div className="dashboard-header__controls">{controls}</div>
    </header>
  );
}
