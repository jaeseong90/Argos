// SPDX-License-Identifier: Apache-2.0
//
// One group tab of the XLog drag analysis (ADR-0011 C-331 (3)(5), docs/15 §9.3): the selection's
// transactions grouped by service, instance, user, IP address, trace or error class on the server
// (GET /xlog/groups, xlogGroupsApi.ts), as a table of key or name, count, errors, average, maximum
// and sum of the perspective's value, sorted by count. A row's button filters the transaction list
// by that value (the URL f= filter of the field) and goes back to the list tab.
//
// States (docs/15 §6.7): idle (no selection), loading, the table, empty, error (retry), and "not
// collected" for user or IP in an application whose collection mode is masked or off (SEC-138):
// a plain statement, not an error. Keys and names are collected text: SafeText only (SEC-60).
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import type { XLogSearchQuery } from '../../../api/transactionSearch';
import { untrusted } from '../../../api/untrusted';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { FILTER_MAX, type Filter } from '../../../state/urlState';
import { isCountField, isYField, type YField } from '../../../xlog/perspective';
import { useXLogFormat } from '../../../xlog/useXLogFormat';
import { selectionKey } from '../list/TxListPanel';
import { UnappliedFilters } from '../list/UnappliedFilters';

import {
  fetchXLogGroups,
  isNotCollected,
  toXlogGroupsRequest,
  type XLogGroup,
  type XLogGroupBy,
} from './xlogGroupsApi';

import './groups.css';

/** Tabs of the panel (the transaction list is TxListPanel). */
export type GroupTab = Exclude<XLogGroupBy, 'status'>;

/** The URL filter field of a grouping (api/transactionSearch.ts vocabulary). */
export const GROUP_FILTER_FIELD: Readonly<Record<GroupTab, string>> = {
  service: 'service',
  instance: 'instance',
  user: 'user',
  ip: 'remote_ip',
  trace: 'trace',
  error: 'error_class',
};

/**
 * The filters after choosing a group row: the field's `eq` filters are replaced by the row's
 * value (one value: the list then shows exactly that group); null when the URL already holds the
 * most filters and the value would be a new one.
 */
export function filtersForGroup(
  filters: readonly Filter[],
  tab: GroupTab,
  key: string,
): Filter[] | null {
  const field = GROUP_FILTER_FIELD[tab];
  const kept = filters.filter((f) => !(f.field === field && f.op === 'eq'));
  if (kept.length >= FILTER_MAX) {
    return null;
  }
  return [...kept, { field, op: 'eq', value: untrusted(key) }];
}

export type GroupsState = 'idle' | 'loading' | 'ready' | 'empty' | 'error' | 'notCollected';

export interface XLogGroupsPanelProps {
  readonly appId: number;
  /** The XLog URL state: range, kind, filters, the selection and its y perspective. */
  readonly query: XLogSearchQuery;
  readonly tab: GroupTab;
  /** Applies the filters of a chosen row (the page also returns to the list tab). */
  readonly onFilter: (filters: Filter[]) => void;
}

export function XLogGroupsPanel({ appId, query, tab, onFilter }: XLogGroupsPanelProps) {
  const { t } = useTranslation(['common', 'xlog']);
  const format = useXLogFormat();
  const yField: YField = isYField(query.y) ? query.y : 'elapsed';
  const call = toXlogGroupsRequest(appId, query, tab);
  const enabled = call !== null && !call.empty;
  const groups = useQuery({
    queryKey: queryKeys.screen('xlog-groups', {
      appId,
      range:
        call === null
          ? { from: 0, to: 0 }
          : { from: Date.parse(call.query.from), to: Date.parse(call.query.to) },
      kind: query.kind,
      filters: query.filters,
      extra: { sel: selectionKey(query), y: yField, group: tab },
    }),
    queryFn: ({ signal }) => {
      if (call === null) {
        throw new Error('no selection');
      }
      return fetchXLogGroups(call, signal);
    },
    enabled,
    // The client's retry rule (api/queryClient.ts): a 400 such as "not collected" is not retried.
    staleTime: 30_000,
  });

  const value = (v: number | null): string => {
    if (v === null) {
      return '–';
    }
    return isCountField(yField) ? format.count(Math.round(v * 10) / 10) : format.duration(v);
  };

  let state: GroupsState;
  if (call === null) state = 'idle';
  else if (call.empty) state = 'empty';
  else if (groups.isError) state = isNotCollected(groups.error) ? 'notCollected' : 'error';
  else if (groups.data === undefined) state = 'loading';
  else state = groups.data.data.groups.length === 0 ? 'empty' : 'ready';

  let body;
  if (state === 'idle') {
    body = <p className="xlog-groups__muted">{t('xlog:groups.idle')}</p>;
  } else if (state === 'loading') {
    body = <LoadingState variant="table" rows={5} data-testid="xlog-groups-loading" />;
  } else if (state === 'notCollected') {
    body = (
      <Notice
        tone="info"
        title={t('xlog:groups.notCollected.title')}
        data-testid="xlog-groups-not-collected"
      >
        {t(`xlog:groups.notCollected.${tab === 'ip' ? 'ip' : 'user'}`)}
      </Notice>
    );
  } else if (state === 'error') {
    body = (
      <ErrorState
        compact
        error={errorInfo(groups.error)}
        onRetry={() => {
          void groups.refetch();
        }}
        data-testid="xlog-groups-error"
      />
    );
  } else if (state === 'empty' || groups.data === undefined) {
    body = (
      <EmptyState
        compact
        title={t('xlog:groups.empty.title')}
        description={t('xlog:groups.empty.description')}
        data-testid="xlog-groups-empty"
      />
    );
  } else {
    const data = groups.data.data;
    body = (
      <>
        {data.truncated ? (
          <p className="xlog-groups__muted" role="note" data-testid="xlog-groups-truncated">
            {t('xlog:groups.truncated', { shown: data.groups.length, total: data.total })}
          </p>
        ) : null}
        <table className="xlog-groups__table" data-testid="xlog-groups-table">
          <caption className="visually-hidden">
            {t('xlog:groups.caption', { group: t(`xlog:groups.tab.${tab}`) })}
          </caption>
          <thead>
            <tr>
              <th scope="col" className="xlog-groups__key-col">
                {t(`xlog:groups.column.key.${tab}`)}
              </th>
              <th scope="col">{t('xlog:groups.column.count')}</th>
              <th scope="col">{t('xlog:groups.column.errors')}</th>
              <th scope="col">{t('xlog:groups.column.avg')}</th>
              <th scope="col">{t('xlog:groups.column.max')}</th>
              <th scope="col">{t('xlog:groups.column.sum')}</th>
            </tr>
          </thead>
          <tbody>
            {data.groups.map((group) => (
              <GroupRow
                key={group.key}
                group={group}
                tab={tab}
                value={value}
                count={format.count}
                onChoose={() => {
                  const next = filtersForGroup(query.filters, tab, group.key);
                  if (next !== null) {
                    onFilter(next);
                  }
                }}
                chooseLabel={t('xlog:groups.filterBy')}
              />
            ))}
          </tbody>
        </table>
      </>
    );
  }

  return (
    <section
      className="xlog-groups"
      aria-label={t('xlog:groups.title', { group: t(`xlog:groups.tab.${tab}`) })}
      data-testid="xlog-groups"
      data-state={state}
      data-group={tab}
    >
      {yField !== 'elapsed' ? (
        <p className="xlog-groups__muted" data-testid="xlog-groups-unit">
          {t('xlog:groups.valueOf', { measure: t(`xlog:perspective.${yField}`) })}
        </p>
      ) : null}
      <UnappliedFilters
        unapplied={call?.unapplied ?? []}
        title={t('xlog:groups.unapplied')}
        data-testid="xlog-groups-unapplied"
      />
      {body}
    </section>
  );
}

interface GroupRowProps {
  readonly group: XLogGroup;
  readonly tab: GroupTab;
  readonly value: (v: number | null) => string;
  readonly count: (v: number) => string;
  readonly onChoose: () => void;
  readonly chooseLabel: string;
}

function GroupRow({ group, tab, value, count, onChoose, chooseLabel }: GroupRowProps) {
  // A name for id keys (service, instance, error class); the key itself otherwise.
  const shown = group.label !== null && group.label !== '' ? group.label : group.key;
  return (
    <tr data-testid="xlog-groups-row" data-key={group.key} data-count={group.count}>
      <th scope="row" className="xlog-groups__key">
        <button
          type="button"
          className="xlog-groups__choose"
          title={chooseLabel}
          onClick={onChoose}
          data-testid={`xlog-groups-choose-${tab}`}
        >
          <SafeText value={shown} />
        </button>
      </th>
      <td>{count(group.count)}</td>
      <td className={group.errors > 0 ? 'xlog-groups__errors' : undefined}>
        {count(group.errors)}
      </td>
      <td>{value(group.avg)}</td>
      <td>{value(group.max)}</td>
      <td>{value(group.sum)}</td>
    </tr>
  );
}
