// SPDX-License-Identifier: Apache-2.0
//
// A small application map of one trace (round 4 review P3 4, docs/15 §9.5): every caller
// application → callee application pair of the trace with the number of calls, the callees' time
// and their failures, the pairs on the slowest path marked. It comes from the trace response
// alone (traceOverview.appFlows): no request of its own. Each application keeps its timeline
// colour and opens its dashboard for the trace's time range. Names are collected text (SafeText).
import { useTranslation } from 'react-i18next';

import { tokenVar } from '../../../charts/metricColors';
import { Card } from '../../../components/Card';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { formatDuration, formatNumber } from '../../../utils/format';
import type { TraceAppColor } from '../model/appColors';
import type { AppFlow, TraceAppRef } from '../model/traceOverview';

import { RestrictedAppLabel } from './labels';

function AppName({
  app,
  colors,
  href,
  onNavigate,
}: {
  readonly app: TraceAppRef;
  readonly colors: ReadonlyMap<number, TraceAppColor>;
  readonly href: string;
  readonly onNavigate: (href: string) => void;
}) {
  const color = colors.get(app.appId);
  return (
    <span className="trace-flow__app" data-app-id={app.appId}>
      <span
        className="trace-swatch trace-swatch--app"
        style={color === undefined ? undefined : { background: tokenVar(color.token) }}
        aria-hidden="true"
      />
      {app.appId <= 0 ? (
        // An application the user may not see (ADR-0010 C-276): no name, no link.
        <RestrictedAppLabel />
      ) : (
        <SafeLink href={href} onNavigate={onNavigate}>
          <SafeText value={app.app} />
        </SafeLink>
      )}
      <span className="trace-env">
        <SafeText value={app.env} />
      </span>
    </span>
  );
}

export interface TraceAppFlowsProps {
  readonly flows: readonly AppFlow[];
  readonly apps: readonly TraceAppColor[];
  /** The dashboard of an application for the trace's time range. */
  readonly dashboard: (appId: number) => string;
  readonly onNavigate: (href: string) => void;
}

export function TraceAppFlows({ flows, apps, dashboard, onNavigate }: TraceAppFlowsProps) {
  const { t, i18n } = useTranslation(['common', 'trace']);
  const locale = i18n.resolvedLanguage ?? 'en';
  if (flows.length === 0) {
    return null;
  }
  const colors = new Map(apps.map((app) => [app.appId, app]));
  return (
    <Card
      title={t('trace:flows.title')}
      description={t('trace:flows.description')}
      className="trace-flows"
      data-testid="trace-app-flows"
    >
      <ul className="trace-flows__list" aria-label={t('trace:flows.title')}>
        {flows.map((flow) => (
          <li
            key={flow.key}
            className="trace-flow"
            data-testid="trace-app-flow"
            data-from={flow.from.appId}
            data-to={flow.to.appId}
            data-calls={flow.calls}
            data-critical={flow.critical ? 'true' : 'false'}
          >
            <AppName
              app={flow.from}
              colors={colors}
              href={dashboard(flow.from.appId)}
              onNavigate={onNavigate}
            />
            <span className="trace-flow__arrow" aria-hidden="true">
              →
            </span>
            <span className="visually-hidden">{t('trace:flows.calls')} </span>
            <AppName
              app={flow.to}
              colors={colors}
              href={dashboard(flow.to.appId)}
              onNavigate={onNavigate}
            />
            <span className="trace-flow__figures">
              {t('trace:flows.figures', {
                count: flow.calls,
                calls: formatNumber(flow.calls, locale),
                time: formatDuration(flow.elapsedMs, locale),
              })}
              {flow.errors > 0 ? (
                <span className="trace-flow__errors">
                  {' · '}
                  {t('trace:flows.errors', {
                    count: flow.errors,
                    errors: formatNumber(flow.errors, locale),
                  })}
                </span>
              ) : null}
            </span>
            {flow.critical ? (
              <span
                className="trace-badge trace-badge--muted"
                data-testid="trace-app-flow-critical"
              >
                {t('trace:flows.onPath')}
              </span>
            ) : null}
          </li>
        ))}
      </ul>
    </Card>
  );
}
