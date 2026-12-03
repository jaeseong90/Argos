// SPDX-License-Identifier: Apache-2.0
//
// Head of the service hub (docs/15 §9.13): the location trail (application › services › name),
// the facts next to the title as pills (error rate and Apdex in their signal tone, the version of
// the newest deploy with its age) and the screen's one primary button "Explore slow requests"
// (the explorer with this service and ≥ 1 s, XLog URL schema). Names and versions are collected
// strings: SafeText only, never in a title attribute.
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { ServiceStats } from '../../../../api/stats';
import { SafeLink } from '../../../../components/SafeLink';
import { SafeText } from '../../../../components/SafeText';
import { useFormat } from '../../../../i18n/format';
import { useClock } from '../../../../state/useTimeRange';
import { formatPercent } from '../../../../utils/format';
import { MISSING_DASH } from '../../../../utils/missing';
import { StatusPill } from '../../../overview/StatusPill';
import { finite, rawValue } from '../../common/model';

import { apdexTone, errorRateTone } from './hubModel';

const MINUTE = 60_000;

export interface HubTrailProps {
  /** The application's name, already rendered (SafeText). */
  readonly app: ReactNode;
  readonly appHref: string;
  readonly listHref: string;
  /** The service's name, already rendered (SafeText). */
  readonly current: ReactNode;
}

/** "order-api › Services › GET /api/orders/{id}". */
export function HubTrail({ app, appHref, listHref, current }: HubTrailProps) {
  const { t } = useTranslation(['common', 'stats']);
  const navigate = useNavigate();
  const onNavigate = (path: string): void => {
    void navigate(path);
  };
  return (
    <nav
      className="hub-trail"
      aria-label={t('stats:hub.trail.label')}
      data-testid="service-hub-trail"
    >
      <SafeLink href={appHref} onNavigate={onNavigate} data-testid="service-hub-trail-app">
        {app}
      </SafeLink>
      <span aria-hidden="true">›</span>
      <SafeLink href={listHref} onNavigate={onNavigate} data-testid="service-hub-trail-list">
        {t('stats:hub.trail.services')}
      </SafeLink>
      <span aria-hidden="true">›</span>
      <span className="hub-trail__current" aria-current="page">
        {current}
      </span>
    </nav>
  );
}

export interface HubPillsProps {
  readonly row: ServiceStats | null;
  /** Error rate of the range (the service row's, else the series'). */
  readonly errorRate: number | null;
  readonly version: { readonly version: string; readonly deployedAt: number | null } | null;
  readonly versionCount: number;
}

/** Error rate, Apdex and the version with its deploy time. */
export function HubPills({ row, errorRate, version, versionCount }: HubPillsProps) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  const now = useClock(MINUTE);
  const rate = finite(errorRate);
  const apdex = finite(row?.apdex);
  return (
    <span className="hub-pills" data-testid="service-hub-pills">
      <StatusPill
        tone={errorRateTone(rate)}
        dot={false}
        label={t('stats:hub.pills.errorRate', {
          value: rate === null ? MISSING_DASH : formatPercent(rate, format.locale),
        })}
        data-testid="service-hub-pill-error-rate"
        data-value={rawValue(rate)}
      />
      <StatusPill
        tone={apdexTone(apdex)}
        dot={false}
        label={t('stats:hub.pills.apdex', {
          value: apdex === null ? MISSING_DASH : format.number(apdex, 2),
        })}
        data-testid="service-hub-pill-apdex"
        data-value={rawValue(apdex)}
      />
      {version === null ? (
        versionCount > 1 ? (
          <StatusPill
            tone="neutral"
            dot={false}
            label={t('stats:hub.pills.versions', { count: versionCount })}
            data-testid="service-hub-pill-version"
          />
        ) : null
      ) : (
        <StatusPill
          tone="neutral"
          dot={false}
          className="hub-pill--version"
          label={<SafeText value={version.version} mono className="hub-pill__version" />}
          reason={
            version.deployedAt === null
              ? t('stats:hub.pills.noDeploy')
              : t('stats:hub.pills.deployed', { when: format.relative(version.deployedAt, now) })
          }
          data-testid="service-hub-pill-version"
          data-value={version.deployedAt === null ? '' : String(version.deployedAt)}
        />
      )}
    </span>
  );
}

/** The screen's primary button: the explorer with this service and ≥ 1 s. */
export function ExploreButton({ href }: { readonly href: string }) {
  const { t } = useTranslation(['common', 'stats']);
  const navigate = useNavigate();
  return (
    <SafeLink
      href={href}
      onNavigate={(path) => {
        void navigate(path);
      }}
      className="hub-button hub-button--primary"
      data-testid="service-hub-explore"
    >
      {t('stats:hub.explore')}
    </SafeLink>
  );
}
