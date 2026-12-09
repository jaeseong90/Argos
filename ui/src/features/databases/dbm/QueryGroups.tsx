// SPDX-License-Identifier: Apache-2.0
//
// Top queries grouped by tags (docs/21 §1 "태그 3개까지 그룹", ADR-0011 C-323): the server groups the
// range's query statistics by up to three keys (database, user) and answers each group's totals
// (distinct queries, total and average time, share of the database's time, calls, rows, errors)
// with its top queries; a group opens to show them, each linked to its query page, and "all
// queries of this group" filters the plain list on the group's values. The other-queries group
// (beyond the poll's top 200) comes last and has no queries to list. Group values are collected
// names: SafeText only.
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  getDbmQueryGroups,
  useDbmRead,
  type DbmQueryGroup,
  type DbmQueryGroupKey,
  type DbmRange,
} from '../../../api/dbm';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import { textOrNull } from './adapters';
import { ReadState } from './parts';

/** The URL form of a grouping (`database,user`) as keys, unknown keys dropped. */
export function groupKeysOf(raw: string | null | undefined): DbmQueryGroupKey[] {
  if (raw === null || raw === undefined || raw === '') {
    return [];
  }
  const keys: DbmQueryGroupKey[] = [];
  for (const part of raw.split(',')) {
    if ((part === 'database' || part === 'user') && !keys.includes(part)) {
      keys.push(part);
    }
  }
  return keys.slice(0, 3);
}

/** A stable key of a group (its values; the other-queries group apart). */
export function groupId(group: DbmQueryGroup): string {
  return group.other
    ? '\u0000other'
    : `${group.database ?? '\u0001'}\u0000${group.user ?? '\u0001'}`;
}

export function QueryGroups({
  entityId,
  range,
  keys,
  apiSort,
  queryHref,
  onOpenGroup,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly keys: readonly DbmQueryGroupKey[];
  /** The API sort key (total_time_ms, calls, avg_ms, rows, errors). */
  readonly apiSort: string;
  readonly queryHref: (signature: string) => string;
  /** Lists every query of a group: the plain list filtered on its values. */
  readonly onOpenGroup: (filter: { database: string | null; user: string | null }) => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [open, setOpen] = useState<ReadonlySet<string>>(() => new Set());
  const groups = useDbmRead(
    entityId,
    'query-groups',
    { from: String(range.from), to: String(range.to), group_by: keys.join(','), sort: apiSort },
    (id, signal) =>
      getDbmQueryGroups(
        id,
        range,
        keys,
        { sort: `${apiSort}:desc`, perGroup: 5, limit: 50 },
        signal,
      ),
  );
  const toggle = (id: string): void => {
    setOpen((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };
  const ms = (v: number | null): string => (v === null ? '—' : format.duration(v));
  return (
    <ReadState query={groups} variant="table" data-testid="dbm-query-groups">
      {() => {
        const rows = groups.data?.data ?? [];
        if (rows.length === 0) {
          return (
            <p className="dbm-muted" data-testid="dbm-query-groups-none">
              {t('dbm:queries.empty')}
            </p>
          );
        }
        return (
          <div className="dbm-panel">
            <div className="dbm-group__head dbm-muted" aria-hidden="true">
              <span>{t('dbm:groups.group')}</span>
              <span className="dbm-num">{t('dbm:groups.queries')}</span>
              <span className="dbm-num">{t('dbm:queries.totalTime')}</span>
              <span className="dbm-num">{t('dbm:queries.timeShare')}</span>
              <span className="dbm-num">{t('dbm:queries.calls')}</span>
              <span className="dbm-num">{t('dbm:queries.avgTime')}</span>
            </div>
            <ul className="dbm-groups" data-testid="dbm-query-groups">
              {rows.map((g) => {
                const id = groupId(g);
                const isOpen = open.has(id);
                const database = textOrNull(g.database);
                const user = textOrNull(g.user);
                return (
                  <li
                    key={id}
                    className="dbm-group"
                    data-testid="dbm-query-group"
                    data-other={g.other ? 'true' : undefined}
                  >
                    <div className="dbm-group__head">
                      <span className="dbm-group__key">
                        {!g.other && (
                          <button
                            type="button"
                            className="db-cluster-toggle"
                            aria-expanded={isOpen}
                            aria-label={t(isOpen ? 'dbm:groups.close' : 'dbm:groups.open')}
                            onClick={() => {
                              toggle(id);
                            }}
                            data-testid="dbm-query-group-toggle"
                          />
                        )}
                        {g.other ? (
                          <span className="dbm-muted">{t('dbm:queries.other')}</span>
                        ) : (
                          <>
                            {keys.includes('database') && (
                              <span data-testid="dbm-query-group-database">
                                <span className="dbm-group__label">
                                  {t('dbm:groups.key.database')}{' '}
                                </span>
                                {database === null ? '—' : <SafeText value={database} mono />}
                              </span>
                            )}
                            {keys.includes('user') && (
                              <span data-testid="dbm-query-group-user">
                                <span className="dbm-group__label">
                                  {t('dbm:groups.key.user')}{' '}
                                </span>
                                {user === null ? '—' : <SafeText value={user} mono />}
                              </span>
                            )}
                          </>
                        )}
                      </span>
                      <span className="dbm-num" data-testid="dbm-query-group-queries">
                        {format.number(g.queries)}
                      </span>
                      <span className="dbm-num" data-testid="dbm-query-group-total">
                        {format.duration(g.total_time_ms)}
                      </span>
                      <span className="dbm-num">
                        {g.share === null ? '—' : `${format.number(g.share * 100, 1)}%`}
                      </span>
                      <span className="dbm-num" data-testid="dbm-query-group-calls">
                        {format.number(g.calls)}
                      </span>
                      <span className="dbm-num">{ms(g.avg_ms)}</span>
                    </div>
                    {isOpen && !g.other && (
                      <div className="dbm-group__body" data-testid="dbm-query-group-body">
                        {g.top.map((q) => {
                          const text = textOrNull(q.text);
                          return (
                            <div
                              key={q.signature}
                              className="dbm-group__query"
                              data-testid="dbm-query-group-query"
                            >
                              <Link to={queryHref(q.signature)} className="dbm-sql-cell">
                                {text === null ? (
                                  t('dbm:queries.textUnknown', { signature: q.signature })
                                ) : (
                                  <SafeText value={text} mono maxLines={1} />
                                )}
                              </Link>
                              <span className="dbm-num">{format.duration(q.total_time_ms)}</span>
                              <span className="dbm-num">{format.number(q.calls)}</span>
                              <span className="dbm-num">{ms(q.avg_ms)}</span>
                            </div>
                          );
                        })}
                        <button
                          type="button"
                          className="dbm-text-button"
                          onClick={() => {
                            onOpenGroup({ database, user });
                          }}
                          data-testid="dbm-query-group-all"
                        >
                          {t('dbm:groups.all', { count: g.queries })}
                        </button>
                      </div>
                    )}
                  </li>
                );
              })}
            </ul>
            {groups.data?.truncated === true && (
              <p className="dbm-muted" data-testid="dbm-query-groups-truncated">
                {t('dbm:groups.truncated', { count: rows.length })}
              </p>
            )}
          </div>
        );
      }}
    </ReadState>
  );
}
