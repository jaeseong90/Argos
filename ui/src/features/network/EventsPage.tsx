// SPDX-License-Identifier: Apache-2.0
//
// Network events `/network/events` (docs/26 §3.1.5, ADR-0011 C-327): the stream across the
// visible devices, newest first: state events (device down, up, SNMP not responding, restarts,
// interface states, speed and inventory changes), traps (the 60-second summaries) and network
// alerts firing and resolving (linked to the alert). Filters: the line kind, severity, one device,
// a site or room, critical only; the counts per time bucket show where a storm starts (a bar
// narrows the range to its bucket) and the stream can be grouped by device. A trap line opens its
// detail (varbinds) in a side panel. The trap view is the earlier trap list (match method, search,
// administrators' unmatched traps and sources). The range is the global time range, at most 30
// days; at most 1,000 lines are kept (pages of 200).
import { keepPreviousData, useInfiniteQuery, useQuery } from '@tanstack/react-query';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../api/errors';
import { useFacilitySites } from '../../api/facility';
import { NETWORK_REFRESH_MS } from '../../api/network';
import {
  FLEET_EVENTS_MAX,
  FLEET_EVENTS_RANGE_MAX_MS,
  getFleetEventStats,
  listFleetEvents,
  networkFleetKeys,
  type FleetEventFilter,
  type NetworkEventStats,
  type NetworkFleetEvent,
} from '../../api/networkFleet';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { Select } from '../../components/Select';
import { Switch } from '../../components/Switch';
import { useFormat } from '../../i18n/format';
import {
  NETWORK_EVENT_GROUPS,
  NETWORK_EVENT_SOURCES,
  NETWORK_EVENT_VIEWS,
  NetworkEventsQ,
  TRAP_SEVERITY_FILTERS,
} from '../../state/networkUrlState';
import { useCan } from '../../state/permissions';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { FleetDevice, FleetEventWhat, SeverityTag, useNetworkTeams } from './fleetParts';
import { Ago } from './parts';
import { TrapDetailBody, TrapsPage } from './TrapsPage';

import '../../components/controls.css';
import './network.css';

/** The kinds a source filter asks the API for. */
export function kindsOf(source: string): string[] {
  return source === 'all' ? [] : [source];
}

/** The severities a severity filter asks for: the chosen one and the worse ones. */
export function severitiesOf(severity: string): string[] {
  switch (severity) {
    case 'critical':
      return ['critical'];
    case 'warning':
      return ['critical', 'warning'];
    case 'info':
      return ['info'];
    default:
      return [];
  }
}

export function NetworkEventsPage() {
  const { t } = useTranslation(['common', 'network']);
  const { state, set } = useUrlState(NetworkEventsQ);
  return (
    <section
      className="ndm netarea"
      aria-labelledby="netarea-events-title"
      data-testid="netarea-events"
    >
      <PageHeader
        title={t('network:area.events.title')}
        titleId="netarea-events-title"
        description={t('network:area.events.description')}
        actions={
          <Segmented
            ariaLabel={t('network:area.events.view')}
            value={state.view}
            options={NETWORK_EVENT_VIEWS.map((value) => ({
              value,
              label: t(`network:area.events.views.${value}`),
              'data-testid': `netarea-events-view-${value}`,
            }))}
            onChange={(next) => {
              set({ view: next }, { replace: false });
            }}
            data-testid="netarea-events-view"
          />
        }
      />
      {state.view === 'traps' ? <TrapsPage embedded /> : <EventStream />}
    </section>
  );
}

function EventStream() {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const { state, set } = useUrlState(NetworkEventsQ);
  const teams = useNetworkTeams();
  const isAdmin = useCan('network.manage');
  const time = useTimeRange();
  const now = useClock(10_000);
  const to = time.queryRange.to;
  const from = Math.max(time.queryRange.from, to - FLEET_EVENTS_RANGE_MAX_MS);
  const filter: FleetEventFilter = {
    from,
    to,
    kinds: kindsOf(state.source),
    severities: severitiesOf(state.severity),
    ...(state.device === undefined ? {} : { devices: [state.device] }),
    ...(state.site === undefined ? {} : { site: state.site }),
    ...(state.room === undefined ? {} : { room: state.room }),
    critical: state.critical,
    teams: teams.names,
  };
  const keyParams = {
    from: String(from),
    to: String(to),
    source: state.source,
    severity: state.severity,
    device: state.device ?? null,
    site: state.site ?? null,
    room: state.room ?? null,
    critical: state.critical ? '1' : null,
    team: teams.names.join(',') || null,
  };
  const stats = useQuery({
    queryKey: networkFleetKeys.stats(keyParams),
    queryFn: ({ signal }) => getFleetEventStats(filter, signal),
    enabled: teams.ready,
    placeholderData: keepPreviousData,
    refetchInterval: time.live ? NETWORK_REFRESH_MS : false,
    retry: false,
  });
  const list = useInfiniteQuery({
    queryKey: networkFleetKeys.events(keyParams),
    queryFn: ({ pageParam, signal }) =>
      listFleetEvents(filter, pageParam === null ? {} : { cursor: pageParam }, signal),
    enabled: teams.ready,
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.meta.next_cursor ?? null,
    refetchInterval: time.live ? NETWORK_REFRESH_MS : false,
    placeholderData: (previous) => previous,
    retry: false,
  });
  const rows = useMemo(() => list.data?.pages.flatMap((page) => page.data) ?? [], [list.data]);
  const sites = useFacilitySites();
  const placeValue =
    state.room !== undefined
      ? `room:${state.room}`
      : state.site !== undefined
        ? `site:${state.site}`
        : '';
  const placeOptions = [
    { value: '', label: t('network:area.events.allPlaces') },
    ...(sites.data?.data ?? []).flatMap((site) => [
      { value: `site:${site.id}`, label: <SafeText value={site.name} /> },
      ...site.rooms.map((room) => ({
        value: `room:${room.id}`,
        label: (
          <span>
            {'  '}
            <SafeText value={site.name} /> / <SafeText value={room.name} />
          </span>
        ),
      })),
    ]),
  ];
  const filtered =
    state.source !== 'all' ||
    state.severity !== 'all' ||
    state.device !== undefined ||
    state.site !== undefined ||
    state.room !== undefined ||
    state.critical;
  const columns: DataTableColumn<NetworkFleetEvent>[] = [
    {
      id: 'ts',
      header: t('network:traps.col.time'),
      value: (row) => Date.parse(row.ts),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.ts} now={now} />,
    },
    {
      id: 'severity',
      header: t('network:area.col.severity'),
      value: (row) => row.severity,
      width: 112,
      render: (row) => <SeverityTag severity={row.severity} data-testid="netarea-ev-severity" />,
    },
    {
      id: 'device',
      header: t('network:area.col.device'),
      value: (row) => row.device?.name ?? null,
      grow: 1,
      minWidth: 140,
      render: (row) => <FleetDevice device={row.device ?? null} />,
    },
    {
      id: 'what',
      header: t('network:area.col.what'),
      value: (row) => row.type,
      grow: 3,
      minWidth: 240,
      render: (row) => <FleetEventWhat event={row} />,
    },
  ];
  const statsData = stats.data?.data;
  return (
    <>
      {from > time.queryRange.from && (
        <Notice tone="info" data-testid="netarea-events-clamped">
          {t('network:area.events.clamped')}
        </Notice>
      )}
      <Card
        title={t('network:area.events.caption')}
        toolbar={
          <span className="ndm-toolbar ndm-toolbar--start">
            <Select
              ariaLabel={t('network:area.events.source')}
              value={state.source}
              options={NETWORK_EVENT_SOURCES.map((value) => ({
                value,
                label: t(`network:area.events.sources.${value}`),
              }))}
              width="md"
              onChange={(next) => {
                set({ source: next }, { replace: false });
              }}
              data-testid="netarea-events-source"
            />
            <Select
              ariaLabel={t('network:traps.filter.severity')}
              value={state.severity}
              options={TRAP_SEVERITY_FILTERS.map((value) => ({
                value,
                label:
                  value === 'all'
                    ? t('network:traps.filter.allSeverities')
                    : t(`network:area.events.severityAtLeast.${value}`),
              }))}
              width="md"
              onChange={(next) => {
                set({ severity: next }, { replace: false });
              }}
              data-testid="netarea-events-severity"
            />
            <Select<string>
              ariaLabel={t('network:area.events.place')}
              value={placeValue}
              options={placeOptions}
              width="md"
              onChange={(next) => {
                const [kind, id] = next.split(':');
                set(
                  {
                    site: kind === 'site' ? id : undefined,
                    room: kind === 'room' ? id : undefined,
                  },
                  { replace: false },
                );
              }}
              data-testid="netarea-events-place"
            />
            <Switch
              checked={state.critical}
              label={t('network:area.events.criticalOnly')}
              onChange={(next) => {
                set({ critical: next }, { replace: false });
              }}
              data-testid="netarea-events-critical"
            />
            <Segmented
              ariaLabel={t('network:area.events.group')}
              value={state.group}
              options={NETWORK_EVENT_GROUPS.map((value) => ({
                value,
                label: t(`network:area.events.groups.${value}`),
              }))}
              dense
              onChange={(next) => {
                set({ group: next }, { replace: false });
              }}
              data-testid="netarea-events-group"
            />
            {state.device !== undefined && (
              <button
                type="button"
                className="control-button control-button--dense"
                onClick={() => {
                  set({ device: undefined }, { replace: false });
                }}
                data-testid="netarea-events-device-clear"
              >
                {t('network:traps.oneDevice')} ×
              </button>
            )}
          </span>
        }
        data-testid="netarea-events-card"
      >
        {statsData !== undefined && (
          <EventBars
            stats={statsData}
            onPick={(bucketFrom, bucketTo) => {
              set(
                { time: { kind: 'absolute', from: bucketFrom, to: bucketTo } },
                { replace: false },
              );
            }}
          />
        )}
        {statsData !== undefined && !statsData.traps_enabled && (
          <p className="ndm-muted" data-testid="netarea-events-traps-off">
            {t('network:area.events.trapsOff')}
          </p>
        )}
        {state.group === 'device' && statsData !== undefined && (
          <DeviceCounts
            stats={statsData}
            onDevice={(id) => {
              set({ device: id, group: 'none' }, { replace: false });
            }}
          />
        )}
      </Card>
      <div className={state.trap === undefined ? undefined : 'netarea-split'}>
        <Card flush={list.data !== undefined} data-testid="netarea-events-list">
          {list.data === undefined ? (
            list.isError ? (
              <ErrorState
                error={errorInfo(list.error)}
                onRetry={() => {
                  void list.refetch();
                }}
              />
            ) : (
              <LoadingState variant="table" rows={8} />
            )
          ) : (
            <>
              <DataTable
                tableId="network-fleet-events"
                caption={t('network:area.events.caption')}
                columns={columns}
                rows={rows}
                rowKey={(row) => row.key}
                onRowOpen={(row) => {
                  if (row.trap_id !== null) {
                    set({ trap: row.trap_id }, { replace: false });
                  }
                }}
                rowAttributes={(row) => ({
                  'data-kind': row.kind,
                  'data-severity': row.severity,
                  'data-type': row.type,
                  'data-key': row.key,
                })}
                empty={
                  filtered
                    ? {
                        title: t('network:area.events.noMatch'),
                        onClearFilters: () => {
                          set(
                            {
                              source: 'all',
                              severity: 'all',
                              device: undefined,
                              site: undefined,
                              room: undefined,
                              critical: false,
                            },
                            { replace: false },
                          );
                        },
                      }
                    : {
                        title: t('network:area.events.none'),
                        description: t('network:area.events.noneHint'),
                      }
                }
              />
              {list.hasNextPage && rows.length < FLEET_EVENTS_MAX && (
                <div className="ndm-more">
                  <button
                    type="button"
                    className="control-button"
                    disabled={list.isFetchingNextPage}
                    onClick={() => {
                      void list.fetchNextPage();
                    }}
                    data-testid="netarea-events-more"
                  >
                    {list.isFetchingNextPage
                      ? t('network:list.loadingMore')
                      : t('network:list.loadMore')}
                  </button>
                </div>
              )}
              {rows.length >= FLEET_EVENTS_MAX && list.hasNextPage && (
                <Notice tone="warn" className="ndm-notice" data-testid="netarea-events-cap">
                  {t('network:area.events.cap', { count: format.number(FLEET_EVENTS_MAX) })}
                </Notice>
              )}
              {isAdmin && state.source === 'trap' && (
                <p className="ndm-muted">{t('network:area.events.unmatchedHint')}</p>
              )}
            </>
          )}
        </Card>
        {state.trap !== undefined && (
          <aside
            className="netarea-side"
            aria-label={t('network:traps.detail')}
            data-testid="netarea-trap-panel"
          >
            <Card
              title={t('network:traps.detail')}
              actions={
                <button
                  type="button"
                  className="control-button control-button--dense"
                  onClick={() => {
                    set({ trap: undefined }, { replace: false });
                  }}
                  data-testid="netarea-trap-panel-close"
                >
                  {t('network:common.close')}
                </button>
              }
            >
              <TrapDetailBody id={state.trap} />
            </Card>
          </aside>
        )}
      </div>
    </>
  );
}

/** The counts per bucket as bars (state, trap and alert stacked; critical marked). */
export function EventBars({
  stats,
  onPick,
}: {
  readonly stats: NetworkEventStats;
  readonly onPick: (from: number, to: number) => void;
}) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const max = Math.max(1, ...stats.buckets.map((b) => b.state + b.trap + b.alert));
  const stepMs = stats.step_seconds * 1000;
  const total = stats.state + stats.trap + stats.alert;
  return (
    <div className="netarea-bars" data-testid="netarea-events-bars" data-step={stats.step_seconds}>
      <p className="netarea-bars__legend">
        <span className="netarea-key netarea-key--state" aria-hidden="true" />
        {t('network:area.kind.state')} <span className="ndm-num">{format.number(stats.state)}</span>{' '}
        <span className="netarea-key netarea-key--trap" aria-hidden="true" />
        {t('network:area.kind.trap')} <span className="ndm-num">{format.number(stats.trap)}</span>{' '}
        <span className="netarea-key netarea-key--alert" aria-hidden="true" />
        {t('network:area.kind.alert')} <span className="ndm-num">{format.number(stats.alert)}</span>{' '}
        <span className="ndm-muted">
          {t('network:area.events.perBucket', { duration: format.duration(stepMs) })}
        </span>
      </p>
      <ol
        className="netarea-bars__plot"
        aria-label={t('network:area.events.barsLabel', { count: total })}
      >
        {stats.buckets.map((b) => {
          const start = Date.parse(b.ts);
          const sum = b.state + b.trap + b.alert;
          const label = t('network:area.events.bar', {
            time: format.dateTimeWithOffset(start),
            count: sum,
            critical: b.critical,
          });
          return (
            <li key={b.ts} className="netarea-bars__bucket">
              <button
                type="button"
                className="netarea-bars__button"
                aria-label={label}
                title={label}
                disabled={sum === 0}
                onClick={() => {
                  onPick(start, start + stepMs);
                }}
                data-count={sum}
                data-critical={b.critical}
              >
                <span
                  className="netarea-bars__seg netarea-bars__seg--alert"
                  style={{ height: `${String((b.alert / max) * 100)}%` }}
                />
                <span
                  className="netarea-bars__seg netarea-bars__seg--trap"
                  style={{ height: `${String((b.trap / max) * 100)}%` }}
                />
                <span
                  className="netarea-bars__seg netarea-bars__seg--state"
                  style={{ height: `${String((b.state / max) * 100)}%` }}
                />
                {b.critical > 0 && <span className="netarea-bars__crit" aria-hidden="true" />}
              </button>
            </li>
          );
        })}
      </ol>
    </div>
  );
}

function DeviceCounts({
  stats,
  onDevice,
}: {
  readonly stats: NetworkEventStats;
  readonly onDevice: (entityId: string) => void;
}) {
  const { t } = useTranslation(['common', 'network']);
  type Row = NetworkEventStats['devices'][number];
  const columns: DataTableColumn<Row>[] = [
    {
      id: 'device',
      header: t('network:area.col.device'),
      value: (row) => row.device?.name ?? null,
      grow: 1,
      minWidth: 160,
      render: (row) => <FleetDevice device={row.device ?? null} />,
    },
    {
      id: 'state',
      header: t('network:area.kind.state'),
      value: (row) => row.state,
      kind: 'count',
      width: 96,
      align: 'end',
    },
    {
      id: 'trap',
      header: t('network:area.kind.trap'),
      value: (row) => row.trap,
      kind: 'count',
      width: 96,
      align: 'end',
    },
    {
      id: 'alert',
      header: t('network:area.kind.alert'),
      value: (row) => row.alert,
      kind: 'count',
      width: 96,
      align: 'end',
    },
    {
      id: 'total',
      header: t('network:area.col.total'),
      value: (row) => row.total,
      kind: 'count',
      width: 96,
      align: 'end',
    },
  ];
  return (
    <div data-testid="netarea-events-by-device">
      <DataTable
        tableId="network-fleet-events-devices"
        caption={t('network:area.events.byDevice')}
        columns={columns}
        rows={stats.devices}
        rowKey={(row) => row.device?.entity_id ?? 'unmatched'}
        onRowOpen={(row) => {
          if (row.device !== null) {
            onDevice(row.device.entity_id);
          }
        }}
        empty={{ title: t('network:area.events.none') }}
      />
    </div>
  );
}
