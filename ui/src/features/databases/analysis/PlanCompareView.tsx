// SPDX-License-Identifier: Apache-2.0
//
// Two plans of one query next to each other (docs/26 §2.1.5 and §2.3, ADR-0011 C-326): the nodes
// aligned (planCompare.ts), the operation, object and index of each side, the total cost and the
// row estimate of each side with the factor between them, and a status in words (unchanged,
// changed, only before, only after; an estimate that moved by a factor of two or more is marked
// as well) so no difference is told by colour alone. "Only differences" keeps the differing rows
// and their parents. The analysis screen's plan change list and the query detail both use it;
// PlanCompareLoader reads the two stored plans of one database. Operation, table and index names
// are collected text (SafeText).
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { getDbmPlan, useDbmRead } from '../../../api/dbm';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { planViewOf } from '../dbm/adapters';
import { ReadState } from '../dbm/parts';
import type { PlanNode, PlanView } from '../dbm/planTree';

import { diffPlans, differingRows, type PlanDiffRow } from './planCompare';

export interface PlanCompareProps {
  readonly before: PlanView | null;
  readonly after: PlanView | null;
  /** The two plans' signatures (the column headers). */
  readonly beforeLabel?: string;
  readonly afterLabel?: string;
  readonly 'data-testid'?: string;
}

function NodeCell({ node, depth }: { readonly node: PlanNode | null; readonly depth: number }) {
  if (node === null) {
    return (
      <span role="cell" className="plan-cmp__node plan-cmp__node--none">
        <span className="dbm-muted">—</span>
      </span>
    );
  }
  return (
    <span role="cell" className="plan-cmp__node">
      <span style={{ width: `${String(depth * 12)}px`, flex: 'none' }} aria-hidden="true" />
      <SafeText value={node.operation} />
      {node.object !== null && (
        <span className="dbm-plan__object">
          <SafeText value={node.object} />
        </span>
      )}
      {node.index !== null && (
        <span className="dbm-plan__object">
          {'· '}
          <SafeText value={node.index} />
        </span>
      )}
    </span>
  );
}

export function PlanCompare({
  before,
  after,
  beforeLabel,
  afterLabel,
  'data-testid': testId = 'plan-compare',
}: PlanCompareProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [onlyDiff, setOnlyDiff] = useState(false);
  const diff = useMemo(() => diffPlans(before, after), [before, after]);
  const rows = useMemo(() => (onlyDiff ? differingRows(diff.rows) : diff.rows), [diff, onlyDiff]);
  const num = (value: number | null, digits = 2) =>
    value === null ? '—' : format.number(value, digits);
  const factor = (value: number | null) =>
    value === null ? '—' : `×${format.number(value, value >= 10 ? 0 : 2)}`;
  const statusText = (row: PlanDiffRow) => {
    const base = t(`dbm:planCompare.status.${row.status}`);
    return row.estimateChanged ? `${base} · ${t('dbm:planCompare.status.estimate')}` : base;
  };
  return (
    <div className="dbm-panel plan-cmp" data-testid={testId}>
      <div className="dbm-facts">
        <span className="dbm-fact">
          <span className="dbm-fact__label">{t('dbm:planCompare.totalBefore')}</span>
          <span className="dbm-num" data-testid={`${testId}-total-before`}>
            {num(before?.totalCost ?? null)}
          </span>
        </span>
        <span className="dbm-fact">
          <span className="dbm-fact__label">{t('dbm:planCompare.totalAfter')}</span>
          <span className="dbm-num" data-testid={`${testId}-total-after`}>
            {num(after?.totalCost ?? null)}
          </span>
        </span>
        <span className="dbm-fact">
          <span className="dbm-fact__label">{t('dbm:planCompare.costFactor')}</span>
          <span className="dbm-num" data-testid={`${testId}-factor`}>
            {factor(diff.totalCostRatio)}
          </span>
        </span>
        <span className="dbm-fact" data-testid={`${testId}-counts`}>
          <span className="dbm-fact__label">{t('dbm:planCompare.differences')}</span>
          <span>
            {t('dbm:planCompare.counts', {
              changed: diff.changed,
              added: diff.added,
              removed: diff.removed,
              estimates: diff.estimates,
            })}
          </span>
        </span>
        <label className="db-area-check">
          <input
            type="checkbox"
            checked={onlyDiff}
            onChange={(e) => {
              setOnlyDiff(e.target.checked);
            }}
            data-testid={`${testId}-only-diff`}
          />{' '}
          {t('dbm:planCompare.onlyDiff')}
        </label>
      </div>
      {before === null && after === null ? (
        <p className="dbm-muted" data-testid={`${testId}-empty`}>
          {t('dbm:planCompare.noPlans')}
        </p>
      ) : (
        <div role="table" aria-label={t('dbm:planCompare.title')} className="plan-cmp__table">
          <div role="row" className="plan-cmp__row plan-cmp__row--head">
            <span role="columnheader">
              {t('dbm:planCompare.before')}
              {beforeLabel === undefined ? null : (
                <span className="dbm-muted plan-cmp__sig"> {beforeLabel}</span>
              )}
            </span>
            <span role="columnheader" className="dbm-num">
              {t('dbm:plan.cost')}
            </span>
            <span role="columnheader" className="dbm-num">
              {t('dbm:plan.rows')}
            </span>
            <span role="columnheader">
              {t('dbm:planCompare.after')}
              {afterLabel === undefined ? null : (
                <span className="dbm-muted plan-cmp__sig"> {afterLabel}</span>
              )}
            </span>
            <span role="columnheader" className="dbm-num">
              {t('dbm:plan.cost')}
            </span>
            <span role="columnheader" className="dbm-num">
              {t('dbm:plan.rows')}
            </span>
            <span role="columnheader" className="dbm-num">
              {t('dbm:planCompare.costFactor')}
            </span>
            <span role="columnheader">{t('dbm:planCompare.statusCol')}</span>
          </div>
          {rows.map((row) => (
            <div
              key={row.key}
              role="row"
              className={`plan-cmp__row plan-cmp__row--${row.status}${row.estimateChanged ? ' plan-cmp__row--estimate' : ''}`}
              data-testid={`${testId}-row`}
              data-status={row.status}
              data-estimate={row.estimateChanged ? 'true' : undefined}
            >
              <NodeCell node={row.before} depth={row.depth} />
              <span role="cell" className="dbm-num">
                {num(row.before?.totalCost ?? null)}
              </span>
              <span role="cell" className="dbm-num">
                {num(row.before?.rows ?? null, 0)}
              </span>
              <NodeCell node={row.after} depth={row.depth} />
              <span role="cell" className="dbm-num">
                {num(row.after?.totalCost ?? null)}
              </span>
              <span role="cell" className="dbm-num">
                {num(row.after?.rows ?? null, 0)}
              </span>
              <span role="cell" className="dbm-num" data-testid={`${testId}-row-factor`}>
                {factor(row.costRatio)}
              </span>
              <span role="cell" className="plan-cmp__status">
                {statusText(row)}
              </span>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

/** The two stored plans of one query of one database, read and compared. */
export function PlanCompareLoader({
  entityId,
  signature,
  beforePlan,
  afterPlan,
  'data-testid': testId = 'plan-compare',
}: {
  readonly entityId: string;
  readonly signature: string;
  readonly beforePlan: string;
  readonly afterPlan: string;
  readonly 'data-testid'?: string;
}) {
  const before = useDbmRead(entityId, 'plan', { plan: beforePlan, signature }, (id, signal) =>
    getDbmPlan(id, beforePlan, signature, signal),
  );
  const after = useDbmRead(entityId, 'plan', { plan: afterPlan, signature }, (id, signal) =>
    getDbmPlan(id, afterPlan, signature, signal),
  );
  const beforeView = useMemo(
    () => (before.data === undefined ? null : planViewOf(before.data.data)),
    [before.data],
  );
  const afterView = useMemo(
    () => (after.data === undefined ? null : planViewOf(after.data.data)),
    [after.data],
  );
  return (
    <ReadState query={before} variant="block" data-testid={`${testId}-before-read`}>
      {() => (
        <ReadState query={after} variant="block" data-testid={`${testId}-after-read`}>
          {() => (
            <PlanCompare
              before={beforeView}
              after={afterView}
              beforeLabel={beforePlan}
              afterLabel={afterPlan}
              data-testid={testId}
            />
          )}
        </ReadState>
      )}
    </ReadState>
  );
}
