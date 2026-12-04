// SPDX-License-Identifier: Apache-2.0
//
// The overview above the trace list (docs/15 §9.5, §1 "hide nothing", §13.1): the root transaction,
// start and the slowest (critical) path in plain words, as the applications it crosses ("app-01 →
// app-02", round 4 review), then the key figures (duration on the root's clock, transactions,
// applications, external calls, missing transactions) at the KPI size; the notices that make the
// trace partial (more than 500 transactions, raw retention exceeded, transactions not collected yet
// with "query again", caller steps shorter than their callees, D-05, transactions moved inside
// their caller because their host clock differs); and the legend of the timeline: one swatch per
// application (the bars take their application's colour) and the bar styles the timeline draws
// (caller HTTP step, external call, network / wait, critical path, failed; only those present).
// Colour is never the only carrier: every swatch has its label (docs/15 §13).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { tokenVar } from '../../../charts/metricColors';
import { Hint } from '../../../components/Hint';
import { InfoTip } from '../../../components/InfoTip';
import { KpiValue } from '../../../components/KpiValue';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { formatDateTime, formatDateTimeWithOffset, formatDuration } from '../../../utils/format';
import type { ResponseMeta } from '../data/traceApi';
import { TRACE_NODE_LIMIT, traceTruncated } from '../data/traceModel';
import type { TraceAppColor } from '../model/appColors';
import { criticalPathApps, type LegendPresence } from '../model/traceOverview';
import type { TraceTree } from '../model/traceTree';

import { RestrictedAppLabel } from './labels';

function Figure({
  label,
  children,
  testId,
  value,
  tone,
}: {
  readonly label: string;
  readonly children: ReactNode;
  readonly testId: string;
  readonly value?: number;
  readonly tone?: 'warn';
}) {
  return (
    <div className="trace-summary__figure" data-tone={tone}>
      <dt>{label}</dt>
      <dd data-testid={testId} data-ms={value}>
        {children}
      </dd>
    </div>
  );
}

export function TraceSummary({ tree }: { readonly tree: TraceTree }) {
  const { t, i18n } = useTranslation(['common', 'trace']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const root = tree.root;
  const missing = tree.counts.notYetCollected + tree.counts.notInstrumented;
  const path = criticalPathApps(tree);
  return (
    <dl className="trace-summary" data-testid="trace-summary">
      <div className="trace-summary__lead">
        <div className="trace-summary__item">
          <dt>{t('trace:summary.root')}</dt>
          <dd
            className="trace-summary__root"
            data-testid="trace-summary-root"
            data-tx-id={root?.node.tx_id}
          >
            {root === null ? (
              t('trace:summary.noRoot')
            ) : (
              <>
                <SafeText value={root.node.app} className="trace-summary__app" />{' '}
                <span className="trace-env">
                  <SafeText value={root.node.env} />
                </span>
                <span className="trace-sep" aria-hidden="true" />
                <SafeText value={root.node.service} mono />
              </>
            )}
          </dd>
        </div>
        <div className="trace-summary__facts">
          <div className="trace-summary__item">
            <dt>{t('trace:summary.start')}</dt>
            <dd data-testid="trace-summary-start">
              {/* The time in the browser's zone; the UTC offset in the tooltip, as elsewhere. */}
              <Hint title={formatDateTimeWithOffset(tree.originMs, locale)}>
                <time dateTime={new Date(tree.originMs).toISOString()}>
                  {formatDateTime(tree.originMs, locale)}
                </time>
              </Hint>
            </dd>
          </div>
          <div className="trace-summary__item">
            <dt>{t('trace:summary.criticalPath')}</dt>
            <dd
              className="trace-summary__path"
              data-testid="trace-critical-source"
              data-source={tree.criticalSource}
              data-apps={path.length}
            >
              {path.length === 0 ? (
                t('trace:summary.criticalNone')
              ) : (
                <>
                  {path.map((app, index) => (
                    <span key={`${String(app.appId)}-${String(index)}`} className="trace-path__app">
                      {index === 0 ? null : (
                        <span className="trace-path__arrow" aria-hidden="true">
                          →
                        </span>
                      )}
                      {index === 0 ? null : (
                        <span className="visually-hidden">{t('trace:summary.pathThen')} </span>
                      )}
                      {app.appId <= 0 ? <RestrictedAppLabel /> : <SafeText value={app.app} />}
                    </span>
                  ))}
                  {/* Where the path came from, said only when it is the browser's estimate. */}
                  {tree.criticalSource === 'client' ? (
                    <InfoTip
                      label={t('trace:summary.criticalClientLabel')}
                      data-testid="trace-critical-client"
                    >
                      {t('trace:summary.criticalClient')}
                    </InfoTip>
                  ) : null}
                </>
              )}
            </dd>
          </div>
        </div>
      </div>
      <Figure
        label={t('trace:summary.duration')}
        testId="trace-summary-duration"
        value={tree.totalMs}
      >
        <KpiValue value={tree.totalMs} unit="ms" />
      </Figure>
      <Figure label={t('trace:summary.transactions')} testId="trace-summary-transactions">
        <KpiValue value={tree.counts.transactions} unit="count" />
      </Figure>
      <Figure label={t('trace:summary.apps')} testId="trace-summary-apps">
        <KpiValue value={tree.counts.apps} unit="count" />
      </Figure>
      <Figure label={t('trace:summary.external')} testId="trace-summary-external">
        <KpiValue value={tree.counts.external} unit="count" />
      </Figure>
      <Figure
        label={t('trace:summary.missing')}
        testId="trace-summary-missing"
        tone={missing > 0 ? 'warn' : undefined}
      >
        <KpiValue value={missing} unit="count" />
      </Figure>
    </dl>
  );
}

export interface TraceNoticesProps {
  readonly tree: TraceTree;
  readonly meta: ResponseMeta;
  readonly onQueryAgain: () => void;
  readonly fetching: boolean;
}

/** Partial-result notices of the trace; renders nothing for a complete trace. */
export function TraceNotices({ tree, meta, onQueryAgain, fetching }: TraceNoticesProps) {
  const { t, i18n } = useTranslation(['common', 'trace']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const truncated = traceTruncated(meta);
  const retention = meta.retention_exceeded === true;
  const notYet = tree.counts.notYetCollected;
  const offsets = tree.counts.clockOffsets;
  const shifted = tree.counts.clockShifted;
  if (!truncated && !retention && notYet === 0 && offsets === 0 && shifted === 0) {
    return null;
  }
  return (
    <Notice
      tone="warn"
      live="polite"
      className="trace-notices"
      data-testid="trace-partial-banner"
      actions={
        notYet > 0 ? (
          <button
            type="button"
            className="control-button"
            disabled={fetching}
            onClick={onQueryAgain}
            data-testid="trace-partial-query-again"
          >
            {t('trace:row.queryAgain')}
          </button>
        ) : undefined
      }
    >
      <ul className="trace-notices__list">
        {truncated ? (
          <li data-testid="trace-partial-truncated">
            {t('trace:partial.truncated', { limit: TRACE_NODE_LIMIT })}
          </li>
        ) : null}
        {retention ? (
          <li data-testid="trace-partial-retention">
            {t('common:component.partial.retentionExceeded')}
          </li>
        ) : null}
        {notYet > 0 ? (
          <li data-testid="trace-partial-not-collected">
            {t('trace:partial.notYetCollected', { count: notYet })}
          </li>
        ) : null}
        {offsets > 0 ? (
          <li data-testid="trace-partial-clock-offset">
            {t('trace:partial.clockOffset', { count: offsets })}
          </li>
        ) : null}
        {shifted > 0 ? (
          <li data-testid="trace-partial-clock-shift" data-count={shifted}>
            {t('trace:partial.clockShift', {
              count: shifted,
              shift: formatDuration(tree.counts.maxClockShiftMs, locale),
            })}
          </li>
        ) : null}
      </ul>
    </Notice>
  );
}

/**
 * The legend of the trace timeline: one swatch per application, then the bar styles the timeline
 * draws (round 4 review: seven items, most of them absent from the trace, read as noise).
 */
export function TraceLegend({
  apps,
  presence,
}: {
  readonly apps: readonly TraceAppColor[];
  readonly presence: LegendPresence;
}) {
  const { t } = useTranslation(['common', 'trace']);
  return (
    <div className="trace-legend" data-testid="trace-legend">
      <ul className="trace-legend__list" aria-label={t('trace:legend.apps')}>
        {apps.map((app) => (
          <li key={app.appId} data-testid="trace-legend-app" data-app-id={app.appId}>
            <span
              className="trace-swatch trace-swatch--app"
              style={{ background: tokenVar(app.token) }}
              data-color={app.token}
              aria-hidden="true"
            />
            {app.appId <= 0 ? <RestrictedAppLabel /> : <SafeText value={app.app} />}
            <span className="trace-env">
              <SafeText value={app.env} />
            </span>
          </li>
        ))}
      </ul>
      <ul className="trace-legend__list" aria-label={t('trace:legend.label')}>
        {presence.call ? (
          <li data-testid="trace-legend-style" data-style="call">
            <span className="trace-swatch trace-swatch--call" aria-hidden="true" />
            {t('trace:legend.call')}
          </li>
        ) : null}
        {presence.external ? (
          <li data-testid="trace-legend-style" data-style="external">
            <span className="trace-swatch trace-swatch--external" aria-hidden="true" />
            {t('trace:legend.external')}
          </li>
        ) : null}
        {presence.wait ? (
          <li data-testid="trace-legend-style" data-style="wait">
            <span className="trace-swatch trace-swatch--wait" aria-hidden="true" />
            {t('trace:legend.wait')}
          </li>
        ) : null}
        {presence.critical ? (
          <li data-testid="trace-legend-style" data-style="critical">
            <span className="trace-swatch trace-swatch--critical" aria-hidden="true" />
            {t('trace:legend.critical')}
          </li>
        ) : null}
        {presence.failed ? (
          <li data-testid="trace-legend-style" data-style="failed">
            <span className="trace-swatch trace-swatch--failed" aria-hidden="true" />
            {t('trace:legend.failed')}
          </li>
        ) : null}
        {presence.estimated ? (
          <li className="trace-legend__note">
            <InfoTip label={t('trace:legend.aboutPlacement')} data-testid="trace-legend-estimated">
              {t('trace:legend.estimated')}
            </InfoTip>
          </li>
        ) : null}
      </ul>
    </div>
  );
}
