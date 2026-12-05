// SPDX-License-Identifier: Apache-2.0
//
// Top summary of the active transactions screen (05 §2.6-5, docs/15 §9.6 SummaryBar): every
// running transaction of the application, those in the top elapsed band (default 8 s and more),
// the busiest instance, the busiest minute of the last hour (a one-minute average, usePeak.ts) and
// the instances that report snapshots, as one card of key figures (docs/15 §13.1 "핵심 수치",
// ADR-0010 C-271 round 2: a quiet application shows zeros here, and the reporting instances and the
// recent peak prove that collection works). The link to the alert rules of the
// `active_transactions` metric (docs/12) sits in the screen header (RuleLink).
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { ActiveInstance } from '../../api/active';
import { untrusted } from '../../api/untrusted';
import { InstanceName } from '../../components/InstanceName';
import { KpiValue } from '../../components/KpiValue';
import { normalizeStatus } from '../../components/StatusBadge';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import {
  carriedState,
  CommonQ,
  defaultState,
  writeQuery,
  type CommonState,
} from '../../state/urlState';
import { MISSING_DASH } from '../../utils/missing';

import { bandLabel } from './bands';
import type { ActiveSummary as Summary, Thresholds } from './model';
import type { ActivePeak } from './usePeak';

/** The alert rules of the active transactions metric for this application. */
export function ruleHref(appId: number, current: Partial<CommonState>): string {
  const query = writeQuery(CommonQ, {
    ...defaultState(CommonQ),
    ...carriedState(current),
    filters: [
      { field: 'metric', op: 'eq', value: untrusted('active_transactions') },
      { field: 'app_id', op: 'eq', value: untrusted(String(appId)) },
    ],
  });
  return `/alerts/rules?${query}`;
}

export interface ActiveSummaryProps {
  readonly summary: Summary;
  readonly instances: ReadonlyMap<number, ActiveInstance>;
  readonly thresholds: Thresholds;
  /** The busiest minute of the last hour; null while it loads. */
  readonly peak: ActivePeak | null;
  /**
   * Instances of the application listed under the bars without a live session (stopped, not
   * responding): they count in the total, so five stopped instances read "0/5", not "0/0".
   */
  readonly offline?: number;
}

export function ActiveSummary({
  summary,
  instances,
  thresholds,
  peak,
  offline = 0,
}: ActiveSummaryProps) {
  const { t } = useTranslation(['common', 'active']);
  const format = useFormat();
  const max = summary.max;
  const maxInstance = max === null ? undefined : instances.get(max.instanceId);
  // Instances whose session reports (UP or WARN) of every instance the bars list: the live
  // sessions of the snapshot and the instances without one (round 4).
  const total = instances.size + offline;
  let reporting = 0;
  for (const instance of instances.values()) {
    const status = normalizeStatus(instance.state);
    if (status === 'UP' || status === 'WARN') {
      reporting += 1;
    }
  }
  // None of them reports: the down tone; some do not: the warning tone.
  const instancesTone =
    total === 0 || reporting === total
      ? ''
      : reporting === 0
        ? ' active-kpi__value--none'
        : ' active-kpi__value--short';
  return (
    <ul className="active-kpis" aria-label={t('active:summary.label')} data-testid="active-summary">
      <li className="active-kpi">
        <span className="active-kpi__label">{t('active:summary.total')}</span>
        <span
          className="active-kpi__value"
          data-value={summary.total}
          data-testid="active-summary-total"
        >
          <KpiValue text={format.number(summary.total)} />
        </span>
        <span className="active-kpi__sub">{t('active:summary.totalSub')}</span>
      </li>
      <li className="active-kpi">
        <span className="active-kpi__label">
          <span className="active-swatch active-swatch--band-3" aria-hidden="true" />
          {bandLabel(3, thresholds, t, format)}
        </span>
        <span
          className={`active-kpi__value${summary.slow > 0 ? ' active-kpi__value--slow' : ''}`}
          data-value={summary.slow}
          data-approx={String(summary.slowApproximate)}
          data-testid="active-summary-slow"
          title={summary.slowApproximate ? t('active:summary.slowApproximate') : undefined}
        >
          <KpiValue text={`${summary.slowApproximate ? '≈' : ''}${format.number(summary.slow)}`} />
        </span>
        <span className="active-kpi__sub">{t('active:summary.slowSub')}</span>
      </li>
      <li className="active-kpi">
        <span className="active-kpi__label">{t('active:summary.max')}</span>
        <span
          className="active-kpi__value"
          data-value={max === null ? undefined : max.count}
          data-instance={max === null ? undefined : max.instanceId}
          data-testid="active-summary-max"
        >
          <KpiValue text={max === null ? MISSING_DASH : format.number(max.count)} />
        </span>
        <span className="active-kpi__sub">
          {max === null ? (
            t('active:summary.maxNone')
          ) : maxInstance?.name === null || maxInstance === undefined ? (
            t('active:bars.unnamed', { id: max.instanceId })
          ) : (
            <InstanceName
              name={maxInstance.name}
              className="active-summary__name"
              data-testid="active-summary-max-name"
            />
          )}
        </span>
      </li>
      <li className="active-kpi">
        <span className="active-kpi__label">{t('active:summary.peak')}</span>
        <span
          className="active-kpi__value"
          data-value={peak?.value ?? undefined}
          data-testid="active-summary-peak"
        >
          <KpiValue
            text={
              peak === null || peak.value === null ? MISSING_DASH : format.number(peak.value, 1)
            }
          />
        </span>
        <span className="active-kpi__sub">
          {peak === null
            ? t('active:summary.peakLoading')
            : peak.value === null
              ? t('active:summary.peakNone')
              : peak.at === null
                ? t('active:summary.peakSub')
                : t('active:summary.peakAt', { time: format.time(peak.at) })}
        </span>
      </li>
      <li className="active-kpi">
        <span className="active-kpi__label">{t('active:summary.instances')}</span>
        <span
          className={`active-kpi__value${instancesTone}`}
          data-up={reporting}
          data-total={total}
          data-testid="active-summary-instances"
        >
          <KpiValue text={`${format.number(reporting)}/${format.number(total)}`} />
        </span>
        <span className="active-kpi__sub">{t('active:summary.instancesSub')}</span>
      </li>
    </ul>
  );
}

export interface RuleLinkProps {
  readonly appId: number;
  readonly current: Partial<CommonState>;
}

/** The alert rules of the active transactions metric (disabled with the reason for viewers). */
export function RuleLink({ appId, current }: RuleLinkProps) {
  const { t } = useTranslation(['common', 'active']);
  const canEditRules = useCan('alerts.rules.edit');
  return canEditRules ? (
    <Link
      to={ruleHref(appId, current)}
      className="control-button active-summary__link"
      data-testid="active-rule-link"
    >
      {t('active:summary.ruleLink')}
    </Link>
  ) : (
    <span
      className="control-button active-summary__link active-summary__link--disabled"
      aria-disabled="true"
      title={t('active:summary.ruleLinkNoPermission')}
      data-testid="active-rule-link"
    >
      {t('active:summary.ruleLink')}
      <span className="visually-hidden">{t('active:summary.ruleLinkNoPermission')}</span>
    </span>
  );
}
