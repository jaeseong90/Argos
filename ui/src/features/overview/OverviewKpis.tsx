// SPDX-License-Identifier: Apache-2.0
//
// Key figures of the overview's tile view (docs/15 §9.13, §13.1 "핵심 수치", ADR-0010 C-271 round 2):
// five large cells over the visible applications instead of the small count pills, each one a way
// into the matching view: applications that need attention (DOWN, suspected down, busy, warning; a click
// keeps only those tiles, screen state), firing alerts (the alert history of firing alerts), total
// throughput (the application map), the overall error rate (sort by error rate) and instances up of
// total (sort by status, worst first). Numbers come from the rows on screen (`GET /overview`, the
// last 5 minutes); nothing is estimated beyond the request-weighted error rate, which says so.
// Every cell keeps its number in `data-value` for tests.
// Round 4: this card is the one "is everything OK" strip of the tile view. The problem banner
// above it said the same two facts (alerts firing, applications that need attention) and is gone;
// the firing cell carries the severity split of the active alert list (the panel's own list, the
// one `alerts_firing_total` counts), so the firing panel beside it lists the alerts without
// repeating the counts. Only the non-zero severities are named ("1 warning", not "0 critical ·
// 1 warning").
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { OverviewApp } from '../../api/overview';
import { KpiValue } from '../../components/KpiValue';
import { useFormat } from '../../i18n/format';

import { finite, firingCounts, type StatusSummary } from './model';

/** Throughput and request-weighted error rate of the visible applications (last 5 minutes). */
export function overviewTotals(apps: readonly OverviewApp[]): {
  readonly tps: number | null;
  readonly errorRate: number | null;
  readonly critical: number;
  readonly warn: number;
} {
  let tps: number | null = null;
  let weighted = 0;
  let weight = 0;
  let critical = 0;
  let warn = 0;
  for (const app of apps) {
    const rate = finite(app.tps);
    if (rate !== null) {
      tps = (tps ?? 0) + rate;
    }
    const errors = finite(app.error_rate);
    if (rate !== null && rate > 0 && errors !== null) {
      weighted += errors * rate;
      weight += rate;
    }
    const counts = firingCounts(app.firing);
    if (counts !== null) {
      critical += counts.critical;
      warn += counts.warn;
    }
  }
  return { tps, errorRate: weight > 0 ? weighted / weight : null, critical, warn };
}

export interface OverviewKpisProps {
  readonly apps: readonly OverviewApp[];
  readonly summary: StatusSummary;
  /** Applications that need attention (pinned: status not up, or firing alerts). */
  readonly attention: number;
  /** `alerts_firing_total` (null: the server does not evaluate alerts). */
  readonly firingTotal: number | null;
  /**
   * The severity split of the active alert list (`GET /overview/alerts`, the list the total
   * counts); null while it loads (the split of the visible applications' rows is used meanwhile).
   */
  readonly firingSplit?: { readonly critical: number; readonly warn: number } | null;
  /** Only applications that need attention are shown (screen state). */
  readonly attentionOnly: boolean;
  readonly onAttention: () => void;
  /** The alert history of firing alerts. */
  readonly firingHref: string;
  /** The global application map. */
  readonly mapHref: string;
  readonly onSortErrorRate: () => void;
  readonly onSortStatus: () => void;
}

type Tone = 'down' | 'warn' | 'none';

interface CellProps {
  readonly id: string;
  readonly label: string;
  readonly figure: ReactNode;
  readonly sub: ReactNode;
  readonly tone: Tone;
  readonly value: string;
  readonly hint: string;
  readonly action:
    | { readonly href: string }
    | { readonly onClick: () => void; readonly pressed?: boolean; readonly disabled?: boolean };
}

function KpiCell({ id, label, figure, sub, tone, value, hint, action }: CellProps) {
  const body = (
    <>
      <span className="overview-kpi__label">{label}</span>
      <span className="overview-kpi__figure">{figure}</span>
      <span className="overview-kpi__sub" title={typeof sub === 'string' ? sub : undefined}>
        {sub}
      </span>
      <span className="visually-hidden">{hint}</span>
    </>
  );
  const className = `overview-kpi__button overview-kpi__button--${tone}`;
  return (
    <li className="overview-kpi" data-testid={`overview-kpi-${id}`} data-value={value}>
      {'href' in action ? (
        <Link to={action.href} className={className}>
          {body}
        </Link>
      ) : (
        <button
          type="button"
          className={className}
          aria-pressed={action.pressed}
          disabled={action.disabled}
          onClick={action.onClick}
        >
          {body}
        </button>
      )}
    </li>
  );
}

/** The five key figures of the tile view. */
export function OverviewKpis({
  apps,
  summary,
  attention,
  firingTotal,
  firingSplit = null,
  attentionOnly,
  onAttention,
  firingHref,
  mapHref,
  onSortErrorRate,
  onSortStatus,
}: OverviewKpisProps) {
  const { t } = useTranslation(['common', 'overview']);
  const format = useFormat();
  const totals = overviewTotals(apps);
  const split = firingSplit ?? { critical: totals.critical, warn: totals.warn };
  const severities: string[] = [];
  if (split.critical > 0) {
    severities.push(t('overview:kpi.firing.critical', { count: split.critical }));
  }
  if (split.warn > 0) {
    severities.push(t('overview:kpi.firing.warn', { count: split.warn }));
  }
  // Pinned applications that are up and only have firing alerts.
  const alertsOnly = Math.max(
    0,
    attention - summary.down - summary.stale - summary.busy - summary.warn - summary.unknown,
  );
  const parts: string[] = [];
  if (summary.down > 0) {
    parts.push(t('overview:kpi.attention.down', { count: summary.down }));
  }
  if (summary.stale > 0) {
    parts.push(t('overview:kpi.attention.stale', { count: summary.stale }));
  }
  if (summary.busy > 0) {
    parts.push(t('overview:kpi.attention.busy', { count: summary.busy }));
  }
  if (summary.warn > 0) {
    parts.push(t('overview:kpi.attention.warn', { count: summary.warn }));
  }
  if (summary.unknown > 0) {
    parts.push(t('overview:kpi.attention.unknown', { count: summary.unknown }));
  }
  if (alertsOnly > 0) {
    parts.push(t('overview:kpi.attention.alerts', { count: alertsOnly }));
  }
  const notUp = Math.max(0, summary.instancesTotal - summary.instancesUp);
  return (
    <ul className="overview-kpis" aria-label={t('overview:kpi.label')} data-testid="overview-kpis">
      <KpiCell
        id="attention"
        label={t('overview:kpi.attention.label')}
        figure={
          <KpiValue
            text={format.number(attention)}
            suffix={t('overview:kpi.ofApps', { count: summary.apps })}
          />
        }
        sub={parts.length === 0 ? t('overview:kpi.attention.none') : parts.join(' · ')}
        tone={summary.down > 0 || summary.stale > 0 ? 'down' : attention > 0 ? 'warn' : 'none'}
        value={String(attention)}
        hint={
          attentionOnly ? t('overview:kpi.attention.showAll') : t('overview:kpi.attention.filter')
        }
        action={{
          onClick: onAttention,
          pressed: attentionOnly,
          disabled: attention === 0 && !attentionOnly,
        }}
      />
      <KpiCell
        id="firing"
        label={t('overview:kpi.firing.label')}
        figure={<KpiValue value={firingTotal} unit="count" />}
        sub={
          firingTotal === null
            ? t('overview:kpi.firing.unavailable')
            : firingTotal === 0
              ? t('overview:kpi.firing.none')
              : severities.length === 0
                ? t('overview:kpi.firing.open')
                : severities.join(' · ')
        }
        tone={split.critical > 0 ? 'down' : (firingTotal ?? 0) > 0 ? 'warn' : 'none'}
        value={firingTotal === null ? 'null' : String(firingTotal)}
        hint={t('overview:kpi.firing.open')}
        action={{ href: firingHref }}
      />
      <KpiCell
        id="tps"
        label={t('overview:kpi.tps.label')}
        figure={<KpiValue value={totals.tps} unit="rate" />}
        sub={t('overview:kpi.tps.sub')}
        tone="none"
        value={totals.tps === null ? 'null' : String(totals.tps)}
        hint={t('overview:kpi.tps.open')}
        action={{ href: mapHref }}
      />
      <KpiCell
        id="error-rate"
        label={t('overview:kpi.errorRate.label')}
        figure={<KpiValue value={totals.errorRate} unit="ratio" />}
        sub={t('overview:kpi.errorRate.sub')}
        tone="none"
        value={totals.errorRate === null ? 'null' : String(totals.errorRate)}
        hint={t('overview:kpi.errorRate.sort')}
        action={{ onClick: onSortErrorRate }}
      />
      <KpiCell
        id="instances"
        label={t('overview:kpi.instances.label')}
        figure={
          <KpiValue
            text={`${format.number(summary.instancesUp)}/${format.number(summary.instancesTotal)}`}
          />
        }
        sub={
          notUp === 0
            ? t('overview:kpi.instances.allUp')
            : t('overview:kpi.instances.notUp', { count: notUp })
        }
        // No instance up at all is the down tone, some not up the warning tone (round 4: "0/5"
        // read in orange like a partial outage).
        tone={
          summary.instancesTotal > 0 && summary.instancesUp === 0
            ? 'down'
            : notUp > 0
              ? 'warn'
              : 'none'
        }
        value={`${String(summary.instancesUp)}/${String(summary.instancesTotal)}`}
        hint={t('overview:kpi.instances.sort')}
        action={{ onClick: onSortStatus }}
      />
    </ul>
  );
}
