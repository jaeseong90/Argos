// SPDX-License-Identifier: Apache-2.0
//
// The instance header (05 §2.7-1, docs/15 §9.8): state (F-S28) with the WARN reasons the header can
// tell, application and environment, application version, agent version with the old/unsupported
// warning, JVM, OS, host, PID, cgroup, start time, uptime, restarts in the selected range, clock
// skew, drops (24 h), modules disabled by the agent, IP capture mode and virtual-thread mode, then
// the four links of 05 §2.7-6, plus the newest JVM crash (C-282 (2)). A value the API does not have
// is the D-23 dash, never 0; every collected string renders through SafeText (SEC-60). Each item is
// `instance-meta-<key>` for tests.
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { Instance, InstanceEvent } from '../../../api/instances';
import { Card } from '../../../components/Card';
import { Hint } from '../../../components/Hint';
import { PageHeader } from '../../../components/PageHeader';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { StatusBadge } from '../../../components/StatusBadge';
import { ValueText } from '../../../components/ValueText';
import { useFormat } from '../../../i18n/format';
import { MISSING_DASH } from '../../../utils/missing';
import {
  configHistoryUrl,
  instanceActiveUrl,
  instanceAlertsUrl,
  instanceXLogUrl,
  type CarriedState,
} from '../links';

import {
  clockSkewWarns,
  compatOf,
  ipModeOf,
  restartCount,
  uptimeMs,
  virtualThreadMode,
  warnReasons,
} from './model';

export interface InstanceHeaderProps {
  readonly instance: Instance;
  /** Deploy/start/stop/config events of the selected range (null while loading). */
  readonly events: readonly InstanceEvent[] | null;
  /** True when the server cut the event list (1,000 rows): the restart count is a lower bound. */
  readonly eventsTruncated: boolean;
  readonly now: number;
  readonly current: CarriedState;
  /**
   * The newest JVM crash report of the instance: its epoch ms, null when it has none, undefined
   * while the list is loading or not readable.
   */
  readonly lastCrashMs?: number | null;
  /** Opens the crashes tab (the "Last crash" fact links there). */
  readonly onOpenCrashes?: () => void;
}

interface ItemProps {
  readonly id: string;
  readonly label: string;
  readonly value?: string | number | null;
  /** A value that needs attention (warning colour; the reason is said in the title row). */
  readonly warn?: boolean;
  readonly children: ReactNode;
}

function Item({ id, label, value, warn = false, children }: ItemProps) {
  return (
    <div
      className={
        warn ? 'instance-header__item instance-header__item--warn' : 'instance-header__item'
      }
      data-testid={`instance-meta-${id}`}
      data-value={value === null || value === undefined ? undefined : String(value)}
      data-missing={value === null ? 'true' : undefined}
    >
      <dt className="instance-header__label">{label}</dt>
      <dd className="instance-header__value">{children}</dd>
    </div>
  );
}

function Missing() {
  const { t } = useTranslation();
  return (
    <span className="value-text value-text--missing" title={t('component.missing.noData')}>
      {MISSING_DASH}
    </span>
  );
}

/**
 * The instance header (O-01, readability audit, ADR-0010 C-283): the name with the state and, next
 * to it, what needs attention (old agent, clock offset, drops, disabled modules) as short pills
 * whose hint explains them; then the facts as label-value pairs in rows of four (two rows less
 * than the stacked grid, so the tabs start in the first screen at 1366×768); then the links.
 */
export function InstanceHeader({
  instance,
  events,
  eventsTruncated,
  now,
  current,
  lastCrashMs,
  onOpenCrashes,
}: InstanceHeaderProps) {
  const { t } = useTranslation(['common', 'instance']);
  const format = useFormat();
  const navigate = useNavigate();
  const go = (path: string): void => {
    void navigate(path);
  };
  const compat = compatOf(instance);
  const ipMode = ipModeOf(instance);
  const vt = virtualThreadMode(instance);
  const uptime = uptimeMs(instance, now);
  const restarts = restartCount(events, instance);
  const startedAt = instance.started_at === null ? null : Date.parse(instance.started_at);
  const skewWarn = clockSkewWarns(instance.clock_skew_ms);
  const modules = instance.modules_disabled;
  const drops = instance.drops_24h;
  const appId = instance.app.app_id;
  const id = instance.instance_id;

  const ipLabel =
    ipMode === 'full'
      ? t('instance:header.ipMode.full')
      : ipMode === 'masked'
        ? t('instance:header.ipMode.masked')
        : ipMode === 'off'
          ? t('instance:header.ipMode.off')
          : null;
  const vtLabel =
    vt === 'on'
      ? t('instance:header.virtualThreads.on')
      : vt === 'off'
        ? t('instance:header.virtualThreads.off')
        : null;

  return (
    <div className="instance-header" data-testid="instance-header">
      <PageHeader
        titleId="instance-title"
        className="instance-header__title-row"
        title={<SafeText value={instance.name} data-testid="instance-name" />}
        meta={
          <>
            <StatusBadge
              status={instance.state}
              warnReasons={warnReasons(instance)}
              cause={instance.state_cause ?? null}
              since={instance.state_since ?? null}
              liveness={instance.liveness ?? null}
              data-testid="instance-meta-state"
            />
            {compat === 'old' || compat === 'unsupported' ? (
              <span
                className={`instance-pill instance-pill--${compat === 'old' ? 'warn' : 'error'}`}
                role="note"
                data-testid="instance-compat-warning"
                data-compat={compat}
              >
                {compat === 'old'
                  ? t('instance:header.compat.old')
                  : t('instance:header.compat.unsupported')}
              </span>
            ) : null}
            {skewWarn ? (
              <Hint title={t('instance:header.clockSkewWarn')}>
                <span
                  className="instance-pill instance-pill--warn"
                  role="note"
                  data-testid="instance-clock-skew-warning"
                >
                  {t('instance:header.clockSkewPill', {
                    value: format.duration(Math.abs(instance.clock_skew_ms ?? 0)),
                  })}
                  <span className="visually-hidden"> {t('instance:header.clockSkewWarn')}</span>
                </span>
              </Hint>
            ) : null}
            {drops !== null && drops > 0 ? (
              <span
                className="instance-pill instance-pill--warn"
                role="note"
                data-testid="instance-drops-warning"
              >
                {t('instance:header.dropsPill', { count: drops })}
              </span>
            ) : null}
            {modules !== null && modules.length > 0 ? (
              <span
                className="instance-pill instance-pill--warn"
                role="note"
                data-testid="instance-modules-warning"
              >
                {t('instance:header.modulesPill', { count: modules.length })}
              </span>
            ) : null}
            <span
              className={`instance-badge instance-badge--ip-${ipMode ?? 'unknown'}`}
              data-testid="instance-meta-ip-mode"
              data-value={ipMode ?? undefined}
              data-missing={ipMode === null ? 'true' : undefined}
            >
              {t('instance:header.ipMode.label')} {ipLabel === null ? <Missing /> : ipLabel}
            </span>
            <span
              className={`instance-badge instance-badge--vt-${vt ?? 'unknown'}`}
              data-testid="instance-meta-virtual-threads"
              data-value={vt ?? undefined}
              data-missing={vt === null ? 'true' : undefined}
            >
              {t('instance:header.virtualThreads.label')} {vtLabel === null ? <Missing /> : vtLabel}
            </span>
          </>
        }
        description={t('instance:page.description')}
      />
      <Card className="instance-header__card" aria-label={t('instance:header.label')}>
        <dl className="instance-header__grid">
          <Item id="version" label={t('instance:header.version')}>
            <SafeText value={instance.version} />
          </Item>
          <Item id="agent-version" label={t('instance:header.agentVersion')} value={compat}>
            <SafeText value={instance.agent_version} />
          </Item>
          <Item id="jvm" label={t('instance:header.jvm')}>
            {instance.jvm_version === null && instance.jvm_vendor === null ? (
              <Missing />
            ) : (
              <span className="instance-header__line">
                <SafeText value={instance.jvm_version} />
                <span className="instance-header__muted">
                  <SafeText value={instance.jvm_vendor} />
                </span>
              </span>
            )}
          </Item>
          <Item id="host" label={t('instance:header.host')}>
            <SafeText value={instance.host} />
          </Item>
          <Item
            id="started-at"
            label={t('instance:header.startedAt')}
            value={startedAt !== null && Number.isFinite(startedAt) ? startedAt : null}
          >
            {startedAt === null || !Number.isFinite(startedAt) ? (
              <Missing />
            ) : (
              <time
                dateTime={instance.started_at ?? undefined}
                title={format.dateTimeWithOffset(startedAt)}
              >
                {format.dateTime(startedAt)}
              </time>
            )}
          </Item>
          <Item id="uptime" label={t('instance:header.uptime')} value={uptime}>
            {uptime === null ? <Missing /> : format.duration(uptime)}
          </Item>
          <Item
            id="restarts"
            label={t('instance:header.restarts')}
            value={restarts}
            warn={restarts !== null && restarts > 0}
          >
            {restarts === null ? (
              <Missing />
            ) : (
              <span title={t('instance:header.restartsHint')}>
                {eventsTruncated
                  ? t('instance:header.atLeast', { count: restarts })
                  : format.number(restarts)}
              </span>
            )}
          </Item>
          <Item
            id="last-crash"
            label={t('instance:header.lastCrash')}
            value={lastCrashMs ?? undefined}
            warn={lastCrashMs !== null && lastCrashMs !== undefined}
          >
            {lastCrashMs === undefined ? (
              <Missing />
            ) : lastCrashMs === null ? (
              <span className="instance-header__muted">{t('instance:header.noCrash')}</span>
            ) : onOpenCrashes === undefined ? (
              <time dateTime={new Date(lastCrashMs).toISOString()}>
                {format.relative(lastCrashMs, now)}
              </time>
            ) : (
              <button
                type="button"
                className="instance-link-button"
                onClick={onOpenCrashes}
                title={format.dateTimeWithOffset(lastCrashMs)}
                data-testid="instance-last-crash-open"
              >
                {format.relative(lastCrashMs, now)}
              </button>
            )}
          </Item>
          <Item id="pid" label={t('instance:header.pid')} value={instance.pid}>
            {instance.pid === null ? <Missing /> : String(instance.pid)}
          </Item>
          <Item id="os" label={t('instance:header.os')}>
            <SafeText value={instance.os} />
          </Item>
          <Item id="cgroup" label={t('instance:header.cgroup')}>
            <SafeText value={instance.cgroup} />
          </Item>
          <Item id="app" label={t('instance:header.app')} value={appId}>
            <span className="instance-header__line">
              <SafeText value={instance.app.name} />
              <span className="instance-header__env">
                <SafeText value={instance.app.env} data-testid="instance-meta-env" />
              </span>
            </span>
          </Item>
          <Item
            id="clock-skew"
            label={t('common:term.clockSkew')}
            value={instance.clock_skew_ms}
            warn={skewWarn}
          >
            <ValueText value={instance.clock_skew_ms} unit="ms" />
          </Item>
          <Item
            id="drops"
            label={t('instance:header.drops')}
            value={drops}
            warn={drops !== null && drops > 0}
          >
            <ValueText value={drops} unit="count" />
          </Item>
          <Item
            id="modules-disabled"
            label={t('instance:header.modulesDisabled')}
            value={modules === null ? null : modules.length}
            warn={modules !== null && modules.length > 0}
          >
            {modules === null ? (
              <Missing />
            ) : modules.length === 0 ? (
              t('instance:header.modulesNone')
            ) : (
              <ul className="instance-header__modules" data-testid="instance-modules-disabled">
                {modules.map((name) => (
                  <li key={name}>
                    <SafeText value={name} mono />
                  </li>
                ))}
              </ul>
            )}
          </Item>
        </dl>
        <nav className="instance-header__links" aria-label={t('instance:links.label')}>
          <span className="instance-header__links-label" aria-hidden="true">
            {t('instance:links.label')}
          </span>
          <SafeLink
            href={instanceXLogUrl(appId, id, current)}
            onNavigate={go}
            data-testid="instance-link-xlog"
          >
            {t('instance:links.xlog')}
          </SafeLink>
          <SafeLink
            href={instanceActiveUrl(appId, id, current)}
            onNavigate={go}
            data-testid="instance-link-active"
          >
            {t('instance:links.active')}
          </SafeLink>
          <SafeLink
            href={instanceAlertsUrl(appId, current)}
            onNavigate={go}
            data-testid="instance-link-alerts"
          >
            {t('instance:links.alerts')}
          </SafeLink>
          <SafeLink
            href={configHistoryUrl(appId, current)}
            onNavigate={go}
            data-testid="instance-link-config"
          >
            {t('instance:links.config')}
          </SafeLink>
        </nav>
      </Card>
    </div>
  );
}
