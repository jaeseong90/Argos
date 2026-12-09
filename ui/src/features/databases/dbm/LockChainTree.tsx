// SPDX-License-Identifier: Apache-2.0
//
// Lock chains of one activity snapshot (docs/21 §8 (2) "잠금 사슬 트리", ADR-0011 C-306): each root
// blocker (a session nobody blocks that blocks others) with the sessions waiting on it nested
// below, deepest waits first. The root carries the cause, so it is drawn first and marked (red
// band and a "Root blocker" pill, never colour alone); every row shows how many sessions wait
// behind it, how long it has waited, its state or wait event and its statement. A blocker that is
// not in the snapshot (another database, or the sample limit) is a placeholder root; a cycle (a
// deadlock in progress) is broken at its smallest id and marked. WAI-ARIA tree: one tab stop,
// Up/Down move, Left/Right collapse and expand, Home/End, Enter selects.
//
// Collected values (user, application, statement) are text only (SafeText).
import { useMemo, useRef, useState, type KeyboardEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { NavIcon } from '../../../components/NavIcon';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import { buildLockForest, flattenForest, type LockNode } from './lockTree';
import { elapsedMs, lockKeyOf, type ActiveSessionView } from './sessions';

export interface LockChainTreeProps {
  readonly sessions: readonly ActiveSessionView[];
  /** The snapshot time (epoch ms): waits are measured from it. */
  readonly at: number;
  readonly selectedId?: string | null;
  readonly onSelect?: (id: string) => void;
  /** The query page of a signature (null: no link). */
  readonly queryHref?: (signature: string) => string | null;
  readonly 'data-testid'?: string;
}

export function LockChainTree({
  sessions,
  at,
  selectedId = null,
  onSelect,
  queryHref,
  'data-testid': testId = 'dbm-lock-tree',
}: LockChainTreeProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const forest = useMemo(() => buildLockForest(sessions, lockKeyOf(at)), [sessions, at]);
  const [collapsed, setCollapsed] = useState<ReadonlySet<string>>(new Set());
  const rows = useMemo(() => flattenForest(forest.roots, collapsed), [forest, collapsed]);
  const [active, setActive] = useState(0);
  const listRef = useRef<HTMLDivElement>(null);

  if (forest.roots.length === 0) {
    return (
      <p className="dbm-muted" data-testid={`${testId}-empty`}>
        {t('dbm:locks.none')}
      </p>
    );
  }

  const focusRow = (index: number): void => {
    const clamped = Math.max(0, Math.min(rows.length - 1, index));
    setActive(clamped);
    const el = listRef.current?.querySelectorAll<HTMLElement>('[role="treeitem"]')[clamped];
    el?.focus();
  };
  const toggle = (node: LockNode<ActiveSessionView>, open: boolean): void => {
    setCollapsed((prev) => {
      const next = new Set(prev);
      if (open) {
        next.delete(node.id);
      } else {
        next.add(node.id);
      }
      return next;
    });
  };
  const onKey = (event: KeyboardEvent<HTMLElement>, index: number): void => {
    const node = rows[index];
    if (node === undefined) {
      return;
    }
    const open = node.children.length > 0 && !collapsed.has(node.id);
    switch (event.key) {
      case 'ArrowDown':
        focusRow(index + 1);
        break;
      case 'ArrowUp':
        focusRow(index - 1);
        break;
      case 'Home':
        focusRow(0);
        break;
      case 'End':
        focusRow(rows.length - 1);
        break;
      case 'ArrowRight':
        if (node.children.length > 0 && !open) {
          toggle(node, true);
        } else if (open) {
          focusRow(index + 1);
        }
        break;
      case 'ArrowLeft':
        if (open) {
          toggle(node, false);
        } else if (node.depth > 0) {
          for (let i = index - 1; i >= 0; i -= 1) {
            if ((rows[i]?.depth ?? 0) < node.depth) {
              focusRow(i);
              break;
            }
          }
        }
        break;
      case 'Enter':
      case ' ':
        if (node.session !== null) {
          onSelect?.(node.id);
        }
        break;
      default:
        return;
    }
    event.preventDefault();
  };

  return (
    <div data-testid={testId} data-roots={forest.roots.length} data-blocked={forest.blockedCount}>
      {forest.cycles.length > 0 && (
        <p className="dbm-muted" data-testid={`${testId}-cycles`}>
          {t('dbm:locks.cycles', { count: forest.cycles.length })}
        </p>
      )}
      <div className="dbm-lock dbm-lock-head" aria-hidden="true">
        <span>{t('dbm:locks.session')}</span>
        <span className="dbm-num">{t('dbm:locks.waiting')}</span>
        <span className="dbm-num">{t('dbm:locks.waited')}</span>
        <span>{t('dbm:locks.state')}</span>
        <span>{t('dbm:locks.statement')}</span>
      </div>
      <div className="dbm-locks" role="tree" aria-label={t('dbm:locks.title')} ref={listRef}>
        {rows.map((node, index) => {
          const s = node.session;
          const root = node.depth === 0;
          const hasChildren = node.children.length > 0;
          const open = hasChildren && !collapsed.has(node.id);
          const waited = root ? node.maxWaitMs : node.waitMs;
          const href =
            s?.signature !== null && s?.signature !== undefined && queryHref !== undefined
              ? queryHref(s.signature)
              : null;
          const classes = lockRowClass(root && hasChildren, selectedId === node.id);
          return (
            <div
              key={`${node.id}-${String(index)}`}
              role="treeitem"
              aria-level={node.depth + 1}
              aria-expanded={hasChildren ? open : undefined}
              aria-selected={selectedId === node.id}
              tabIndex={index === active ? 0 : -1}
              className={classes}
              onKeyDown={(event) => {
                onKey(event, index);
              }}
              onClick={() => {
                setActive(index);
                if (s !== null) {
                  onSelect?.(node.id);
                }
              }}
              data-testid="dbm-lock-row"
              data-id={node.id}
              data-depth={node.depth}
              data-root={root && hasChildren ? 'true' : undefined}
            >
              <span className="dbm-lock__who">
                <span
                  className="dbm-lock__indent"
                  style={{ width: `${String(node.depth * 16)}px` }}
                  aria-hidden="true"
                />
                {hasChildren ? (
                  <button
                    type="button"
                    className="dbm-lock__toggle"
                    tabIndex={-1}
                    aria-label={open ? t('dbm:locks.collapse') : t('dbm:locks.expand')}
                    onClick={(event) => {
                      event.stopPropagation();
                      toggle(node, !open);
                    }}
                  >
                    <NavIcon name={open ? 'chevron-down' : 'chevron-right'} />
                  </button>
                ) : (
                  <span className="dbm-lock__toggle" aria-hidden="true" />
                )}
                {root && hasChildren && (
                  <span aria-hidden="true">
                    <NavIcon name="lock" />
                  </span>
                )}
                <span className="dbm-lock__id">{node.id}</span>
                {root && hasChildren && (
                  <span className="dbm-lock__role dbm-lock__role--root" data-testid="dbm-lock-root">
                    {t('dbm:locks.rootBlocker')}
                  </span>
                )}
                {node.inCycle && (
                  <span
                    className="dbm-lock__role dbm-lock__role--cycle"
                    data-testid="dbm-lock-cycle"
                  >
                    {t('dbm:locks.cycle')}
                  </span>
                )}
                {s === null && <span className="dbm-muted">{t('dbm:locks.notInSnapshot')}</span>}
                {s !== null && s.user !== null && (
                  <span className="dbm-muted">
                    <SafeText value={s.user} />
                  </span>
                )}
              </span>
              <span className="dbm-num" data-testid="dbm-lock-waiting">
                {node.blockedTotal > 0 ? format.number(node.blockedTotal) : '—'}
              </span>
              <span className="dbm-num" data-testid="dbm-lock-waited">
                {waited === null ? '—' : format.duration(waited)}
              </span>
              <span>
                {s === null ? (
                  '—'
                ) : s.waitEvent !== null ? (
                  <SafeText value={s.waitEvent} mono />
                ) : (
                  t(`dbm:sessionState.${s.state}`)
                )}
                {s !== null && s.state === 'idle_in_transaction' && s.transactionStart !== null && (
                  <span className="dbm-muted">
                    {' · '}
                    {t('dbm:locks.txOpen', {
                      duration: format.duration(elapsedMs(s.transactionStart, at) ?? 0),
                    })}
                  </span>
                )}
              </span>
              <span className="dbm-lock__text">
                {s === null || s.text === null ? (
                  <span className="dbm-muted">—</span>
                ) : href !== null ? (
                  <Link
                    to={href}
                    onClick={(event) => {
                      event.stopPropagation();
                    }}
                    tabIndex={-1}
                  >
                    <SafeText value={s.text} maxLines={1} mono />
                  </Link>
                ) : (
                  <SafeText value={s.text} maxLines={1} mono />
                )}
              </span>
            </div>
          );
        })}
      </div>
      {forest.omitted > 0 && (
        <p className="dbm-muted" data-testid={`${testId}-omitted`}>
          {t('dbm:locks.omitted', { count: forest.omitted })}
        </p>
      )}
    </div>
  );
}

/** The class names of a lock-tree row. */
function lockRowClass(rootBlocker: boolean, selected: boolean): string {
  return ['dbm-lock', rootBlocker ? 'dbm-lock--root' : '', selected ? 'dbm-lock--selected' : '']
    .filter((c) => c !== '')
    .join(' ');
}
