// SPDX-License-Identifier: Apache-2.0
//
// Transaction explorer `/apps/:appId/explore` (docs/15 §9.13, ADR-0010 C-265 (2)): the analysis
// screen between a service and its slow requests. Its URL schema is the XLog's (XLogQ: time, kind,
// filters, sel, sort, cols), so the XLog selection and the service hub's "explore slow requests"
// open it with their conditions. Layout: title row (where it was opened from, back to the XLog with
// the same query, save view), the condition chip bar, then the facet panel beside the summary card
// and the list.
//
// Data, only through src/api: the list is the server search (`POST /apps/{appId}/transactions/
// search`, toTransactionSearchRequest: the same question as the XLog list), the facets and the
// error count come from the XLog summary (`POST /apps/{appId}/xlog/summary`) of the same conditions,
// and for the service and instance facets the summary without their own conditions. A range over
// the search's 24 hours is not requested (shorter ranges offered). Rows opened from here carry this
// URL as `back` and the shown order is remembered, so the detail's previous / next follow this list
// (ADR-0010 C-206). Collected strings through SafeText (SEC-60).
import { useQuery } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useLocation, useNavigate } from 'react-router';

import { errorInfo, isApiError, type ErrorInfo } from '../../api/errors';
import {
  exportTransactionsCsv,
  searchSortOf,
  searchTransactions,
  summarizeXlog,
  toTransactionSearchRequest,
  type XLogSearchQuery,
} from '../../api/transactionSearch';
import { Card } from '../../components/Card';
import { EmptyState, type StateAction } from '../../components/EmptyState';
import { NavIcon } from '../../components/NavIcon';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeLink } from '../../components/SafeLink';
import { useRegisterFilterLabels } from '../../routes/filterLabels';
import { useAppId } from '../../routes/navigation';
import { resolveForQuery } from '../../state/timeRange';
import { FILTER_MAX, XLogQ, type Filter, type TimeRange } from '../../state/urlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { transactionDetailUrl } from '../xlog/list/detailLink';
import { saveListContext } from '../xlog/list/listContext';

import { ConditionBar, type ConditionOption, type ConditionOptions } from './ConditionBar';
import { FacetPanel } from './FacetPanel';
import {
  averageComposition,
  conditionsAfterCellFilter,
  errorCount,
  exploreSummaryCall,
  groupRows,
  matchPercentile,
  rowTime,
  toggleCondition,
  userIdCollected,
  type ExploreRow,
  type GroupBy,
  type RowGroup,
} from './model/explore';
import { conditionNames, facetGroups, nameOf, type FacetRow } from './model/facets';
import { ResultList, type ListState } from './ResultList';
import { SavedViews } from './SavedViews';
import { SummaryCard } from './SummaryCard';

import './explore.css';

/** The search and the summary answer at most 24 hours (docs/14 §4.5, §4.6). */
export const EXPLORE_MAX_RANGE_MS = 24 * 60 * 60_000;
/** A relative range is resolved again at most once a minute. */
const RANGE_CLOCK_MS = 60_000;

/**
 * Height of everything on the page but the list's rows (top bar, header, condition bar, summary,
 * the list's toolbar and header, paddings), so the list fills the window and the page itself does
 * not scroll as well (review: "explore has two scrolls"). The list stays between these bounds.
 */
const LIST_CHROME_PX = 420;
const LIST_MIN_PX = 280;
const LIST_MAX_PX = 1200;

/** The list's height for the window's height. */
export function listHeightFor(windowHeight: number): number {
  return Math.min(LIST_MAX_PX, Math.max(LIST_MIN_PX, Math.round(windowHeight - LIST_CHROME_PX)));
}

/** The window's inner height, kept up to date on resize. */
function useWindowHeight(): number {
  const [height, setHeight] = useState(() => window.innerHeight);
  useEffect(() => {
    const onResize = (): void => {
      setHeight(window.innerHeight);
    };
    window.addEventListener('resize', onResize);
    return () => {
      window.removeEventListener('resize', onResize);
    };
  }, []);
  return height;
}

function csvErrorKind(info: ErrorInfo): 'limit' | 'rateLimited' | 'other' {
  if (info.code === 'limit_exceeded') {
    return 'limit';
  }
  return info.code === 'rate_limited' || info.status === 429 ? 'rateLimited' : 'other';
}

/** Key values the add-condition form offers: from the facets' summaries, then the rows. */
function optionsOf(
  names: ReadonlyMap<string, ReturnType<typeof nameOf>>,
  field: 'service' | 'instance' | 'error_class',
): ConditionOption[] {
  const out: ConditionOption[] = [];
  for (const [key, label] of names) {
    const [f, value] = key.split('\u0000');
    if (f === field && value !== undefined) {
      out.push({ value, label });
    }
  }
  return out.slice(0, 50);
}

export function ExplorePage() {
  const { t } = useTranslation(['common', 'explore']);
  const appIdOrNull = useAppId();
  const appId = appIdOrNull ?? 0;
  const location = useLocation();
  const navigate = useNavigate();
  const { state, set } = useUrlState(XLogQ);
  const time = useTimeRange(XLogQ);
  const dispatch = time.dispatch;
  const [groupBy, setGroupBy] = useState<GroupBy>('list');
  const [csvBusy, setCsvBusy] = useState(false);
  const [csvFailure, setCsvFailure] = useState<{ key: string; info: ErrorInfo } | null>(null);
  const [limitHint, setLimitHint] = useState(false);
  const listHeight = listHeightFor(useWindowHeight());

  // The range: the selection, else the URL range resolved at most once a minute.
  const clock = useClock(RANGE_CLOCK_MS);
  const timeKey = JSON.stringify(state.time);
  const range = useMemo(
    () => resolveForQuery(JSON.parse(timeKey) as TimeRange, clock, time.timeZone),
    [timeKey, clock, time.timeZone],
  );
  const rangeTooLong = state.sel === undefined && range.to - range.from > EXPLORE_MAX_RANGE_MS;
  const filtersKey = JSON.stringify(state.filters);
  const query = useMemo<XLogSearchQuery>(
    () => ({
      time: JSON.parse(timeKey) as TimeRange,
      kind: state.kind,
      filters: JSON.parse(filtersKey) as Filter[],
      sort: state.sort,
      sel: state.sel,
    }),
    [timeKey, state.kind, filtersKey, state.sort, state.sel],
  );
  const options = useMemo(() => ({ now: clock, timeZone: time.timeZone }), [clock, time.timeZone]);
  const call = useMemo(
    () => toTransactionSearchRequest(appId, query, null, options),
    [appId, query, options],
  );
  const sort = searchSortOf(state.sort);
  const ready = appIdOrNull !== null && !rangeTooLong;
  const searchEnabled = ready && !call.empty;
  const search = useQuery({
    queryKey: ['explore', 'search', appId, JSON.stringify(call.body)] as const,
    queryFn: ({ signal }) => searchTransactions(call, signal),
    enabled: searchEnabled,
    staleTime: 30_000,
  });

  // Summaries: the conditions, and without the service / instance conditions for their facets.
  // Equal bodies share one query (no own condition: one request).
  const summaryCalls = useMemo(
    () => ({
      base: exploreSummaryCall(appId, query, undefined, options),
      service: exploreSummaryCall(appId, query, 'service', options),
      instance: exploreSummaryCall(appId, query, 'instance', options),
    }),
    [appId, query, options],
  );
  const summaryQuery = (which: 'base' | 'service' | 'instance') => {
    const summaryCall = summaryCalls[which];
    return {
      queryKey: ['explore', 'summary', appId, JSON.stringify(summaryCall.body)] as const,
      queryFn: ({ signal }: { signal: AbortSignal }) => summarizeXlog(summaryCall, signal),
      enabled: ready && !summaryCall.empty,
      staleTime: 30_000,
    };
  };
  const baseSummary = useQuery(summaryQuery('base'));
  const serviceSummary = useQuery(summaryQuery('service'));
  const instanceSummary = useQuery(summaryQuery('instance'));

  const rows: readonly ExploreRow[] = useMemo(
    () => (searchEnabled ? (search.data?.data ?? []) : []),
    [searchEnabled, search.data],
  );
  const meta = searchEnabled ? search.data?.meta : undefined;
  const total = call.empty
    ? 0
    : typeof meta?.total === 'number'
      ? meta.total
      : search.isSuccess
        ? rows.length
        : null;
  const truncated = meta?.truncated === true || (total !== null && total > rows.length);
  const base = baseSummary.data?.data ?? null;
  const errors = errorCount({ rows, total, summary: base, filters: state.filters });
  const composition = averageComposition(rows);
  const groups = useMemo(
    () => (groupBy === 'list' ? null : groupRows(rows, groupBy)),
    [rows, groupBy],
  );
  const shownRows = useMemo(
    () => (groups === null ? rows : groups.flatMap((group) => group.rows)),
    [rows, groups],
  );

  // Names of the condition keys for the chips (here and in the shell's chip bar).
  const names = useMemo(
    () =>
      conditionNames(
        [base, serviceSummary.data?.data ?? null, instanceSummary.data?.data ?? null],
        rows,
      ),
    [base, serviceSummary.data, instanceSummary.data, rows],
  );
  const shellLabel = useCallback(
    (filter: { readonly field: string; readonly value: string }) =>
      nameOf(names, filter.field, filter.value),
    [names],
  );
  useRegisterFilterLabels(shellLabel);
  const conditionOptions = useMemo<ConditionOptions>(
    () => ({
      service: optionsOf(names, 'service'),
      instance: optionsOf(names, 'instance'),
      error_class: optionsOf(names, 'error_class'),
    }),
    [names],
  );

  const facets = facetGroups({
    base,
    withoutService: serviceSummary.data?.data ?? null,
    withoutInstance: instanceSummary.data?.data ?? null,
    errors,
    total,
    filters: state.filters,
  });
  const facetState: 'loading' | 'ready' | 'error' | 'idle' = !ready
    ? 'idle'
    : summaryCalls.base.empty
      ? 'ready'
      : baseSummary.isError
        ? 'error'
        : baseSummary.isPending
          ? 'loading'
          : 'ready';

  const writeFilters = (filters: Filter[]): void => {
    setLimitHint(false);
    set({ filters });
  };
  const onFacet = (row: FacetRow): void => {
    if (row.field === null || row.value === null) {
      return;
    }
    const next = toggleCondition(state.filters, row.field, row.value, row.field === 'error');
    if (next === null) {
      setLimitHint(true);
      return;
    }
    writeFilters(next);
  };

  const back = `${location.pathname}${location.search}`;
  const open = (row: ExploreRow): void => {
    const ms = rowTime(row);
    saveListContext({
      back,
      appId,
      query,
      rows: shownRows.flatMap((r) => {
        const ts = rowTime(r);
        return ts === null ? [] : [{ txId: r.tx_id, ts }];
      }),
      total,
      // A grouped order is this page's own: no next page continues it.
      nextCursor: groups === null ? (meta?.next_cursor ?? null) : null,
    });
    void navigate(transactionDetailUrl(appId, row.tx_id, ms ?? row.ts, back));
  };

  const searchKey = JSON.stringify(call.body);
  const csvError = csvFailure?.key === searchKey ? csvFailure.info : null;
  const exportCsvFile = (): void => {
    setCsvBusy(true);
    setCsvFailure(null);
    exportTransactionsCsv(call)
      .catch((error: unknown) => {
        setCsvFailure({
          key: searchKey,
          info: isApiError(error) ? errorInfo(error) : { status: 0 },
        });
      })
      .finally(() => {
        setCsvBusy(false);
      });
  };

  let listState: ListState;
  if (!ready) {
    listState = 'idle';
  } else if (call.empty) {
    listState = 'empty';
  } else if (search.isError) {
    listState = 'error';
  } else if (search.isPending) {
    listState = 'loading';
  } else {
    listState = rows.length === 0 ? 'empty' : 'ready';
  }

  const rangeEnd = range.to;
  const rangeActions: StateAction[] = [
    {
      label: t('explore:page.rangeLimit.last24h'),
      onClick: () => {
        dispatch({ type: 'absolute', from: rangeEnd - EXPLORE_MAX_RANGE_MS, to: rangeEnd });
      },
      primary: true,
      'data-testid': 'explore-range-last24h',
    },
    {
      label: t('explore:page.rangeLimit.last1h'),
      onClick: () => {
        dispatch({ type: 'preset', range: '1h' });
      },
      'data-testid': 'explore-range-last1h',
    },
  ];

  const xlogHref = `/apps/${String(appId)}/xlog${location.search}`;
  const csvKind = csvError === null ? null : csvErrorKind(csvError);
  const notes =
    call.unapplied.length === 0 && csvError === null ? null : (
      <>
        {call.unapplied.length === 0 ? null : (
          <Notice tone="warn" data-testid="explore-unapplied">
            {t('explore:conditions.unapplied', { count: call.unapplied.length })}
          </Notice>
        )}
        {csvKind === null || csvError === null ? null : (
          <Notice tone="error" live="assertive" data-testid="explore-csv-error">
            {csvKind === 'limit'
              ? t('explore:list.csvError.limit')
              : csvKind === 'rateLimited'
                ? t('explore:list.csvError.rateLimited', {
                    seconds: csvError.retryAfterSeconds ?? 0,
                  })
                : t('explore:list.csvError.other', { status: csvError.status ?? 0 })}
          </Notice>
        )}
      </>
    );

  return (
    <section
      className="explore-page"
      aria-labelledby="explore-title"
      data-testid="explore-page"
      data-state={listState}
    >
      <PageHeader
        title={t('explore:page.title')}
        titleId="explore-title"
        meta={
          // Only a list that came from an XLog selection says where it came from: for the time
          // range it repeated the description (round 3 review P2).
          state.sel === undefined ? undefined : (
            <span className="explore-origin" data-testid="explore-origin">
              {t('explore:page.fromSelection')}
            </span>
          )
        }
        actions={
          <>
            <SafeLink
              href={xlogHref}
              onNavigate={(path) => {
                void navigate(path);
              }}
              className="control-button"
              data-testid="explore-back-to-xlog"
            >
              {t('explore:page.backToXlog')}
            </SafeLink>
            <SavedViews
              appId={appId}
              state={state}
              onNavigate={(path) => {
                void navigate(path);
              }}
            />
          </>
        }
        description={t('explore:page.description')}
      />
      <ConditionBar
        filters={state.filters}
        kind={state.kind}
        sel={state.sel}
        names={names}
        options={conditionOptions}
        onFilters={writeFilters}
        onKind={(kind) => {
          set({ kind });
        }}
        onClearSelection={() => {
          set({ sel: undefined });
        }}
      />
      {limitHint ? (
        <Notice
          tone="warn"
          live="polite"
          onDismiss={() => {
            setLimitHint(false);
          }}
          data-testid="explore-filter-limit"
        >
          {t('explore:conditions.limit', { max: FILTER_MAX })}
        </Notice>
      ) : null}
      {rangeTooLong ? (
        <Card aria-label={t('explore:page.rangeLimit.title')}>
          <EmptyState
            icon={<NavIcon name="explore" />}
            title={t('explore:page.rangeLimit.title')}
            description={t('explore:page.rangeLimit.description')}
            actions={rangeActions}
            data-testid="explore-range-limit"
          />
        </Card>
      ) : (
        <div className="explore-body">
          <FacetPanel
            state={facetState}
            groups={facets}
            error={baseSummary.isError ? errorInfo(baseSummary.error) : null}
            onRetry={() => {
              void baseSummary.refetch();
            }}
            unapplied={summaryCalls.base.unapplied.length}
            userIdCollected={rows.length === 0 ? null : userIdCollected(rows)}
            onToggle={onFacet}
          />
          <div className="explore-main">
            <SummaryCard
              loading={listState === 'loading'}
              figures={{
                count: total,
                p50: matchPercentile({ rows, total, summary: base, sort, p: 0.5 }),
                p95: matchPercentile({ rows, total, summary: base, sort, p: 0.95 }),
                errors,
                composition,
                compositionComplete: !truncated,
              }}
            />
            <ResultList
              state={listState}
              rows={shownRows}
              groups={groups}
              total={total}
              truncated={truncated}
              sort={sort}
              groupBy={groupBy}
              onGroupBy={setGroupBy}
              onSort={(next) => {
                if (next !== state.sort) {
                  set({ sort: next });
                }
              }}
              filters={state.filters}
              onCellFilter={(cell) => {
                if (cell.field === 'kind') {
                  return;
                }
                const next = conditionsAfterCellFilter(state.filters, cell);
                if (next === null) {
                  setLimitHint(true);
                  return;
                }
                writeFilters(next);
              }}
              onGroupFilter={(group: RowGroup) => {
                if (group.filter === null) {
                  return;
                }
                const filter = group.filter;
                const next = toggleCondition(
                  state.filters,
                  filter.field,
                  String(filter.value),
                  filter.field === 'error',
                );
                if (next === null) {
                  setLimitHint(true);
                  return;
                }
                setGroupBy('list');
                writeFilters(next);
              }}
              cols={state.cols}
              onCols={(cols) => {
                set({ cols });
              }}
              onOpen={open}
              onExportCsv={rows.length > 0 ? exportCsvFile : undefined}
              csvBusy={csvBusy}
              error={search.isError ? errorInfo(search.error) : null}
              onRetry={() => {
                void search.refetch();
              }}
              impossible={call.empty}
              notes={notes}
              maxHeight={listHeight}
            />
          </div>
        </div>
      )}
    </section>
  );
}
