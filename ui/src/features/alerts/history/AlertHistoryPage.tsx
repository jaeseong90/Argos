// SPDX-License-Identifier: Apache-2.0
//
// Alert history `/alerts` (docs/15 §9.9, 05 §2.9, WO-38): the pinned active alerts with severity
// counts and channel status, the event table with the ten required columns, the filters (global
// range and environment, application, severity, state, rule, failed deliveries only), four row
// actions (deep link, edit rule, ACK with a note, mute this target), the active mutes and the
// per-rule statistics of 7 or 30 days. Without `app` it shows every application (05 §2.9-6, the
// overview's entry). `alert=` highlights that event in the table and the pinned panel (and turns
// live off, urlState). In live mode the `alert` topic refreshes the pinned panel, the first page
// and the top bar badge; otherwise the pinned panel polls every 10 s.
// Outage preparedness (ADR-0010 C-285): `action=ack` (the link of a notification) opens the
// acknowledgement dialog of `alert` once; the active list filters by how long an alert has been
// firing and acknowledges or mutes the selected alerts at once; an acknowledgement can be taken
// back; a critical alert shows its automatic evidence; the health tab lists the settings that
// would keep an alert from reaching anyone.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import {
  BULK_MAX,
  getAlertHealth,
  unackAlert,
  type AlertEvent,
  type AlertEventItem,
  type AlertEventsRequest,
} from '../../../api/alerts';
import { listApps } from '../../../api/apps';
import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import { useTeams } from '../../../api/teams';
import type { Untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { DataTable, type RowAttributes } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { PartialBanner } from '../../../components/PartialBanner';
import { RowActions, type RowAction } from '../../../components/RowActions';
import { SafeLink } from '../../../components/SafeLink';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { usePollingFallback, useTopic } from '../../../realtime/hooks';
import { hrefWithState } from '../../../routes/navigation';
import { useAuthStore } from '../../../state/authStore';
import { useCan } from '../../../state/permissions';
import { useTeamFilter } from '../../../state/teamFilter';
import { AlertsQ, type AlertsState } from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { declareFromAlert, useDeclareIncidentAction } from '../../incidents/declareAction';

import { AckDialog, type AckTarget } from './AckDialog';
import { BulkDialog, type BulkTarget } from './BulkDialog';
import { CapturesDialog, type CapturesTarget } from './CapturesDialog';
import {
  useAlertEventsQuery,
  useAlertStatsQuery,
  useChannelsQuery,
  usePinnedQuery,
  useRuleOptionsQuery,
  useStableRange,
} from './data';
import { eventColumns } from './eventColumns';
import { HealthTab } from './HealthTab';
import { HistoryFilters, type RuleOption } from './HistoryFilters';
import { deepLinkTarget, firingLongerThan, muteTargetOf, pinnedRows } from './model';
import { MuteDialog, type MuteDialogTarget } from './MuteDialog';
import { MutesList } from './MutesList';
import { PinnedPanel } from './PinnedPanel';
import { StatsTab } from './StatsTab';

import '../common/alerts.css';

export type HistoryState = 'loading' | 'empty' | 'error' | 'ready';

function dedupe(rows: readonly AlertEvent[]): AlertEvent[] {
  const seen = new Set<string>();
  const out: AlertEvent[] = [];
  for (const row of rows) {
    if (!seen.has(row.event_id)) {
      seen.add(row.event_id);
      out.push(row);
    }
  }
  return out;
}

export function AlertHistoryPage() {
  const { t } = useTranslation(['common', 'alerts']);
  const format = useFormat();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { state, set } = useUrlState(AlertsQ);
  const time = useTimeRange(AlertsQ);
  const canAck = useCan('alerts.ack');
  const canEditRule = useCan('alerts.rules.edit');
  // Declare an incident from an alert row (ADR-0010 C-285 (8), operators).
  const declareIncident = useDeclareIncidentAction();
  const polling = usePollingFallback();
  const env = state.env ?? null;
  const appId = state.app ?? null;
  const highlightId = state.alert ?? null;
  const realtime = time.live || state.kiosk;
  // The viewer's team filter applies to every application's history (ADR-0010 C-284 (3)).
  const teamFilter = useTeamFilter();
  const team = appId === null ? (teamFilter.param ?? null) : null;

  const stable = useStableRange(time.range, time.queryRange, time.live);
  const request: AlertEventsRequest = {
    from: stable.range.from,
    to: stable.range.to,
    appId,
    env,
    severity: state.severity,
    state: state.state,
    ruleId: state.rule ?? null,
    failedOnly: state.failedOnly,
    team,
  };
  const events = useAlertEventsQuery(request, teamFilter.ready);
  const pinned = usePinnedQuery(env, !realtime || polling, team);
  const channels = useChannelsQuery();
  const ruleOptions = useRuleOptionsQuery(appId);
  const stats = useAlertStatsQuery(state.days === '30' ? 30 : 7, appId, state.tab === 'stats');
  const health = useQuery({
    queryKey: queryKeys.alerts.health(),
    queryFn: ({ signal }) => getAlertHealth(signal),
    enabled: state.tab === 'health',
    staleTime: 30_000,
  });
  const appsQuery = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });

  // Realtime (docs/14 §5.3 `alert`, immediate): a transition or delivery result refreshes the
  // active alerts, the badge and the event list of a live range.
  useTopic('alert', realtime ? (env === null ? {} : { env }) : null, {
    onData: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.alerts.pinned(env, team) });
      void queryClient.invalidateQueries({ queryKey: ['alerts', 'firing-count'] });
      void queryClient.invalidateQueries({ queryKey: ['alerts', 'events'] });
    },
    onResync: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.alerts.all() });
    },
  });

  const [ackTarget, setAckTarget] = useState<AckTarget | null>(null);
  // The events table puts its row count and column chooser into the card header.
  const [eventsToolbar, setEventsToolbar] = useState<HTMLElement | null>(null);
  const [muteSubject, setMuteSubject] = useState<MuteDialogTarget | null>(null);
  const [bulkTarget, setBulkTarget] = useState<BulkTarget | null>(null);
  const [capturesTarget, setCapturesTarget] = useState<CapturesTarget | null>(null);
  const [selected, setSelected] = useState<ReadonlySet<string>>(new Set());
  const unack = useMutation({
    mutationFn: (eventId: string) => unackAlert(eventId),
    onSettled: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.alerts.all() });
    },
  });

  const rows = useMemo(
    () => dedupe(events.data?.pages.flatMap((page) => page.data) ?? []),
    [events.data],
  );
  const pinnedList = useMemo(
    () => firingLongerThan(pinnedRows(pinned.data?.data ?? [], appId), state.firingFor),
    [pinned.data, appId, state.firingFor],
  );
  // The selection keeps the rows still listed only (an alert that resolved drops out).
  const selectedShown = useMemo(
    () => pinnedList.filter((row) => selected.has(row.event_id)).map((row) => row.event_id),
    [pinnedList, selected],
  );
  // ACK targets the FIRING event of a current firing (docs/14 §4.13); while the active list is
  // not known, any FIRING row may try (a 409 then says it is no longer firing).
  const firingIds = useMemo(
    () =>
      pinned.data === undefined
        ? null
        : new Set(
            pinned.data.data.filter((item) => item.state === 'FIRING').map((item) => item.event_id),
          ),
    [pinned.data],
  );
  const channelNames = useMemo(() => {
    const map = new Map<string, Untrusted>();
    for (const channel of channels.data?.data ?? []) {
      map.set(channel.channel_id, channel.name);
    }
    return map;
  }, [channels.data]);
  // Deliveries to a team name it; an e-mail to the signed-in user reads "to you" (C-284 (7)).
  const teams = useTeams();
  const teamNames = useMemo(() => {
    const map = new Map<string, Untrusted>();
    for (const team of teams.data?.data ?? []) {
      map.set(team.id, team.name);
    }
    return map;
  }, [teams.data]);
  const selfUserId = useAuthStore((s) => s.user?.id ?? null);
  const ruleList: RuleOption[] = useMemo(
    () => (ruleOptions.data?.data ?? []).map((rule) => ({ id: rule.rule_id, name: rule.name })),
    [ruleOptions.data],
  );
  const ruleNames = useMemo(() => {
    const map = new Map<string, Untrusted>();
    for (const rule of ruleOptions.data?.data ?? []) {
      map.set(rule.rule_id, rule.name);
    }
    return map;
  }, [ruleOptions.data]);
  const apps = appsQuery.data?.data ?? [];
  const appNames = useMemo(() => {
    const map = new Map<number, Untrusted>();
    for (const app of appsQuery.data?.data ?? []) {
      map.set(app.app_id, app.name);
    }
    return map;
  }, [appsQuery.data]);

  const origin = typeof window === 'undefined' ? '' : window.location.origin;

  const openMute = (row: AlertEvent | AlertEventItem): void => {
    setMuteSubject({
      key: row.event_id,
      target: muteTargetOf(row),
      appName: row.app?.name ?? null,
      instanceName: row.target.type === 'instance' ? row.target.name : null,
      ruleName: row.rule.name,
    });
  };

  const onNavigate = (path: string): void => {
    void navigate(path);
  };

  // The row opens the place of the alert (its time is the link, a click on the row follows it);
  // the other actions are in the "⋯" menu (ADR-0010 C-271, round 3): acknowledge (a current FIRING
  // event), edit the rule, mute this target. A viewer has none of them: no actions column.
  const timeLink = (row: AlertEvent, time: ReactNode): ReactNode => {
    const link = deepLinkTarget(row.deeplink, origin);
    return link === null ? (
      <span data-testid="alerts-action-deeplink" data-disabled="true">
        {time}
      </span>
    ) : (
      <SafeLink
        href={link.href}
        onNavigate={onNavigate}
        className="alerts-time-link"
        data-testid="alerts-action-deeplink"
      >
        <span className="visually-hidden">{t('alerts:history.action.deeplink')} </span>
        {time}
      </SafeLink>
    );
  };
  // A pinned row leads to where the alert happened (its deep link, like the time of a history
  // row); without an in-app link it highlights its own events in this list.
  const pinnedHref = (item: AlertEventItem): string => {
    const link = deepLinkTarget(item.deeplink, origin);
    if (link !== null && link.internal) {
      return link.href;
    }
    return `/alerts?alert=${encodeURIComponent(item.event_id)}`;
  };
  const openRow = (row: AlertEvent): void => {
    const link = deepLinkTarget(row.deeplink, origin);
    if (link !== null) {
      onNavigate(link.href);
    }
  };
  const hasActions = canAck || canEditRule;
  const actions = (row: AlertEvent) => {
    const ackable =
      canAck && row.state === 'FIRING' && (firingIds === null || firingIds.has(row.event_id));
    const items: RowAction[] = [];
    if (ackable) {
      items.push({
        label: t('alerts:history.action.ack'),
        onClick: () => {
          setAckTarget({ eventId: row.event_id, rule: row.rule.name });
        },
        'data-testid': 'alerts-action-ack',
      });
    }
    if (canEditRule) {
      items.push({
        label: t('alerts:history.action.editRule'),
        onClick: () => {
          onNavigate(hrefWithState(`/alerts/rules/${encodeURIComponent(row.rule.id)}`, state));
        },
        'data-testid': 'alerts-action-edit-rule',
      });
    }
    if (canAck) {
      items.push({
        label: t('alerts:history.action.mute'),
        onClick: () => {
          openMute(row);
        },
        'data-testid': 'alerts-action-mute',
      });
    }
    const declare = declareIncident.item(declareFromAlert(row));
    if (declare !== null) {
      items.push(declare);
    }
    return (
      <span className="alerts-actions">
        <RowActions label={t('alerts:history.action.more')} items={items} />
      </span>
    );
  };

  // action=ack (a notification's link, C-285 (3)): the acknowledgement dialog of `alert` is open
  // while the URL asks for it and the active list shows it FIRING; closing it drops the action
  // from the URL, and so does a request that cannot be honoured (not firing, no permission).
  const ackRequested = state.action === 'ack' && highlightId !== null;
  const requestedItem = ackRequested
    ? (pinned.data?.data.find((item) => item.event_id === highlightId) ?? null)
    : null;
  const requestedAck: AckTarget | null =
    canAck && requestedItem !== null && requestedItem.state === 'FIRING'
      ? { eventId: requestedItem.event_id, rule: requestedItem.rule.name }
      : null;
  const ackUnanswerable = ackRequested && pinned.data !== undefined && requestedAck === null;
  useEffect(() => {
    if (ackUnanswerable) {
      set({ action: 'none' });
    }
  }, [ackUnanswerable, set]);

  const pinnedToolbar = (
    <>
      <Segmented<'all' | '15m' | '1h' | '24h'>
        ariaLabel={t('alerts:history.pinned.firingFor')}
        value={state.firingFor}
        onChange={(firingFor) => {
          set({ firingFor });
        }}
        options={(['all', '15m', '1h', '24h'] as const).map((value) => ({
          value,
          label: t(`alerts:history.pinned.firingForOption.${value}`),
          'data-testid': `alerts-firing-for-${value}`,
        }))}
      />
      {canAck ? (
        <span className="alerts-pinned__bulk" data-testid="alerts-bulk-actions">
          <button
            type="button"
            className="control-button control-button--dense"
            disabled={pinnedList.length === 0}
            onClick={() => {
              setSelected(
                selectedShown.length === Math.min(pinnedList.length, BULK_MAX)
                  ? new Set()
                  : new Set(pinnedList.slice(0, BULK_MAX).map((row) => row.event_id)),
              );
            }}
            data-testid="alerts-bulk-select-all"
          >
            {selectedShown.length === Math.min(pinnedList.length, BULK_MAX) && pinnedList.length > 0
              ? t('alerts:bulk.selectNone')
              : t('alerts:bulk.selectAll')}
          </button>
          <span className="alerts-muted" data-testid="alerts-bulk-count">
            {t('alerts:bulk.selected', { count: selectedShown.length })}
          </span>
          <button
            type="button"
            className="control-button control-button--dense"
            disabled={selectedShown.length === 0}
            onClick={() => {
              setBulkTarget({ mode: 'ack', eventIds: selectedShown });
            }}
            data-testid="alerts-bulk-ack"
          >
            {t('alerts:bulk.ack')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense"
            disabled={selectedShown.length === 0}
            onClick={() => {
              setBulkTarget({ mode: 'mute', eventIds: selectedShown });
            }}
            data-testid="alerts-bulk-mute"
          >
            {t('alerts:bulk.mute')}
          </button>
        </span>
      ) : null}
    </>
  );

  // Every row of the range on one local day: the time column shows the clock time only.
  const sameDay =
    new Date(stable.range.from).toDateString() === new Date(stable.range.to - 1).toDateString();
  const columns = eventColumns({
    t,
    format,
    channelNames,
    teamNames,
    selfUserId,
    timeLink,
    sameDay,
    ...(hasActions ? { actions } : {}),
  });

  let historyState: HistoryState;
  if (events.isPending) {
    historyState = 'loading';
  } else if (events.isError && rows.length === 0) {
    historyState = 'error';
  } else if (rows.length === 0) {
    historyState = 'empty';
  } else {
    historyState = 'ready';
  }

  // alert=: scroll the highlighted event row into view once it is shown.
  const tableRef = useRef<HTMLDivElement>(null);
  const highlightInTable = highlightId !== null && rows.some((row) => row.event_id === highlightId);
  useEffect(() => {
    if (!highlightInTable) {
      return;
    }
    const row = Array.from(
      tableRef.current?.querySelectorAll<HTMLElement>('[data-row-key]') ?? [],
    ).find((element) => element.dataset.rowKey === highlightId);
    if (row !== undefined && typeof row.scrollIntoView === 'function') {
      row.scrollIntoView({ block: 'center' });
    }
  }, [highlightInTable, highlightId]);

  const rowAttributes = (row: AlertEvent): RowAttributes => ({
    'data-event-id': row.event_id,
    'data-state': row.state,
    'data-severity': row.severity ?? undefined,
    'data-highlighted': row.event_id === highlightId ? 'true' : undefined,
  });

  const setFilters = (partial: Partial<AlertsState>): void => {
    set(partial);
  };
  const clearFilters = (): void => {
    set({ severity: 'all', state: 'all', rule: undefined, failedOnly: false });
  };
  const filtered =
    state.severity !== 'all' ||
    state.state !== 'all' ||
    state.rule !== undefined ||
    state.failedOnly;
  const lastMeta = events.data?.pages.at(-1)?.meta ?? null;

  const rootState: HistoryState =
    state.tab === 'stats'
      ? stats.isPending
        ? 'loading'
        : stats.isError
          ? 'error'
          : stats.data.data.length === 0
            ? 'empty'
            : 'ready'
      : state.tab === 'health'
        ? health.isPending
          ? 'loading'
          : health.isError
            ? 'error'
            : health.data.findings.length === 0
              ? 'empty'
              : 'ready'
        : historyState;

  return (
    <section
      className="alerts-page"
      aria-labelledby="alerts-history-title"
      aria-busy={rootState === 'loading' || undefined}
      data-testid="alerts-history"
      data-state={rootState}
      data-tab={state.tab}
      data-scope={appId === null ? 'all' : 'app'}
      data-range-from={stable.range.from}
      data-range-to={stable.range.to}
    >
      <PageHeader
        titleId="alerts-history-title"
        title={t('alerts:history.title')}
        description={t('alerts:history.description')}
        actions={
          <Segmented<'history' | 'stats' | 'health'>
            ariaLabel={t('alerts:history.tabs')}
            value={state.tab}
            onChange={(tab) => {
              set({ tab });
            }}
            options={[
              {
                value: 'history',
                label: t('alerts:history.tab.history'),
                'data-testid': 'alerts-tab-history',
              },
              {
                value: 'stats',
                label: t('alerts:history.tab.stats'),
                'data-testid': 'alerts-tab-stats',
              },
              {
                value: 'health',
                label: t('alerts:history.tab.health'),
                'data-testid': 'alerts-tab-health',
              },
            ]}
          />
        }
      />
      <HistoryFilters
        state={state}
        apps={apps}
        appsLoading={appsQuery.isPending}
        rules={ruleList}
        set={setFilters}
      />
      <div id="alerts-tabpanel" className="alerts-page__panel">
        {state.tab === 'health' ? (
          <HealthTab query={health} />
        ) : state.tab === 'stats' ? (
          <StatsTab
            days={state.days}
            onDaysChange={(days) => {
              set({ days });
            }}
            query={stats}
            allApps={appId === null}
          />
        ) : (
          <>
            <PinnedPanel
              query={pinned}
              rows={pinnedList}
              allApps={appId === null}
              channels={channels}
              highlightId={highlightId}
              canAck={canAck}
              hrefOf={pinnedHref}
              onAck={(item) => {
                setAckTarget({ eventId: item.event_id, rule: item.rule.name });
              }}
              toolbar={pinnedToolbar}
              {...(canAck
                ? {
                    selected,
                    onSelect: (eventId: string, on: boolean) => {
                      setSelected((current) => {
                        const next = new Set(current);
                        if (on) {
                          next.add(eventId);
                        } else {
                          next.delete(eventId);
                        }
                        return next;
                      });
                    },
                    onUnack: (item: AlertEventItem) => {
                      unack.mutate(item.event_id);
                    },
                  }
                : {})}
              onEvidence={(item) => {
                setCapturesTarget({
                  eventId: item.event_id,
                  appId: item.app?.id ?? null,
                  rule: item.rule.name,
                });
              }}
            />
            <Card
              id="alerts-events"
              className="alerts-events"
              title={t('alerts:history.events.title')}
              description={t('alerts:history.events.description')}
              flush
              actions={
                <>
                  <span ref={setEventsToolbar} className="alerts-card-toolbar" />
                  {time.live ? null : (
                    <button
                      type="button"
                      className="control-button"
                      onClick={() => {
                        stable.refresh();
                        void events.refetch();
                      }}
                      data-testid="alerts-refresh"
                    >
                      {t('alerts:history.events.refresh')}
                    </button>
                  )}
                </>
              }
              data-testid="alerts-events"
            >
              {highlightId !== null && historyState === 'ready' && !highlightInTable ? (
                <Notice
                  tone="info"
                  className="alerts-card-notice"
                  data-testid="alerts-highlight-missing"
                >
                  {t('alerts:history.events.highlightMissing')}
                </Notice>
              ) : null}
              <PartialBanner meta={lastMeta} data-testid="alerts-events-partial" />
              {historyState === 'loading' ? (
                <LoadingState variant="table" data-testid="alerts-history-loading" />
              ) : historyState === 'error' ? (
                <ErrorState
                  error={errorInfo(events.error)}
                  onRetry={() => {
                    void events.refetch();
                  }}
                  onClearFilters={filtered ? clearFilters : undefined}
                  data-testid="alerts-history-error"
                />
              ) : historyState === 'empty' ? (
                <EmptyState
                  title={
                    filtered
                      ? t('alerts:history.empty.filteredTitle')
                      : t('alerts:history.empty.title')
                  }
                  description={t('alerts:history.empty.description')}
                  onWidenRange={() => {
                    time.dispatch({ type: 'zoomOut' });
                  }}
                  onClearFilters={filtered ? clearFilters : undefined}
                  data-testid="alerts-history-empty"
                />
              ) : (
                <div ref={tableRef}>
                  <DataTable
                    tableId="alerts-events"
                    caption={t('alerts:history.events.caption')}
                    columns={columns}
                    rows={rows}
                    rowKey={(row) => row.event_id}
                    dataComplete={false}
                    rowAttributes={rowAttributes}
                    onRowOpen={openRow}
                    toolbarTarget={eventsToolbar}
                  />
                  {events.isError ? (
                    <ErrorState
                      compact
                      error={errorInfo(events.error)}
                      onRetry={() => {
                        void events.refetch();
                      }}
                      data-testid="alerts-history-page-error"
                    />
                  ) : null}
                  {events.hasNextPage ? (
                    <div className="alerts-load-more">
                      <button
                        type="button"
                        className="control-button"
                        disabled={events.isFetchingNextPage}
                        onClick={() => {
                          void events.fetchNextPage();
                        }}
                        data-testid="alerts-load-more"
                      >
                        {events.isFetchingNextPage
                          ? t('alerts:history.events.loadingMore')
                          : t('alerts:history.events.loadMore')}
                      </button>
                    </div>
                  ) : null}
                </div>
              )}
            </Card>
            {canAck ? <MutesList appNames={appNames} ruleNames={ruleNames} /> : null}
          </>
        )}
      </div>
      <AckDialog
        target={ackTarget ?? requestedAck}
        onClose={() => {
          setAckTarget(null);
          if (state.action === 'ack') {
            set({ action: 'none' });
          }
        }}
      />
      <MuteDialog
        subject={muteSubject}
        onClose={() => {
          setMuteSubject(null);
        }}
      />
      <BulkDialog
        target={bulkTarget}
        onClose={() => {
          setBulkTarget(null);
          setSelected(new Set());
        }}
      />
      <CapturesDialog
        target={capturesTarget}
        onClose={() => {
          setCapturesTarget(null);
        }}
      />
      {declareIncident.dialog}
    </section>
  );
}
