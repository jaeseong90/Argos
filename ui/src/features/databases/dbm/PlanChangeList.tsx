// SPDX-License-Identifier: Apache-2.0
//
// The queries of a database whose plan changed in the range (docs/26 §2.2 tab 5, ADR-0011 C-326):
// when the new plan was first seen, the plan before and after with their cost, the average latency
// in equal windows before and after the change (as long as the range, at most 24 h each side) and
// the ratio, newest change first. A latency that grew is marked with words and an arrow, not only a
// colour. The row opens the query detail; the plan picker below shows the plans themselves.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DbmRange } from '../../../api/dbm';
import { useDbmPlanChanges, type DbmPlanChange } from '../../../api/dbmFleet';
import { Card } from '../../../components/Card';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import { ReadState } from './parts';

/** A latency ratio at or above this reads as worse (docs/21 plan cost change: 1.5). */
export const PLAN_CHANGE_WORSE_RATIO = 1.5;

/** A latency ratio at or below this reads as better. */
export const PLAN_CHANGE_BETTER_RATIO = 1 / PLAN_CHANGE_WORSE_RATIO;

/** The direction of a change's latency (null when either side has no call). */
export function planChangeVerdict(change: DbmPlanChange): 'worse' | 'better' | 'same' | null {
  const ratio = change.latency_ratio;
  if (ratio === null) {
    return null;
  }
  if (ratio >= PLAN_CHANGE_WORSE_RATIO) {
    return 'worse';
  }
  if (ratio <= PLAN_CHANGE_BETTER_RATIO) {
    return 'better';
  }
  return 'same';
}

export function PlanChangeList({
  entityId,
  range,
  queryHref,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly queryHref: (signature: string) => string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const changes = useDbmPlanChanges(entityId, range);
  return (
    <Card title={t('dbm:planChanges.title')} data-testid="dbm-plan-change-list">
      <ReadState query={changes} variant="table" data-testid="dbm-plan-change-read">
        {() => {
          const rows = changes.data?.data ?? [];
          if (rows.length === 0) {
            return (
              <p className="dbm-muted" data-testid="dbm-plan-changes-none">
                {t('dbm:planChanges.none')}
              </p>
            );
          }
          return (
            <table className="db-tags" data-testid="dbm-plan-changes-table">
              <caption className="visually-hidden">{t('dbm:planChanges.title')}</caption>
              <thead>
                <tr>
                  <th scope="col">{t('dbm:planChanges.changedAt')}</th>
                  <th scope="col">{t('dbm:planChanges.query')}</th>
                  <th scope="col">{t('dbm:planChanges.plans')}</th>
                  <th scope="col">{t('dbm:planChanges.cost')}</th>
                  <th scope="col">{t('dbm:planChanges.latency')}</th>
                  <th scope="col">{t('dbm:planChanges.verdict')}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((c) => (
                  <tr
                    key={`${c.signature}-${c.after_plan.plan_signature}`}
                    data-testid="dbm-plan-change"
                    data-signature={c.signature}
                  >
                    <td className="dbm-num">{format.dateTime(c.changed_at)}</td>
                    <td className="dbm-lock__text">
                      <Link to={queryHref(c.signature)} data-testid="dbm-plan-change-query">
                        {c.text === null ? c.signature : <SafeText value={c.text} mono />}
                      </Link>
                    </td>
                    <td className="dbm-num" data-testid="dbm-plan-change-plans">
                      {t('dbm:planChanges.planPair', {
                        before: shortPlan(c.before_plan.plan_signature),
                        after: shortPlan(c.after_plan.plan_signature),
                      })}
                    </td>
                    <td className="dbm-num" data-testid="dbm-plan-change-cost">
                      {pair(c.before_plan.cost, c.after_plan.cost, (v) => format.number(v, 2))}
                    </td>
                    <td className="dbm-num" data-testid="dbm-plan-change-latency">
                      {pair(c.before_avg_ms, c.after_avg_ms, (v) => format.duration(v))}
                      <span className="dbm-muted">
                        {' '}
                        {t('dbm:planChanges.calls', {
                          before: format.number(c.before_calls),
                          after: format.number(c.after_calls),
                        })}
                      </span>
                    </td>
                    <td data-testid="dbm-plan-change-verdict" data-verdict={verdictOf(c)}>
                      {verdictText(c)}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          );
        }}
      </ReadState>
    </Card>
  );

  function verdictOf(c: DbmPlanChange): string {
    return planChangeVerdict(c) ?? 'unknown';
  }

  function verdictText(c: DbmPlanChange): string {
    const verdict = planChangeVerdict(c);
    if (verdict === null) {
      return t('dbm:planChanges.verdict_unknown');
    }
    const ratio = c.latency_ratio ?? 1;
    return t(`dbm:planChanges.verdict_${verdict}`, { ratio: format.number(ratio, 2) });
  }
}

function shortPlan(signature: string): string {
  return signature.length > 8 ? signature.slice(-8) : signature;
}

function pair(
  before: number | null | undefined,
  after: number | null | undefined,
  show: (v: number) => string,
): string {
  const b = before === null || before === undefined ? '—' : show(before);
  const a = after === null || after === undefined ? '—' : show(after);
  return `${b} → ${a}`;
}
