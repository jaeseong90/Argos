// SPDX-License-Identifier: Apache-2.0
//
// An execution plan as a node table with tree indentation (docs/21 §8 (3) "노드 표·트리", ADR-0011
// C-306): operation with its kind icon, the table and index it touches, its share of the plan's
// cost (own cost over the sum of own costs, a bar and a percentage), total cost and estimated rows.
// The costliest node is marked (amber band and a pill), so "where does this plan spend" is one
// glance. Picking a node shows all its properties below (filters, join conditions, predicates).
// Every engine's plan arrives through planTree.ts, so the four engines read alike.
//
// Operation names, objects and property values come from the database: text only (SafeText).
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { NavIcon, type NavIconName } from '../../../components/NavIcon';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import {
  costliestNode,
  costShares,
  planRows,
  type PlanCategory,
  type PlanNode,
  type PlanView,
} from './planTree';

const CATEGORY_ICON: Readonly<Record<PlanCategory, NavIconName>> = {
  scan: 'plan-scan',
  index: 'plan-index',
  join: 'plan-join',
  sort: 'plan-sort',
  aggregate: 'plan-aggregate',
  other: 'plan-other',
};

export interface PlanTreeViewProps {
  readonly plan: PlanView;
  readonly 'data-testid'?: string;
}

function findNode(root: PlanNode, id: string): PlanNode | null {
  const stack: PlanNode[] = [root];
  while (stack.length > 0) {
    const node = stack.pop();
    if (node === undefined) {
      break;
    }
    if (node.id === id) {
      return node;
    }
    stack.push(...node.children);
  }
  return null;
}

export function PlanTreeView({ plan, 'data-testid': testId = 'dbm-plan-tree' }: PlanTreeViewProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [collapsed, setCollapsed] = useState<ReadonlySet<string>>(new Set());
  const [selected, setSelected] = useState<string | null>(null);
  const shares = useMemo(() => costShares(plan.root), [plan]);
  const costliest = useMemo(() => costliestNode(plan.root), [plan]);
  const rows = useMemo(() => planRows(plan.root, collapsed), [plan, collapsed]);
  const picked = selected === null ? null : findNode(plan.root, selected);
  const toggle = (id: string): void => {
    setCollapsed((prev) => {
      const next = new Set(prev);
      if (next.has(id)) {
        next.delete(id);
      } else {
        next.add(id);
      }
      return next;
    });
  };
  return (
    <div className="dbm-panel" data-testid={testId} data-nodes={plan.nodeCount}>
      <div className="dbm-facts">
        <span className="dbm-fact">
          <span className="dbm-fact__label">{t('dbm:plan.totalCost')}</span>
          <span className="dbm-num" data-testid={`${testId}-total`}>
            {plan.totalCost === null ? '—' : format.number(plan.totalCost, 2)}
          </span>
        </span>
        <span className="dbm-fact">
          <span className="dbm-fact__label">{t('dbm:plan.nodes')}</span>
          <span className="dbm-num">{format.number(plan.nodeCount)}</span>
        </span>
        {costliest !== null && (
          <span className="dbm-fact" data-testid={`${testId}-costliest`}>
            <span className="dbm-fact__label">{t('dbm:plan.costliest')}</span>
            <SafeText value={costliest.operation} />
            {costliest.object !== null && (
              <span className="dbm-plan__object">
                <SafeText value={costliest.object} />
              </span>
            )}
          </span>
        )}
      </div>
      <div role="table" aria-label={t('dbm:plan.title')} className="dbm-plan">
        <div role="row" className="dbm-plan-row dbm-plan-row--head">
          <span role="columnheader">{t('dbm:plan.operation')}</span>
          <span role="columnheader">{t('dbm:plan.costShare')}</span>
          <span role="columnheader" className="dbm-num">
            {t('dbm:plan.cost')}
          </span>
          <span role="columnheader" className="dbm-num">
            {t('dbm:plan.ownCost')}
          </span>
          <span role="columnheader" className="dbm-num">
            {t('dbm:plan.rows')}
          </span>
        </div>
        {rows.map(({ node, depth, hasChildren }) => {
          const share = shares.get(node.id) ?? null;
          const open = hasChildren && !collapsed.has(node.id);
          const isCostliest = costliest !== null && costliest.id === node.id;
          const own =
            node.ownCost ??
            (node.totalCost === null
              ? null
              : Math.max(
                  0,
                  node.totalCost - node.children.reduce((sum, c) => sum + (c.totalCost ?? 0), 0),
                ));
          const classes = planRowClass(isCostliest, selected === node.id);
          return (
            <div
              key={node.id}
              role="row"
              className={classes}
              data-testid="dbm-plan-row"
              data-node={node.id}
              data-category={node.category}
              data-costliest={isCostliest ? 'true' : undefined}
              aria-selected={selected === node.id}
            >
              <span role="cell" className="dbm-plan__op">
                <span
                  style={{ width: `${String(depth * 14)}px`, flex: 'none' }}
                  aria-hidden="true"
                />
                {hasChildren ? (
                  <button
                    type="button"
                    className="dbm-lock__toggle"
                    aria-expanded={open}
                    aria-label={open ? t('dbm:locks.collapse') : t('dbm:locks.expand')}
                    onClick={() => {
                      toggle(node.id);
                    }}
                  >
                    <NavIcon name={open ? 'chevron-down' : 'chevron-right'} />
                  </button>
                ) : (
                  <span className="dbm-lock__toggle" aria-hidden="true" />
                )}
                <span aria-hidden="true">
                  <NavIcon name={CATEGORY_ICON[node.category]} />
                </span>
                <button
                  type="button"
                  className="dbm-text-button dbm-plan__name"
                  onClick={() => {
                    setSelected((prev) => (prev === node.id ? null : node.id));
                  }}
                  data-testid="dbm-plan-node"
                >
                  <SafeText value={node.operation} />
                </button>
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
                {isCostliest && (
                  <span className="dbm-pending" data-testid="dbm-plan-costliest">
                    {t('dbm:plan.costliestPill')}
                  </span>
                )}
              </span>
              <span role="cell" className="dbm-share">
                {share === null ? (
                  <span className="dbm-muted">—</span>
                ) : (
                  <>
                    <span className="dbm-share__track" aria-hidden="true">
                      <span
                        className="dbm-share__fill"
                        style={{
                          width: `${String(Math.min(100, share * 100))}%`,
                          display: 'block',
                        }}
                      />
                    </span>
                    <span className="dbm-share__value" data-testid="dbm-plan-share">
                      {format.number(share * 100, 1)}%
                    </span>
                  </>
                )}
              </span>
              <span role="cell" className="dbm-num">
                {node.totalCost === null ? '—' : format.number(node.totalCost, 2)}
              </span>
              <span role="cell" className="dbm-num">
                {own === null ? '—' : format.number(own, 2)}
              </span>
              <span role="cell" className="dbm-num">
                {node.rows === null ? '—' : format.number(node.rows)}
              </span>
            </div>
          );
        })}
      </div>
      {picked !== null && (
        <section aria-label={t('dbm:plan.details')} data-testid={`${testId}-details`}>
          <h3 className="dbm-install__purpose">
            <SafeText value={picked.operation} />
          </h3>
          {picked.details.length === 0 ? (
            <p className="dbm-muted">{t('dbm:plan.noDetails')}</p>
          ) : (
            <dl className="dbm-plan-details">
              {picked.details.map(([name, value], i) => (
                <div key={String(i)} style={{ display: 'contents' }}>
                  <dt>
                    <SafeText value={name} />
                  </dt>
                  <dd>
                    <SafeText value={value} maxLines={6} />
                  </dd>
                </div>
              ))}
            </dl>
          )}
        </section>
      )}
    </div>
  );
}

/** The class names of a plan row. */
function planRowClass(costliest: boolean, selected: boolean): string {
  return [
    'dbm-plan-row',
    costliest ? 'dbm-plan-row--costliest' : '',
    selected ? 'dbm-plan-row--selected' : '',
  ]
    .filter((c) => c !== '')
    .join(' ');
}
