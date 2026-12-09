// SPDX-License-Identifier: Apache-2.0
//
// SQL statement detail /apps/:appId/stats/sql/:sqlId (docs/15 §9.7, 05 §2.5-3, WO-36): totals
// (executions, execution and fetch time, connection wait), the trend with bucket-estimated
// percentiles (C-14) and event markers, the calling services with their count and share, the
// instance distribution (raw window), the split by JDBC target, the normalized SQL and the SQL
// text (CodeBlock: text nodes only, SEC-61; truncation noted), the related transactions ("profiled
// transactions only") and the XLog with `f.sql`. The connection wait is not attributed per
// statement yet (ADR-0010 C-178 (2)): the server sends null and the screen says "Not measurable",
// never 0.
import { useCallback, useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate, useParams } from 'react-router';

import { getSqlStats, type SqlDetail, type SqlStats } from '../../../api/stats';
import { untrusted } from '../../../api/untrusted';
import type { TimeRange as ChartRange } from '../../../charts/chartModel';
import { Card } from '../../../components/Card';
import { CodeBlock } from '../../../components/CodeBlock';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { DbTargetName } from '../../../components/DbTargetName';
import { SafeLink } from '../../../components/SafeLink';
import { useAppId } from '../../../routes/navigation';
import { carriedState, CommonQ, type Filter } from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { formatValue } from '../../../utils/format';
import { useDbmQueryHrefs } from '../../databases/dbm/apmLinks';
import { BreakdownTable } from '../common/BreakdownTable';
import { EstimatedBadge } from '../common/cells';
import { numberColumn } from '../common/columns';
import { statsKey, useEventMarkers, useStatsQuery, useStatsRange } from '../common/data';
import {
  DetailLinks,
  InlineValue,
  RawWindowNote,
  rawWindowCovers,
  routeKey,
  SummaryItem,
} from '../common/DetailParts';
import { fillSlots } from '../common/Headline';
import { useNamedInstanceRows } from '../common/instances';
import { serviceHref, sqlListHref, xlogAtRangeHref, xlogHref } from '../common/links';
import { PartialNotices, SourceTip } from '../common/ListControls';
import { xlogFilters } from '../common/model';
import { RelatedTxList } from '../common/RelatedTxList';
import { StatsScreen, type StatsScreenState } from '../common/StatsScreen';
import { TrendChart } from '../common/TrendChart';
import { errorRateTone } from '../services/hub/hubModel';

/** The text with its runs of white space as one space (the captured text vs the normalized one). */
function squash(text: string): string {
  return text.replace(/\s+/g, ' ').trim();
}

/**
 * The key figures of a statement over its JDBC targets (`by_db`, one row per target): the average
 * time (total / executions), the p95 (of the only target; with several targets the slowest one,
 * since percentiles of different targets do not add up), the errors and the error rate.
 */
export function sqlTotals(detail: SqlDetail | null): {
  readonly avgMs: number | null;
  readonly p95Ms: number | null;
  readonly errors: number | null;
  readonly errorRate: number | null;
} {
  if (detail === null) {
    return { avgMs: null, p95Ms: null, errors: null, errorRate: null };
  }
  const total = detail.exec_ms_total + detail.fetch_ms_total;
  let p95: number | null = null;
  let errors: number | null = null;
  for (const row of detail.by_db) {
    if (row.p95_ms !== null && Number.isFinite(row.p95_ms)) {
      p95 = p95 === null ? row.p95_ms : Math.max(p95, row.p95_ms);
    }
    errors = (errors ?? 0) + row.errors;
  }
  return {
    avgMs: detail.count > 0 ? total / detail.count : null,
    p95Ms: p95,
    errors,
    errorRate: errors === null || detail.count === 0 ? null : errors / detail.count,
  };
}

/** The tone of an error figure by its rate (errorRateTone), undefined when neutral. */
function detailErrorTone(rate: number | null): 'down' | 'warn' | undefined {
  const tone = errorRateTone(rate);
  return tone === 'neutral' ? undefined : tone;
}

export function SqlDetailPage() {
  const { t, i18n } = useTranslation(['common', 'stats']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const navigate = useNavigate();
  const appId = useAppId();
  const params = useParams();
  const sqlId = routeKey(params.sqlId);
  const { state } = useUrlState(CommonQ);
  const time = useTimeRange(CommonQ);
  const dispatch = time.dispatch;
  const range = useStatsRange(state.time);
  const kind = state.kind;
  const enabled = appId !== null && sqlId !== null;

  const query = useStatsQuery<SqlDetail>(
    statsKey('sql-detail', { appId, range, kind, extra: { sqlId } }),
    (signal) => getSqlStats({ appId: appId ?? 0, range, kind, sqlId: sqlId ?? '' }, signal),
    enabled,
  );
  const markers = useEventMarkers(appId, range);
  const detail = query.data;
  const id = appId ?? 0;
  const carried = useMemo(() => carriedState(state), [state]);
  // The DB query page of this statement when database monitoring knows it (ADR-0011 C-306).
  const dbmIds = useMemo(() => (sqlId === null ? [] : [sqlId]), [sqlId]);
  const dbmHref = useDbmQueryHrefs(appId, dbmIds, carried).get(sqlId ?? '');
  const ownFilter = useMemo<Filter[]>(
    () => (sqlId === null ? [] : [{ field: 'sql', op: 'eq', value: untrusted(sqlId) }]),
    [sqlId],
  );
  const filters = useMemo(() => xlogFilters(ownFilter, state.filters), [ownFilter, state.filters]);
  const instances = useNamedInstanceRows(appId, detail?.by_instance);
  const env = state.env;
  const xlogAt = useCallback(
    (window: ChartRange) => xlogAtRangeHref(appId ?? 0, window, { kind, env }, filters),
    [appId, kind, env, filters],
  );
  const onZoom = useCallback(
    (from: number, to: number) => {
      dispatch({ type: 'chartDrag', from, to });
    },
    [dispatch],
  );
  const estimated = detail?.estimated === true;
  const totals = useMemo(() => sqlTotals(detail), [detail]);
  const rawCovers = detail !== null && rawWindowCovers(detail.raw_window, range);
  const dbColumns = useMemo<DataTableColumn<SqlStats>[]>((): DataTableColumn<SqlStats>[] => {
    const all: DataTableColumn<SqlStats>[] = [
      {
        id: 'db',
        header: t('stats:columns.db'),
        value: (row) => row.db.target,
        // The data source name or the URL's host and database; the full URL in the tooltip.
        render: (row) => <DbTargetName db={row.db} mono />,
        hideable: false,
        width: 160,
        grow: 1,
      },
      numberColumn({
        id: 'count',
        header: t('stats:columns.countExecutions'),
        unit: 'count',
        value: (row) => row.count,
        sortable: true,
        rangeFilter: false,
      }),
      numberColumn({
        id: 'errors',
        header: t('stats:columns.errors'),
        unit: 'count',
        value: (row) => row.errors,
        sortable: true,
        rangeFilter: false,
      }),
      numberColumn({
        id: 'sum_ms',
        header: t('stats:columns.sum_ms'),
        unit: 'ms',
        value: (row) => row.sum_ms,
        sortable: true,
        rangeFilter: false,
      }),
      numberColumn({
        id: 'avg_ms',
        header: t('stats:columns.avg_ms'),
        unit: 'ms',
        value: (row) => row.avg_ms,
        sortable: true,
        rangeFilter: false,
      }),
      numberColumn({
        id: 'p95_ms',
        header: t('stats:columns.p95_ms'),
        unit: 'ms',
        value: (row) => row.p95_ms,
        sortable: true,
        rangeFilter: false,
        estimated,
      }),
    ];
    // Six columns, all shown: no column chooser.
    return all.map((column) => ({ ...column, hideable: false }));
  }, [t, estimated]);

  let pageState: StatsScreenState;
  if (!enabled) {
    pageState = 'empty';
  } else if (query.status === 'ready' && detail !== null) {
    pageState = detail.count === 0 ? 'empty' : 'ready';
  } else {
    pageState = query.status === 'error' ? 'error' : 'loading';
  }

  return (
    <StatsScreen
      testId="stats-sql-detail"
      title={t('stats:sql.detailTitle')}
      description={t('stats:sql.detailDescription')}
      titleAside={query.meta === null ? undefined : <SourceTip meta={query.meta} />}
      state={pageState}
      range={range}
      error={query.error}
      onRetry={query.retry}
      onNarrowRange={() => {
        dispatch({ type: 'preset', range: '1h' });
      }}
      refreshing={query.refreshing}
      loadingVariant="chart"
      headerActions={
        <>
          <DetailLinks
            backHref={sqlListHref(id, carried)}
            xlogHref={enabled ? xlogHref(id, carried, filters) : null}
          />
          {dbmHref === undefined ? null : (
            <SafeLink
              href={dbmHref}
              onNavigate={(path) => {
                void navigate(path);
              }}
              data-testid="stats-sql-dbm-link"
            >
              {t('stats:sql.dbmOpen')}
            </SafeLink>
          )}
        </>
      }
      empty={
        enabled
          ? {
              title: t('stats:sql.detailEmptyTitle'),
              description: t('stats:state.emptyDescription'),
              onWidenRange: () => {
                dispatch({ type: 'zoomOut' });
              },
            }
          : {
              title: t('stats:state.invalidKeyTitle'),
              description: t('stats:state.invalidKeyDescription'),
            }
      }
    >
      {detail === null ? null : (
        <>
          <PartialNotices meta={query.meta} />
          <Card aria-label={t('stats:sql.summaryLabel')} compact>
            {/* Key figures (round 3 review P2/P3): how often, how fast, how often it failed and
                what it cost; the connection wait (not measured per statement) is a note. */}
            <dl className="stats-kpis" data-testid="stats-sql-summary">
              <SummaryItem
                label={t('stats:sql.count')}
                value={detail.count}
                unit="count"
                data-testid="stats-sql-count"
              />
              <SummaryItem
                label={t('stats:sql.avg')}
                value={totals.avgMs}
                unit="ms"
                data-testid="stats-sql-avg"
              />
              <SummaryItem
                label={t('stats:columns.p95_ms')}
                labelSuffix={estimated ? <EstimatedBadge /> : undefined}
                value={totals.p95Ms}
                unit="ms"
                data-testid="stats-sql-p95"
                sub={
                  detail.by_db.length > 1
                    ? t('stats:sql.p95Slowest', { count: detail.by_db.length })
                    : undefined
                }
              />
              <SummaryItem
                label={t('stats:columns.errors')}
                value={totals.errors}
                unit="count"
                // Coloured by the error rate (1 % / 5 %), like the external call detail; a few
                // failures among many executions stay neutral (round 4 review P1).
                tone={detailErrorTone(totals.errorRate)}
                data-testid="stats-sql-errors"
                sub={
                  totals.errorRate === null
                    ? undefined
                    : t('stats:sql.errorRate', {
                        rate: formatValue(totals.errorRate, 'ratio', locale),
                      })
                }
              />
              <SummaryItem
                label={t('stats:sql.total')}
                value={detail.exec_ms_total + detail.fetch_ms_total}
                unit="ms"
                data-testid="stats-sql-total"
                sub={fillSlots(t('stats:sql.totalParts'), {
                  exec: (
                    <InlineValue
                      value={detail.exec_ms_total}
                      unit="ms"
                      data-testid="stats-sql-exec"
                    />
                  ),
                  fetch: (
                    <InlineValue
                      value={detail.fetch_ms_total}
                      unit="ms"
                      data-testid="stats-sql-fetch"
                    />
                  ),
                })}
              />
            </dl>
            <p className="stats-kpis-note" data-testid="stats-sql-wait-note">
              {fillSlots(t('stats:sql.waitNote'), {
                wait: (
                  <InlineValue
                    value={detail.wait_ms_total}
                    unit="ms"
                    measured={detail.wait_ms_total !== null}
                    data-testid="stats-sql-wait"
                  />
                ),
              })}
              {detail.wait_ms_total === null ? ` ${t('stats:sql.waitNotMeasured')}` : null}
            </p>
          </Card>
          <Card title={t('stats:sql.normalized')} data-testid="stats-sql-statement">
            <CodeBlock
              value={detail.sql_normalized}
              language="sql"
              foldLines={6}
              label={t('stats:sql.normalized')}
              data-testid="stats-sql-normalized"
            />
            {/* The captured text only when it says more than the normalized statement. */}
            {squash(detail.sql_text) === squash(detail.sql_normalized) &&
            !detail.sql_truncated ? null : (
              <details className="stats-sql-captured" data-testid="stats-sql-text-section">
                <summary data-testid="stats-sql-text-toggle">{t('stats:sql.textShow')}</summary>
                {detail.sql_truncated ? (
                  <p className="stats-note stats-detail-note" data-testid="stats-sql-truncated">
                    {t('stats:sql.truncated')}
                  </p>
                ) : null}
                <CodeBlock
                  value={detail.sql_text}
                  language="sql"
                  label={t('stats:sql.text')}
                  data-testid="stats-sql-text"
                />
              </details>
            )}
          </Card>
          <TrendChart
            series={detail.series}
            meta={query.meta}
            range={range}
            markers={markers}
            estimated={estimated}
            // The error rate on its own axis: errors drawn on the count axis are invisible
            // next to thousands of executions (round 3 review P2).
            volume={['count', 'error_rate']}
            latency={['avg_ms', 'p95_ms']}
            xlogAt={xlogAt}
            onZoom={onZoom}
            volumeTitle={t('stats:sql.trendVolume')}
            countLabel={t('stats:trend.executions')}
          />
          {rawCovers ? null : <RawWindowNote window={detail.raw_window} range={range} />}
          <div className="stats-detail-pair">
            <BreakdownTable
              tableId="stats-by-service"
              title={t('stats:breakdown.byService')}
              nameHeader={t('stats:columns.service')}
              rows={detail.by_service}
              metrics={['count', 'share']}
              countHeader={t('stats:columns.countExecutions')}
              href={(row) => serviceHref(id, row.id, carried)}
              mono
              emptyText={t('stats:breakdown.rawEmpty')}
              actions={
                rawCovers ? <RawWindowNote window={detail.raw_window} range={range} /> : undefined
              }
            />
            <BreakdownTable
              tableId="stats-by-instance"
              title={t('stats:breakdown.byInstance')}
              nameHeader={t('stats:columns.instance')}
              rows={instances.rows}
              metrics={['count', 'share', 'avg_ms']}
              countHeader={t('stats:columns.countExecutions')}
              emptyText={t('stats:breakdown.rawEmpty')}
            />
          </div>
          <Card
            title={t('stats:breakdown.byDb')}
            flush
            className="stats-detail-card"
            data-testid="stats-by-db-section"
          >
            <DataTable
              tableId="stats-by-db"
              caption={t('stats:breakdown.byDb')}
              columns={dbColumns}
              rows={detail.by_db}
              rowKey={(row) => row.db.db_id}
              dataComplete
              density="dense"
              showRowCount={false}
              empty={{ title: t('stats:breakdown.empty') }}
            />
          </Card>
          <RelatedTxList
            appId={id}
            tableId="stats-related-tx"
            title={t('stats:related.title')}
            rows={detail.related_tx.items}
            profiledOnly
            emptyText={t('stats:related.empty')}
            instanceNames={instances.names}
            actions={
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  void navigate(xlogHref(id, carried, filters));
                }}
                data-testid="stats-related-xlog"
              >
                {t('stats:related.allInXlog')}
              </button>
            }
          />
        </>
      )}
    </StatsScreen>
  );
}
