// SPDX-License-Identifier: Apache-2.0
//
// One active alert as a link row (ADR-0010 C-227 (4)): the state label with the severity, the
// rule name and the time since the firing; below them the application, target and value/threshold
// with the rule's unit. Design round 5 (audit A-04, S-01): in a narrow panel (the overview's side
// column, a widget) the state and the time share the first line and the rule name gets the whole
// second line (up to two lines, then the truncation peek), so it is never squeezed beside the
// state; the application and target get the whole last line. In a row 440 px or wider (the
// dashboard panel) state, rule and time stay on one line (a container query, alertRow.css). Rule,
// application and target names are entered or collected strings (SafeText, SEC-60). Shared by the overview and dashboard firing panels and the alerts widget of
// custom dashboards (one alert-row grammar); not imported by the shell (initial route, C-218 (1)).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { Untrusted } from '../api/untrusted';
import { useFormat } from '../i18n/format';

import { AlertStateLabel, type AlertSeverity } from './AlertStateLabel';
import { ruleDisplayName } from './ruleName';
import { SafeText } from './SafeText';

import './alertRow.css';

/** The alert a row shows (names are entered or collected strings: rendered with SafeText). */
export interface AlertSummary {
  readonly state: string | null;
  readonly severity: AlertSeverity | null;
  readonly rule: Untrusted | null;
  /** The application name; null for an alert without one (see `appFallback`). */
  readonly app?: Untrusted | null;
  readonly target?: Untrusted | null;
  /** Epoch ms of the firing start. */
  readonly since: number | null;
}

export interface AlertSummaryRowProps {
  readonly href: string;
  readonly alert: AlertSummary;
  /** How the start is shown: relative ("5 min ago", overview) or the local date and time. */
  readonly sinceFormat?: 'relative' | 'dateTime';
  /**
   * Value and threshold with the rule's unit (an AlertValue), on the second line; omitted by the
   * overview panel, so its chunk (initial path, C-218 (1)) does not carry the value formatting.
   */
  readonly value?: ReactNode;
  /**
   * Translated text in the application's place when the alert has no application name (a server
   * alert: "Argos server"; an application the viewer cannot see: "Application #12").
   */
  readonly appFallback?: string;
  /** Extra test ids around the rule and target names (the panels' own ids, kept stable). */
  readonly ruleTestId?: string;
  readonly targetTestId?: string;
  readonly className?: string;
}

export function AlertSummaryRow({
  href,
  alert,
  sinceFormat = 'relative',
  value,
  appFallback,
  ruleTestId,
  targetTestId,
  className,
}: AlertSummaryRowProps) {
  const format = useFormat();
  const { t } = useTranslation();
  const { state, severity, rule, since } = alert;
  const app = alert.app ?? null;
  // A rule on the whole application names it as its target too: say it once ("app-01", not
  // "app-01 app-01").
  const target = alert.target === app ? null : (alert.target ?? null);
  const classes = ['alert-summary-row'];
  if (className !== undefined) {
    classes.push(className);
  }
  const ruleText = (
    <SafeText
      // Built-in rules still named by their template show in the screen language (C-271).
      value={rule === null ? null : ruleDisplayName(t, rule)}
      maxLines={2}
      className="alert-summary-row__rule-text"
      data-testid="alert-row-rule"
    />
  );
  const targetText =
    target === null ? null : <SafeText value={target} className="alert-summary-row__target-text" />;
  const showValue = value !== undefined && value !== null;
  const fallback = app === null && appFallback !== undefined ? appFallback : null;
  const hasMeta = app !== null || fallback !== null || target !== null || showValue;
  return (
    <Link to={href} className={classes.join(' ')} data-testid="alert-summary-row">
      <span className="alert-summary-row__head">
        <AlertStateLabel state={state} severity={severity} />
        <span className="alert-summary-row__rule" data-testid={ruleTestId}>
          {ruleText}
        </span>
        {since === null ? null : (
          <time className="alert-summary-row__since" dateTime={new Date(since).toISOString()}>
            {sinceFormat === 'relative' ? format.relative(since) : format.dateTime(since)}
          </time>
        )}
      </span>
      {!hasMeta ? null : (
        <span className="alert-summary-row__meta">
          {app === null ? null : <SafeText value={app} className="alert-summary-row__app" />}
          {fallback === null ? null : <span className="alert-summary-row__app">{fallback}</span>}
          {targetText === null ? null : (
            <span className="alert-summary-row__target" data-testid={targetTestId}>
              {targetText}
            </span>
          )}
          {showValue ? <span className="alert-summary-row__value">{value}</span> : null}
        </span>
      )}
    </Link>
  );
}
