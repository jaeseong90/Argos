// SPDX-License-Identifier: Apache-2.0
//
// The JDBC resource issues tab of the SQL screen (docs/15 §9.7 "JDBC 자원 문제", ADR-0011 C-310,
// `GET /apps/{appId}/jdbc-issues`, range at most 7 days: a longer URL range reads its last 7 days
// and says so):
// - the head: six per-kind pills (transactions with the kind, complete counts from every
//   transaction; the two severe kinds in the danger tint), the connections held long right now
//   (per pool) and the sample note (the groups come from profiled transactions only);
// - the groups by kind, statement, pool or service (`group=`), each row opening the XLog with
//   `f.jdbc_issue=<kind>` and an example transaction link;
// - the connections held outside a transaction (batches and schedulers, agent events).
// Statements, pools, services and targets are collected text: SafeText only.
import { useCallback, useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import {
  getJdbcIssues,
  JDBC_ISSUES_RANGE_MAX_MS,
  type JdbcIssueGroup,
  type JdbcIssues,
} from '../../../api/jdbcIssues';
import type { StatsRange } from '../../../api/stats';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { Notice } from '../../../components/Notice';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { ValueText } from '../../../components/ValueText';
import { useFormat } from '../../../i18n/format';
import { useAppId } from '../../../routes/navigation';
import { carriedState, JDBC_ISSUE_GROUP_BY, SqlQ, type Filter } from '../../../state/urlState';
import { useUrlState } from '../../../state/useUrlState';
import { statsKey, useStatsQuery, useStatsRange } from '../common/data';
import { transactionHref, xlogHref } from '../common/links';
import { StatsScreen, type StatsScreenState } from '../common/StatsScreen';

import './jdbcIssues.css';

type GroupBy = (typeof JDBC_ISSUE_GROUP_BY)[number];
type Kind = keyof JdbcIssues['totals'];

/** Pill order of docs/15 §9.7 (the severe two first). */
export const JDBC_PILL_KINDS: readonly Kind[] = [
  'connection_not_closed',
  'commit_missing',
  'connection_held_long',
  'statement_not_closed',
  'resultset_not_closed',
  'fetch_excess',
];

/** Kinds shown in the danger tint. */
const SEVERE: ReadonlySet<string> = new Set(['connection_not_closed', 'commit_missing']);

const EMPTY_GROUPS: readonly JdbcIssueGroup[] = [];

/** The query range clamped to the endpoint's 7 days (the newest 7 days of a longer range). */
export function clampJdbcRange(range: StatsRange): { range: StatsRange; clamped: boolean } {
  if (range.to - range.from <= JDBC_ISSUES_RANGE_MAX_MS) {
    return { range, clamped: false };
  }
  return { range: { from: range.to - JDBC_ISSUES_RANGE_MAX_MS, to: range.to }, clamped: true };
}

/** Whether the answer has nothing at all (no issue, nothing held now or outside transactions). */
export function jdbcIssuesEmpty(data: JdbcIssues): boolean {
  return (
    JDBC_PILL_KINDS.every((kind) => data.totals[kind] === 0) &&
    data.groups.length === 0 &&
    data.held_long_now.length === 0 &&
    data.outside_tx.length === 0
  );
}

/** The XLog filters of a group: its kind, and its service for a service group. */
export function jdbcGroupFilters(group: JdbcIssueGroup): Filter[] {
  const filters: Filter[] = [{ field: 'jdbc_issue', op: 'eq', value: untrusted(group.kind) }];
  if (group.service_id !== undefined) {
    filters.push({ field: 'service', op: 'eq', value: untrusted(group.service_id) });
  }
  return filters;
}

export function JdbcIssuesTab({ tabs }: { readonly tabs: ReactNode }) {
  const { t } = useTranslation(['common', 'stats']);
  const navigate = useNavigate();
  const format = useFormat();
  const appId = useAppId();
  const { state, set } = useUrlState(SqlQ);
  const groupBy: GroupBy = state.group;
  const statsRange = useStatsRange(state.time);
  const { range, clamped } = clampJdbcRange(statsRange);
  const carried = useMemo(() => carriedState(state), [state]);
  const query = useStatsQuery<JdbcIssues>(
    statsKey('jdbc-issues', { appId, range, kind: state.kind, extra: { group: groupBy } }),
    (signal) => {
      if (appId === null) {
        throw new Error('no application');
      }
      return getJdbcIssues({ appId, from: range.from, to: range.to, groupBy }, signal);
    },
    appId !== null,
  );
  const data = query.data;
  let screenState: StatsScreenState;
  if (query.status === 'loading') {
    screenState = 'loading';
  } else if (query.status === 'error') {
    screenState = 'error';
  } else if (data === null || jdbcIssuesEmpty(data)) {
    screenState = 'empty';
  } else {
    screenState = 'ready';
  }
  const kindLabel = (kind: Kind): string => t(`common:term.jdbcIssue.kind.${kind}`);
  const groups = data?.groups ?? EMPTY_GROUPS;
  const open = useCallback(
    (path: string): void => {
      void navigate(path);
    },
    [navigate],
  );

  const columns = useMemo<DataTableColumn<JdbcIssueGroup>[]>(() => {
    const cols: DataTableColumn<JdbcIssueGroup>[] = [
      {
        id: 'kind',
        header: t('stats:jdbc.columns.kind'),
        value: (g) => t(`common:term.jdbcIssue.kind.${g.kind}`),
        width: 170,
        hideable: false,
        render: (g) => (
          <span
            className={`jdbc-kind${SEVERE.has(g.kind) ? ' jdbc-kind--severe' : ''}`}
            data-testid="jdbc-issue-group-kind"
            data-kind={g.kind}
          >
            {t(`common:term.jdbcIssue.kind.${g.kind}`)}
          </span>
        ),
      },
    ];
    if (groupBy === 'sql' || groupBy === 'pool') {
      cols.push({
        id: 'name',
        header: t('stats:jdbc.columns.name'),
        value: (g) => g.sql_normalized ?? g.pool ?? null,
        grow: 2,
        // The grouping key is the row's identity, and the column only exists after the grouping
        // switch: DataTable keeps the visible columns of its first render, so a hideable column
        // added later would stay hidden.
        hideable: false,
        render: (g) =>
          g.sql_normalized !== undefined ? (
            <SafeText value={g.sql_normalized} mono data-testid="jdbc-issue-group-sql" />
          ) : (
            <SafeText value={g.pool ?? null} data-testid="jdbc-issue-group-pool" />
          ),
      });
    }
    if (groupBy === 'service') {
      cols.push({
        id: 'service',
        header: t('stats:jdbc.columns.service'),
        value: (g) => g.service ?? null,
        grow: 2,
        hideable: false,
        render: (g) => (
          <SafeText value={g.service ?? null} data-testid="jdbc-issue-group-service" />
        ),
      });
    }
    cols.push(
      {
        id: 'db',
        header: t('stats:jdbc.columns.db'),
        value: (g) => g.db ?? null,
        width: 200,
        render: (g) => <SafeText value={g.db ?? null} mono />,
      },
      {
        id: 'count',
        header: t('stats:jdbc.columns.count'),
        kind: 'count',
        value: (g) => g.count,
        width: 96,
      },
      {
        id: 'transactions',
        header: t('stats:jdbc.columns.transactions'),
        kind: 'count',
        value: (g) => g.transactions,
        width: 110,
      },
      {
        id: 'max_held_ms',
        header: t('stats:jdbc.columns.maxHeld'),
        kind: 'ms',
        value: (g) => g.max_held_ms ?? null,
        width: 110,
      },
      {
        id: 'max_rows',
        header: t('stats:jdbc.columns.maxRows'),
        kind: 'count',
        value: (g) => g.max_rows ?? null,
        width: 100,
      },
      {
        id: 'first_ts',
        header: t('stats:jdbc.columns.first'),
        kind: 'datetime',
        value: (g) => g.first_ts,
        defaultHidden: true,
      },
      {
        id: 'last_ts',
        header: t('stats:jdbc.columns.last'),
        kind: 'datetime',
        value: (g) => g.last_ts,
      },
      {
        id: 'example',
        header: t('stats:jdbc.columns.example'),
        value: (g) => g.example_tx_id,
        width: 120,
        render: (g) =>
          appId === null ? null : (
            <SafeLink
              href={transactionHref(appId, g.example_tx_id, g.example_ts)}
              onNavigate={open}
              data-testid="jdbc-issue-group-example"
            >
              {t('stats:jdbc.example')}
            </SafeLink>
          ),
      },
      {
        id: 'has_stack',
        header: t('stats:jdbc.columns.stack'),
        value: (g) => (g.has_stack ? t('stats:jdbc.stackYes') : t('stats:jdbc.stackNo')),
        width: 110,
      },
    );
    return cols;
  }, [t, groupBy, appId, open]);

  const heldNow = data?.held_long_now ?? [];
  const heldTotal = heldNow.reduce((sum, row) => sum + row.count, 0);
  const outside = data?.outside_tx ?? [];

  return (
    <StatsScreen
      testId="stats-jdbc-issues"
      title={t('stats:sql.title')}
      titleAside={tabs}
      description={t('stats:jdbc.description')}
      state={screenState}
      range={range}
      error={query.error}
      onRetry={query.retry}
      refreshing={query.refreshing}
      framed
      framedLabel={t('stats:jdbc.caption')}
      headerActions={
        appId === null ? undefined : (
          <SafeLink
            href={xlogHref(appId, carried, [
              { field: 'jdbc_issue', op: 'eq', value: untrusted('true') },
            ])}
            onNavigate={open}
            data-testid="stats-jdbc-open-xlog"
          >
            {t('stats:openXlog')}
          </SafeLink>
        )
      }
      lead={
        <div className="jdbc-head" data-testid="stats-jdbc-head">
          <ul className="jdbc-pills" aria-label={t('stats:jdbc.totalsLabel')}>
            {JDBC_PILL_KINDS.map((kind) => {
              const count = data?.totals[kind] ?? null;
              return (
                <li
                  key={kind}
                  className={`jdbc-pill${SEVERE.has(kind) ? ' jdbc-pill--severe' : ''}${
                    count !== null && count > 0 ? ' jdbc-pill--active' : ''
                  }`}
                  data-testid={`stats-jdbc-total-${kind}`}
                  data-count={count ?? ''}
                >
                  <span className="jdbc-pill__label">{kindLabel(kind)}</span>
                  <ValueText value={count} unit="count" />
                </li>
              );
            })}
          </ul>
          <div className="jdbc-held" data-testid="stats-jdbc-held-now" data-count={heldTotal}>
            <span>{t('stats:jdbc.heldNow', { count: heldTotal })}</span>
            {heldNow.slice(0, 5).map((row) => (
              <span key={`${String(row.instance_id)}-${row.pool}`} className="jdbc-held__pool">
                <SafeText value={row.pool} /> <ValueText value={row.count} unit="count" />
              </span>
            ))}
          </div>
          {clamped ? (
            <Notice tone="info" data-testid="stats-jdbc-clamped">
              {t('stats:jdbc.clamped')}
            </Notice>
          ) : null}
          {query.meta?.retention_exceeded === true ? (
            <Notice tone="info" data-testid="partial-retention">
              {t('stats:jdbc.retention')}
            </Notice>
          ) : null}
        </div>
      }
      empty={{
        title: t('stats:jdbc.emptyTitle'),
        description: t('stats:jdbc.emptyDescription'),
      }}
      controls={
        <Segmented<GroupBy>
          ariaLabel={t('stats:jdbc.groupLabel')}
          value={groupBy}
          onChange={(group) => {
            set({ group });
          }}
          dense
          data-testid="stats-jdbc-group"
          options={JDBC_ISSUE_GROUP_BY.map((value) => ({
            value,
            label: t(`stats:jdbc.group.${value}`),
            'data-testid': `stats-jdbc-group-${value}`,
          }))}
        />
      }
    >
      <p className="jdbc-sample-note" data-testid="stats-jdbc-sample-note">
        {t('stats:jdbc.sampleNote')}
      </p>
      <DataTable
        tableId="stats-jdbc-issues-groups"
        caption={t('stats:jdbc.caption')}
        columns={columns}
        rows={groups}
        rowKey={(g) =>
          `${g.kind}\u0000${g.sql_id ?? ''}\u0000${g.pool ?? ''}\u0000${g.service_id ?? ''}`
        }
        rowAttributes={(g) => ({ 'data-kind': g.kind })}
        truncated={query.meta?.truncated === true}
        loading={query.refreshing}
        onRowOpen={(g) => {
          if (appId !== null) {
            open(xlogHref(appId, carried, jdbcGroupFilters(g)));
          }
        }}
        empty={{ title: t('stats:jdbc.groupsEmpty') }}
      />
      <Card
        title={t('stats:jdbc.outsideTitle')}
        titleAs="h3"
        description={t('stats:jdbc.outsideDescription')}
        data-testid="stats-jdbc-outside"
        compact
      >
        {outside.length === 0 ? (
          <p className="jdbc-muted" data-testid="stats-jdbc-outside-empty">
            {t('stats:jdbc.outsideEmpty')}
          </p>
        ) : (
          <ul className="jdbc-outside">
            {outside.map((row) => (
              <li key={`${row.ts}-${String(row.instance_id)}`} data-testid="stats-jdbc-outside-row">
                <SafeText value={row.pool} />
                <span>
                  {t('stats:jdbc.outsideHeld', { seconds: row.held_s, count: row.count })}
                </span>
                <span className="jdbc-muted">
                  {t('stats:jdbc.outsideInstance', { id: row.instance_id })}
                </span>
                <span className="jdbc-muted">{format.dateTime(Date.parse(row.ts))}</span>
              </li>
            ))}
          </ul>
        )}
      </Card>
    </StatsScreen>
  );
}
