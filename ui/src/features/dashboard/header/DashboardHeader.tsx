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
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { STATUS_LABEL_KEYS, warnReasonKey } from '../../../components/StatusBadge';
import { useFormat } from '../../../i18n/format';
import { useClock } from '../../../state/useTimeRange';
import { StatusPill, statusTone } from '../../overview/StatusPill';
import type { DashboardModel } from '../data/model';
import { firingRows } from '../sections/sectionsModel';

import {
  appStatus,
  headerFiring,
  headerStatus,
  headerVersion,
  LAST_DEPLOY_WINDOW_MS,
  lastDeploy,
} from './headerModel';

const MINUTE = 60_000;

/** Scrolls to the instance tiles and focuses the first one that is not up (DOWN or STALE). */
function jumpToNotUp(): void {
  const section = document.getElementById('dashboard-instances');
  if (section === null) {
    return;
  }
  const tile =
    section.querySelector<HTMLElement>(
      '[data-testid="dashboard-instance-tile"][data-state="DOWN"], [data-testid="dashboard-instance-tile"][data-state="STALE"]',
    ) ?? section.querySelector<HTMLElement>('[data-testid="dashboard-instance-tile"]');
  if (typeof section.scrollIntoView === 'function') {
    section.scrollIntoView({ block: 'start' });
  }
  tile?.focus({ preventScroll: true });
}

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

  // The overview's state of the application (audit A-03); the dashboard's own instances only when
  // the instance list failed (no pill while it loads, so the word never changes under the eye).
  const status =
    instances.data !== undefined
      ? appStatus(instances.data.data, model?.instances ?? [])
      : instances.isError && model !== null
        ? headerStatus(model.instances)
        : null;
  const version = instances.data === undefined ? null : headerVersion(instances.data.data);
  const deploy = events.data === undefined ? null : lastDeploy(events.data.data);
  const firing =
    model === null || model.firing === null ? null : headerFiring(firingRows(model.firing).rows);

  // The pill says why only when the facts beside it do not: a WARN reason (clock skew, ...). The
  // instances that are not up are the "Instances 1/2 up" fact (round 3: no "1 instance not up"
  // next to it).
  let reason: ReactNode = undefined;
  if (status !== null && status.status === 'WARN' && status.warnReasons.length > 0) {
    reason = [...new Set(status.warnReasons.map((code) => t(warnReasonKey(code))))].join(', ');
  }

  const facts: ReactNode[] = [];
  if (status !== null && status.total > 0) {
    const instancesText = t('dashboard:header.instances', { up: status.up, total: status.total });
    // None up is the down tone, some not up the warning tone (round 4: "0 of 5 up" read in orange
    // like a partial outage).
    const tone =
      status.up === 0
        ? 'dashboard-header__none'
        : status.up < status.total
          ? 'dashboard-header__short'
          : undefined;
    facts.push(
      status.up < status.total ? (
        // One click to the answer (design round 5): the fact jumps to the first instance tile that
        // is not up and focuses it.
        <button
          key="instances"
          type="button"
          className={`dashboard-header__jump ${tone ?? ''}`}
          title={t('dashboard:header.showNotUp')}
          onClick={jumpToNotUp}
          data-testid="dashboard-header-instances"
          data-up={status.up}
          data-total={status.total}
        >
          {instancesText}
          <span className="visually-hidden">{` ${t('dashboard:header.showNotUp')}`}</span>
        </button>
      ) : (
        <span
          key="instances"
          className={tone}
          data-testid="dashboard-header-instances"
          data-up={status.up}
          data-total={status.total}
        >
          {instancesText}
        </span>
      ),
    );
  }
  if (version !== null) {
    facts.push(
      <span key="version" data-testid="dashboard-header-version">
        <SafeText value={version.version} peek={false} />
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

  const title =
    app === undefined ? (
      t('dashboard:page.title')
    ) : (
      <>
        <SafeText value={app.name} peek={false} />
        <span className="visually-hidden">
          {' · '}
          {t('dashboard:page.title')}
        </span>
      </>
    );

  return (
    <PageHeader
      className="dashboard-header"
      titleId="dashboard-page-title"
      title={title}
      data-testid="dashboard-header"
      meta={
        <>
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
              <StatusPill
                tone={firing.critical > 0 ? 'down' : 'warn'}
                className="dashboard-header__badge"
                label={
                  firing.critical > 0
                    ? t('dashboard:header.critical', { count: firing.critical })
                    : t('dashboard:header.warn', { count: firing.warn })
                }
              />
              {firing.top.rule === null ? null : (
                // The rule names the badge's link for assistive technology; on screen the badge
                // stands alone (the firing alerts panel lists the rules).
                <span className="visually-hidden">
                  <SafeText value={firing.top.rule} peek={false} />
                </span>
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
        </>
      }
      actions={<div className="dashboard-header__controls">{controls}</div>}
      description={t('dashboard:page.description')}
      inlineDescription
    />
  );
}
