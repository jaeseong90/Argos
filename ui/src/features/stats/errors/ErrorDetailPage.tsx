// SPDX-License-Identifier: Apache-2.0
//
// Error group detail /apps/:appId/stats/errors/:groupId (docs/15 §9.7, 05 §2.5-5, WO-36): the
// class with the "new" badge, count and first / last occurrence (and first seen ever), the masked
// message pattern, the representative stack (one masked sample; the transaction detail's FrameList,
// text nodes only), the occurrence trend with event markers (deploys) and outage shading, the
// distributions by version (each version opens the XLog with the group and that version), by
// instance (raw window) and by service, the last 10 transactions opening their detail with `ts`
// (C-206 (1)), and the XLog with `f.error_group`. Frames of the application's packages
// (`app_packages` of GET /apps/{appId}, ADR-0010 C-207 (3)) are bold; while none are set, none are
// bold and the screen says so: the client never guesses them. The issue status (docs/15 §9.7,
// ADR-0010 C-266): the status pill with the regressed badge next to the title, the status actions
// of operators and administrators in the header (round 4 review P2: the status was said three
// times, by the pill, an "Issue status" card and the history), why a regressed group is open
// again, and the history of changes (who set which status when, the resolved version, the note).
import { useQuery } from '@tanstack/react-query';
import { useCallback, useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate, useParams } from 'react-router';

import { getApp, useAppPackages } from '../../../api/apps';
import { queryKeys } from '../../../api/queryKeys';
import { getErrorGroup, type ErrorGroupDetail, type StatsBreakdown } from '../../../api/stats';
import { untrusted } from '../../../api/untrusted';
import type { TimeRange as ChartRange } from '../../../charts/chartModel';
import { Card } from '../../../components/Card';
import { CopyValueButton } from '../../../components/CopyValueButton';
import { InfoTip } from '../../../components/InfoTip';
import { Notice } from '../../../components/Notice';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { useAppId } from '../../../routes/navigation';
import { useCan } from '../../../state/permissions';
import { carriedState, CommonQ, type Filter } from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { FrameList } from '../../transaction/FrameList';
import { BreakdownTable } from '../common/BreakdownTable';
import { statsKey, useEventMarkers, useStatsQuery, useStatsRange } from '../common/data';
import {
  DetailLinks,
  RawWindowNote,
  rawWindowCovers,
  routeKey,
  SummaryItem,
  SummaryTime,
} from '../common/DetailParts';
import { fillSlots } from '../common/Headline';
import { useNamedInstanceRows } from '../common/instances';
import { errorsListHref, logsHref, serviceHref, xlogAtRangeHref, xlogHref } from '../common/links';
import { PartialNotices, SourceTip } from '../common/ListControls';
import { xlogFilters } from '../common/model';
import { splitClassName } from '../common/names';
import { RelatedTxList } from '../common/RelatedTxList';
import { StatsScreen, type StatsScreenState } from '../common/StatsScreen';
import { TrendChart } from '../common/TrendChart';

import { NewBadge } from './errorColumns';
import { IssueActions, IssueHistory, IssueStatusPill } from './issue/IssueStatus';

import './issue/issue.css';

export function ErrorDetailPage() {
  const { t } = useTranslation(['common', 'stats']);
  const appId = useAppId();
  const params = useParams();
  const groupId = routeKey(params.groupId);
  const { state } = useUrlState(CommonQ);
  const time = useTimeRange(CommonQ);
  const dispatch = time.dispatch;
  const range = useStatsRange(state.time);
  const kind = state.kind;
  const enabled = appId !== null && groupId !== null;

  const query = useStatsQuery<ErrorGroupDetail>(
    statsKey('error-detail', { appId, range, kind, extra: { groupId } }),
    (signal) => getErrorGroup({ appId: appId ?? 0, range, kind, groupId: groupId ?? '' }, signal),
    enabled,
  );
  const markers = useEventMarkers(appId, range);
  const appPackages = useAppPackages(appId);
  const navigate = useNavigate();
  const format = useFormat();
  const canAdmin = useCan('admin.view');
  // The application (cached by the layout): its name opens it in the application settings, where
  // an administrator sets the application packages (round 3 review P2).
  const app = useQuery({
    queryKey: queryKeys.apps.detail(appId ?? 0),
    queryFn: () => getApp(appId ?? 0),
    enabled: appId !== null && canAdmin,
    staleTime: 60_000,
    retry: false,
  });
  const appName = app.data?.name ?? null;
  const packagesHref =
    !canAdmin || appName === null
      ? null
      : `/admin/apps?${new URLSearchParams({ q: String(appName) }).toString()}`;
  // A time of today as the clock time, another day's with its date.
  const timeText = (iso: string): string => {
    const ms = Date.parse(iso);
    if (!Number.isFinite(ms)) {
      return iso;
    }
    return new Date(ms).toDateString() === new Date().toDateString()
      ? format.time(ms)
      : format.dateTime(ms);
  };
  const detail = query.data;
  const id = appId ?? 0;
  const carried = useMemo(() => carriedState(state), [state]);
  const ownFilter = useMemo<Filter[]>(
    () => (groupId === null ? [] : [{ field: 'error_group', op: 'eq', value: untrusted(groupId) }]),
    [groupId],
  );
  const filters = useMemo(() => xlogFilters(ownFilter, state.filters), [ownFilter, state.filters]);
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
  const versionHref = useCallback(
    (row: StatsBreakdown) =>
      xlogHref(id, carried, [...filters, { field: 'version', op: 'eq', value: untrusted(row.id) }]),
    [id, carried, filters],
  );
  const frames = useMemo(() => ({ frames: detail?.sample_stack ?? [] }), [detail]);
  const instances = useNamedInstanceRows(appId, detail?.by_instance);
  const rawCovers = detail !== null && rawWindowCovers(detail.raw_window, range);

  let pageState: StatsScreenState;
  if (!enabled) {
    pageState = 'empty';
  } else if (query.status === 'ready' && detail !== null) {
    pageState = detail.group.count === 0 ? 'empty' : 'ready';
  } else {
    pageState = query.status === 'error' ? 'error' : 'loading';
  }

  return (
    <StatsScreen
      testId="stats-error-detail"
      title={
        detail === null ? (
          t('stats:errors.detailTitle')
        ) : (
          <span className="stats-title-copy">
            <SafeText value={detail.group.error_class} mono data-testid="stats-error-class" />
            {detail.group.error_class === null ? null : (
              <CopyValueButton
                value={detail.group.error_class}
                label={t('stats:errors.copyClass')}
                data-testid="stats-error-class-copy"
              />
            )}
          </span>
        )
      }
      description={t('stats:errors.detailDescription')}
      titleAside={
        detail === null ? undefined : (
          <>
            <IssueStatusPill
              state={{ status: detail.group.status, regressed: detail.group.regressed }}
              data-testid="issue-status-title"
            />
            {detail.group.is_new ? (
              <NewBadge label={t('stats:errors.newBadge')} title={t('stats:errors.newTooltip')} />
            ) : null}
            {query.meta === null ? null : <SourceTip meta={query.meta} />}
          </>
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
      headerActions={
        <>
          <DetailLinks
            backHref={errorsListHref(id, carried)}
            xlogHref={enabled ? xlogHref(id, carried, filters) : null}
          />
          {detail === null || detail.group.error_class === null ? null : (
            // The error lines of the same range that name this exception (design round 5:
            // from an error group to its logs in one click; the Logs filters live in the URL).
            <SafeLink
              href={logsHref(id, carried, {
                q: splitClassName(detail.group.error_class).simple,
                levels: 'ERROR',
              })}
              onNavigate={(path) => {
                void navigate(path);
              }}
              data-testid="stats-error-logs"
            >
              {t('stats:errors.openLogs')}
            </SafeLink>
          )}
          {detail === null ? null : (
            // The status actions (Resolve first, primary); `issue-panel` keeps the stored status
            // for tests. Viewers get no buttons (IssueActions renders nothing).
            <span
              className="issue-header-actions"
              data-testid="issue-panel"
              data-status={detail.group.status}
              data-regressed={String(detail.group.regressed)}
            >
              <IssueActions
                appId={id}
                groupId={detail.group.group_id}
                state={{ status: detail.group.status, regressed: detail.group.regressed }}
              />
            </span>
          )}
        </>
      }
      empty={
        enabled
          ? {
              title: t('stats:errors.detailEmptyTitle'),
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
          {detail.group.regressed ? (
            <Notice tone="error" title={t('stats:errors.issue.status.regressed')}>
              <span data-testid="issue-regressed-note">
                {t('stats:errors.issue.regressedNote')}
              </span>
            </Notice>
          ) : null}
          <Card aria-label={t('stats:errors.summaryLabel')} compact>
            {/* Key figures that say something (round 3 review P2): how often since when in the
                range, how recently, since when ever, where and in which versions. */}
            <dl className="stats-kpis" data-testid="stats-error-summary">
              <SummaryItem
                label={t('stats:errors.count')}
                value={detail.group.count}
                unit="count"
                data-testid="stats-error-count"
                sub={fillSlots(t('stats:errors.sinceInRange'), {
                  time: (
                    <time
                      dateTime={detail.group.first_seen}
                      data-testid="stats-error-first-seen"
                      data-value={detail.group.first_seen}
                    >
                      {timeText(detail.group.first_seen)}
                    </time>
                  ),
                })}
              />
              <SummaryTime
                label={t('stats:columns.last_seen')}
                iso={detail.group.last_seen}
                relative
                data-testid="stats-error-last-seen"
              />
              <SummaryTime
                label={t('stats:errors.firstSeenEver')}
                iso={detail.group.first_seen_ever}
                relative
                data-testid="stats-error-first-seen-ever"
              />
              <SummaryItem
                label={t('stats:errors.byService')}
                value={detail.group.services.length}
                unit="count"
                data-testid="stats-error-service-count"
                sub={
                  detail.group.services[0] === undefined ? undefined : (
                    <SafeText value={detail.group.services[0].name} mono />
                  )
                }
              />
              <SummaryItem
                label={t('stats:columns.versions')}
                value={detail.group.versions.length}
                unit="count"
                data-testid="stats-error-version-count"
                sub={
                  detail.group.versions.length === 0 ? undefined : (
                    <SafeText
                      value={detail.group.versions
                        .map((version) => version.version ?? version.version_id)
                        .join(', ')}
                      mono
                    />
                  )
                }
              />
            </dl>
          </Card>
          <Card
            title={t('stats:errors.message')}
            actions={<InfoTip>{t('stats:errors.messageNote')}</InfoTip>}
            data-testid="stats-error-message-section"
          >
            <div className="stats-detail-message" data-testid="stats-error-message">
              <SafeText value={detail.group.message_pattern} mono maxLines={0} />
            </div>
          </Card>
          <Card
            title={t('stats:errors.stack')}
            description={
              <span data-testid="stats-error-app-frames-note">
                {appPackages.length === 0 ? (
                  <>
                    {t('stats:errors.appFramesUnknown')}
                    {packagesHref === null ? null : (
                      <>
                        {' '}
                        <SafeLink
                          href={packagesHref}
                          onNavigate={(path) => {
                            void navigate(path);
                          }}
                          data-testid="stats-error-app-packages-link"
                        >
                          {t('stats:errors.appPackagesLink')}
                        </SafeLink>
                      </>
                    )}
                  </>
                ) : (
                  t('stats:errors.appFramesBold')
                )}
              </span>
            }
            className="stats-stack"
            data-testid="stats-error-stack-section"
          >
            <FrameList source={frames} appPackages={appPackages} data-testid="stats-error-stack" />
          </Card>
          <TrendChart
            series={detail.series}
            meta={query.meta}
            range={range}
            markers={markers}
            estimated={false}
            volume={['count']}
            latency={[]}
            xlogAt={xlogAt}
            onZoom={onZoom}
            countLabel={t('stats:trend.occurrences')}
          />
          {rawCovers ? null : <RawWindowNote window={detail.raw_window} range={range} />}
          <div className="stats-detail-pair">
            <div className="stats-detail-stack">
              <BreakdownTable
                tableId="stats-by-version"
                title={t('stats:breakdown.byVersion')}
                nameHeader={t('stats:columns.version')}
                rows={detail.by_version}
                metrics={['count', 'share']}
                countHeader={t('stats:columns.countOccurrences')}
                href={versionHref}
                mono
                emptyText={t('stats:breakdown.empty')}
              />
              <BreakdownTable
                tableId="stats-by-instance"
                title={t('stats:breakdown.byInstance')}
                nameHeader={t('stats:columns.instance')}
                rows={instances.rows}
                metrics={['count', 'share']}
                countHeader={t('stats:columns.countOccurrences')}
                emptyText={t('stats:breakdown.rawEmpty')}
                actions={
                  rawCovers ? <RawWindowNote window={detail.raw_window} range={range} /> : undefined
                }
              />
            </div>
            <BreakdownTable
              tableId="stats-by-service"
              title={t('stats:errors.byService')}
              nameHeader={t('stats:columns.service')}
              rows={detail.by_service}
              metrics={['count', 'share']}
              countHeader={t('stats:columns.countOccurrences')}
              href={(row) => serviceHref(id, row.id, carried)}
              mono
              emptyText={t('stats:breakdown.empty')}
            />
          </div>
          <RelatedTxList
            appId={id}
            tableId="stats-recent-tx"
            title={t('stats:errors.recent')}
            rows={detail.recent_tx}
            profiledOnly={false}
            emptyText={t('stats:errors.recentEmpty')}
            instanceNames={instances.names}
          />
          <IssueHistory history={detail.history} />
        </>
      )}
    </StatsScreen>
  );
}
