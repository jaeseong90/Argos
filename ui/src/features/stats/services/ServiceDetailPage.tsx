// SPDX-License-Identifier: Apache-2.0
//
// Service detail /apps/:appId/stats/services/:serviceId as the hub of the analysis flow (docs/15
// §9.13 "서비스 상세(허브)", ADR-0010 C-265 (1); 05 §2.5-2, WO-36):
//
// - head: the location trail (application › services › name), the title, pills (error rate,
//   Apdex, version and deploy time), the links back to the list and to the XLog, and the primary
//   button "Explore slow requests" (the explorer with this service and ≥ 1 s);
// - four key signal cards (requests, error rate, p50/p95/p99, time composition) with deploys;
// - "where the time went" (SQL / external / rest of the average request) with the version
//   comparison (`stats-by-version`, T-ACPT-04) and the latency distribution from XLog points;
// - tabs (`tab=`): SQL, external calls, error groups, instances, representative transactions, and
//   on the right the dependencies (databases and hosts the service calls);
// - the trend (`stats-trend`, `stats-trend-latency`) with the event markers, outage shading, drag →
//   range and point → XLog;
// - under the title a one-line headline (p95 and its change, errors, the biggest cost, the most
//   run statement) and the source of the figures behind an info icon (docs/15 §13.1, C-271).
//
// The detail answer decides the page state; every side request (services list row, SQL list,
// XLog points, searches, instances) fails on its own inside its card. No baseline series:
// services/{id} has none (WO-36 plan, PM question 3).
import { useQuery } from '@tanstack/react-query';
import { useCallback, useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { useParams } from 'react-router';

import { listApps } from '../../../api/apps';
import { queryKeys } from '../../../api/queryKeys';
import { getServiceStats, type ServiceDetail, type StatsBreakdown } from '../../../api/stats';
import type { TransactionSearchRow } from '../../../api/transactionSearch';
import { untrusted } from '../../../api/untrusted';
import type { TimeRange as ChartRange } from '../../../charts/chartModel';
import { CopyValueButton } from '../../../components/CopyValueButton';
import { SafeText } from '../../../components/SafeText';
import { useAppId } from '../../../routes/navigation';
import {
  buildUrl,
  carriedQuery,
  carriedState,
  defaultState,
  ServiceDetailQ,
  StatsListQ,
  type Filter,
} from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { statsKey, useEventMarkers, useStatsQuery, useStatsRange } from '../common/data';
import { DetailLinks, routeKey } from '../common/DetailParts';
import { useInstanceNames } from '../common/instances';
import {
  errorGroupHref,
  exploreHref,
  externalHref,
  instanceHref,
  mapHref,
  servicesHref,
  sqlHref,
  transactionHref,
  xlogAtRangeHref,
  xlogHref,
} from '../common/links';
import { PartialNotices, SourceTip } from '../common/ListControls';
import { xlogFilters } from '../common/model';
import { StatsScreen, type StatsScreenState } from '../common/StatsScreen';
import { TrendChart } from '../common/TrendChart';

import { Dependencies } from './hub/Dependencies';
import {
  rawRange,
  useLatencyHistogram,
  useRepresentativeTx,
  useServiceRow,
  useWindowSqlRows,
} from './hub/hubData';
import { ExploreButton, HubPills, HubTrail } from './hub/HubHeader';
import { HubHeadline } from './hub/HubHeadline';
import {
  databaseDependencies,
  headerVersion,
  hostDependencies,
  hubSqlRows,
  requestRate,
  seriesTotal,
  SLOW_REQUEST_MS,
  timeComposition,
  versionComparison,
} from './hub/hubModel';
import { HubSkeleton } from './hub/HubSkeleton';
import { HubTabs, type HubTab } from './hub/HubTabs';
import { LatencyHistogramCard } from './hub/LatencyHistogramCard';
import { SignalCards } from './hub/SignalCards';
import { TimeBreakdown } from './hub/TimeBreakdown';

import './hub/serviceHub.css';

/** How far back the version table looks for deploys before the range. */
const DEPLOY_LOOKBACK_MS = 30 * 24 * 3_600_000;
/** The most events GET /apps/{appId}/events answers (docs/14 §4.12). */
const EVENTS_CAP = 1000;

export function ServiceDetailPage() {
  const { t } = useTranslation(['common', 'stats']);
  const appId = useAppId();
  const params = useParams();
  const serviceId = routeKey(params.serviceId);
  const { state, set } = useUrlState(ServiceDetailQ);
  const time = useTimeRange(ServiceDetailQ);
  const dispatch = time.dispatch;
  const range = useStatsRange(state.time);
  const kind = state.kind;
  const enabled = appId !== null && serviceId !== null;
  const tab: HubTab = state.tab;

  const query = useStatsQuery<ServiceDetail>(
    statsKey('service', { appId, range, kind, extra: { serviceId } }),
    (signal) =>
      getServiceStats({ appId: appId ?? 0, range, kind, serviceId: serviceId ?? '' }, signal),
    enabled,
  );
  const markers = useEventMarkers(appId, range);
  // Deploys of the 30 days up to the range's end: a version deployed before the range shows its
  // deploy time in the version table instead of "Before the range" (round 3 review P2).
  const lookback = useMemo(
    () => ({ from: range.to - DEPLOY_LOOKBACK_MS, to: range.to }),
    [range.to],
  );
  const deployHistory = useEventMarkers(appId, lookback);
  // Since when the deploys are known: the lookback start, or the oldest event of a full answer
  // (the server sends at most 1,000 events, newest first).
  const deploysKnownSince = useMemo(
    () =>
      deployHistory.length >= EVENTS_CAP
        ? Math.min(...deployHistory.map((marker) => marker.ts))
        : lookback.from,
    [deployHistory, lookback.from],
  );
  const detail = query.data;
  const rawSpan = useMemo(() => rawRange(detail?.raw_window), [detail?.raw_window]);

  // Side requests: each fails on its own (the card shows '—' or a compact notice).
  const service = useServiceRow(appId, range, kind, serviceId);
  const row = service.row;
  const sqlList = useWindowSqlRows(appId, rawSpan, kind, (detail?.top_sql.length ?? 0) > 0);
  const histogram = useLatencyHistogram(appId, serviceId, rawSpan, kind);
  const p50 = row?.p50_ms ?? histogram.data?.p50 ?? null;
  const representative = useRepresentativeTx(
    appId,
    serviceId,
    rawSpan,
    kind,
    p50,
    tab === 'transactions',
  );
  const instanceNames = useInstanceNames(appId);
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
    enabled: appId !== null,
  });
  const app = appId === null ? undefined : apps.data?.data.find((a) => a.app_id === appId);

  const carried = useMemo(() => carriedState(state), [state]);
  const ownFilter = useMemo<Filter[]>(
    () => (serviceId === null ? [] : [{ field: 'service', op: 'eq', value: untrusted(serviceId) }]),
    [serviceId],
  );
  const filters = useMemo(() => xlogFilters(ownFilter, state.filters), [ownFilter, state.filters]);
  const env = state.env;
  const xlogAt = useCallback(
    (span: ChartRange) => xlogAtRangeHref(appId ?? 0, span, { kind, env }, filters),
    [appId, kind, env, filters],
  );
  const onZoom = useCallback(
    (from: number, to: number) => {
      dispatch({ type: 'chartDrag', from, to });
    },
    [dispatch],
  );
  const id = appId ?? 0;
  const versionHref = useCallback(
    (version: StatsBreakdown) =>
      xlogHref(id, carried, [
        ...filters,
        { field: 'version', op: 'eq', value: untrusted(version.id) },
      ]),
    [id, carried, filters],
  );

  // Figures of the range (the detail series is the source of the counts).
  const count = detail === null ? 0 : seriesTotal(detail.series.count);
  const errors =
    detail === null || detail.series.errors === null ? null : seriesTotal(detail.series.errors);
  const errorRate = row?.error_rate ?? (errors === null || count <= 0 ? null : errors / count);
  const composition = useMemo(() => timeComposition(row), [row]);
  const versions = useMemo(
    () => versionComparison(detail?.by_version ?? [], deployHistory),
    [detail?.by_version, deployHistory],
  );
  const version = useMemo(
    () => headerVersion(detail?.by_version ?? [], markers),
    [detail?.by_version, markers],
  );
  const sqlRows = useMemo(
    () => hubSqlRows(detail?.top_sql ?? [], sqlList.data),
    [detail?.top_sql, sqlList.data],
  );
  const databases = useMemo(
    () => databaseDependencies(detail?.top_sql ?? [], sqlList.data, row?.sql_time_ratio ?? null),
    [detail?.top_sql, sqlList.data, row?.sql_time_ratio],
  );
  const hosts = useMemo(
    () => hostDependencies(detail?.top_external ?? [], row?.ext_time_ratio ?? null),
    [detail?.top_external, row?.ext_time_ratio],
  );

  // The histogram's window is the raw window; when it is shorter than the range, the explorer
  // link carries that window so that its count is the one shown.
  const clipped = rawSpan !== null && (rawSpan.from > range.from || rawSpan.to < range.to);
  const slowHref =
    serviceId === null
      ? ''
      : exploreHref(id, carried, serviceId, {
          minMs: SLOW_REQUEST_MS,
          ...(clipped
            ? { time: { kind: 'absolute' as const, from: rawSpan.from, to: rawSpan.to } }
            : {}),
        });
  const explore =
    serviceId === null ? null : exploreHref(id, carried, serviceId, { minMs: SLOW_REQUEST_MS });

  const links = useMemo(
    () => ({
      sql: (sqlId: string) => sqlHref(id, sqlId, carried),
      external: (hostId: string) => externalHref(id, hostId, carried),
      errorGroup: (groupId: string) => errorGroupHref(id, groupId, carried),
      instance: (instanceId: number) => instanceHref(id, instanceId, carried),
      transaction: (tx: TransactionSearchRow) => transactionHref(id, tx.tx_id, tx.ts),
    }),
    [id, carried],
  );
  const databaseHref = useCallback(
    (dbId: string) =>
      buildUrl(`/apps/${String(id)}/stats/sql`, StatsListQ, {
        ...defaultState(StatsListQ),
        ...carried,
        filters: [{ field: 'db', op: 'eq', value: untrusted(dbId) }],
      }),
    [id, carried],
  );
  const appQuery = carriedQuery(carried);
  const appHref = `/apps/${String(id)}/dashboard${appQuery === '' ? '' : `?${appQuery}`}`;

  let pageState: StatsScreenState;
  if (!enabled) {
    pageState = 'empty';
  } else if (query.status === 'ready' && detail !== null) {
    pageState = count === 0 ? 'empty' : 'ready';
  } else {
    pageState = query.status === 'error' ? 'error' : 'loading';
  }

  return (
    <StatsScreen
      testId="stats-service-detail"
      title={
        detail === null ? (
          t('stats:services.detailTitle')
        ) : (
          <span className="stats-title-copy">
            <SafeText value={detail.service} mono data-testid="stats-service-name" />
            <CopyValueButton
              value={detail.service}
              label={t('stats:services.copyName')}
              data-testid="stats-service-name-copy"
            />
          </span>
        )
      }
      trail={
        enabled ? (
          <HubTrail
            app={<SafeText value={app?.name ?? String(id)} />}
            appHref={appHref}
            listHref={servicesHref(id, carried)}
            current={<SafeText value={detail?.service ?? null} mono />}
          />
        ) : undefined
      }
      description={t('stats:hub.description')}
      titleAside={
        detail === null || pageState !== 'ready' ? undefined : (
          <>
            <HubPills
              row={row}
              errorRate={errorRate}
              version={version}
              versionCount={detail.by_version.length}
            />
            <SourceTip meta={query.meta} />
          </>
        )
      }
      headline={
        detail === null || pageState !== 'ready' ? undefined : (
          <HubHeadline
            row={row}
            errorRate={errorRate}
            errors={errors}
            composition={composition}
            sqlRows={sqlRows}
            range={range}
          />
        )
      }
      state={pageState}
      range={range}
      error={query.error}
      onRetry={query.retry}
      onNarrowRange={() => {
        dispatch({ type: 'preset', range: '1h' });
      }}
      refreshing={query.refreshing}
      loadingVariant="chart"
      skeleton={<HubSkeleton />}
      headerActions={
        <>
          <DetailLinks
            backHref={servicesHref(id, carried)}
            xlogHref={enabled ? xlogHref(id, carried, filters) : null}
          />
          {explore === null ? null : <ExploreButton href={explore} />}
        </>
      }
      empty={
        enabled
          ? {
              title: t('stats:services.detailEmptyTitle'),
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
          <SignalCards
            series={detail.series}
            range={range}
            row={row}
            markers={markers}
            count={count}
            errors={errors}
            requestRate={requestRate(count, range)}
            errorRate={errorRate}
          />
          <div className="hub-pair">
            <TimeBreakdown
              composition={composition}
              versions={versions}
              deploysKnownSince={deploysKnownSince}
              versionHref={versionHref}
              loading={service.query.status === 'loading'}
            />
            <LatencyHistogramCard
              query={histogram}
              window={rawSpan}
              clipped={clipped}
              slowHref={slowHref}
              serverP50={row?.p50_ms ?? null}
              serverP95={row?.p95_ms ?? null}
            />
          </div>
          <div className="hub-main">
            <HubTabs
              appId={id}
              detail={detail}
              range={range}
              tab={tab}
              onTab={(next) => {
                set({ tab: next });
              }}
              sqlRows={sqlRows}
              sqlStatus={detail.top_sql.length === 0 || rawSpan === null ? 'ready' : sqlList.status}
              instanceNames={instanceNames}
              representative={representative}
              links={links}
            />
            <Dependencies
              databases={databases}
              hosts={hosts}
              loadingDatabases={sqlList.status === 'loading' && detail.top_sql.length > 0}
              mapHref={mapHref(id, carried)}
              databaseHref={databaseHref}
              hostHref={links.external}
            />
          </div>
          <div className="hub-trend">
            <TrendChart
              volumeTitle={t('stats:hub.trendVolume')}
              countLabel={t('stats:trend.requests')}
              series={detail.series}
              meta={query.meta}
              range={range}
              markers={markers}
              estimated={false}
              volume={['count', 'error_rate']}
              latency={['avg_ms', 'p95_ms', 'p99_ms']}
              xlogAt={xlogAt}
              onZoom={onZoom}
            />
          </div>
        </>
      )}
    </StatsScreen>
  );
}
