// SPDX-License-Identifier: Apache-2.0
//
// The parts of one device's page that the network area added (docs/26 §3.2, ADR-0011 C-327):
// - the overview's context band: open alerts, recent changes (state events of 7 days), where it is
//   mounted (a small drawing of its rack with a link to the room and the rack) and the states of
//   its LLDP/CDP neighbours;
// - the connection tab (was "Neighbours"): the neighbour table, the manual links, the
//   administrator dependencies above and below, what goes down with this device (the impact
//   range of docs/26 §3.3, hidden devices counted only, SEC-135) and a small map centred on it;
// - the events tab: the device's state events, traps and alerts in one stream (the events
//   screen's API with the device as filter), a trap opening its detail beside the list;
// - the ports tab: the port panel of the rack screen (state and utilisation per port, a port
//   opens its interface).
// Device- and operator-typed strings render through SafeText only (SEC-124).
import { keepPreviousData, useInfiniteQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../api/errors';
import { useFacilityRack } from '../../api/facility';
import { NETWORK_REFRESH_MS, useNetworkInterfaces } from '../../api/network';
import {
  FLEET_EVENTS_MAX,
  FLEET_EVENTS_RANGE_MAX_MS,
  listFleetEvents,
  networkFleetKeys,
  useDeviceImpact,
  useDeviceManualLinks,
  useNetworkDeviceContext,
  type NetworkDeviceContext,
  type NetworkFleetEvent,
  type TopologyImpactNode,
  type TopologyManualLink,
} from '../../api/networkFleet';
import { useTopology } from '../../api/topology';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { NETWORK_EVENT_SOURCES, NetworkDeviceQ } from '../../state/networkUrlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { useFigureLabels } from '../facility/labels';
import { toRack } from '../facility/model/wire';
import { PortPanel } from '../facility/PortPanel';
import { RackElevation } from '../facility/RackElevation';
import { toTopologyModel } from '../topology/model/wire';

import { EventsTab, NeighborsTab } from './deviceTabs';
import { EventChange, EventTypeBadge } from './events';
import { FleetEventWhat, LocationText, SeverityTag } from './fleetParts';
import { NetworkMiniMap } from './NetworkMiniMap';
import { Ago, DeviceStateBadge, InterfaceStateBadge } from './parts';
import { devicePath, facilityRoomPath, interfacePath, topologyNodePath } from './paths';
import { TrapDetailBody } from './TrapsPage';

import '../facility/facility.css';
import './network.css';

// ---------------------------------------------------------------------------------------------
// Overview: the context band
// ---------------------------------------------------------------------------------------------

export function DeviceContextBand({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const query = useNetworkDeviceContext(entityId);
  const now = useClock(30_000);
  const context = query.data?.data;
  if (context === undefined) {
    return query.isError ? (
      <ErrorState
        error={errorInfo(query.error)}
        compact
        onRetry={() => {
          void query.refetch();
        }}
      />
    ) : (
      <LoadingState variant="block" />
    );
  }
  return (
    <div className="netarea-grid" data-testid="netarea-device-context">
      <Card
        title={t('network:area.device.alerts', { count: context.open_alerts.length })}
        compact
        data-testid="netarea-device-alerts"
      >
        {context.open_alerts.length === 0 ? (
          <p className="ndm-muted">{t('network:area.device.noAlerts')}</p>
        ) : (
          <ul className="netarea-list">
            {context.open_alerts.map((a) => (
              <li key={a.event_id} data-severity={a.severity} data-state={a.state}>
                <SeverityTag severity={a.severity} />{' '}
                <Link to={`/alerts?alert=${encodeURIComponent(a.event_id)}`}>
                  <SafeText value={a.rule_name} />
                </Link>
                {a.interface !== null && (
                  <span className="ndm-muted">
                    {' '}
                    <SafeText value={a.interface} />
                  </span>
                )}{' '}
                {a.state === 'ACKED' && <span className="pill">{t('network:area.acked')}</span>}{' '}
                <Ago iso={a.since} now={now} />
              </li>
            ))}
          </ul>
        )}
      </Card>
      <Card title={t('network:area.device.changes')} compact data-testid="netarea-device-changes">
        {context.recent_changes.length === 0 ? (
          <p className="ndm-muted">{t('network:area.device.noChanges')}</p>
        ) : (
          <ul className="ndm-steps">
            {context.recent_changes.map((event, index) => (
              <li key={`${event.ts}-${String(index)}`} data-type={event.type}>
                <EventTypeBadge type={event.type} />
                <Ago iso={event.ts} now={now} />
                <EventChange event={event} />
              </li>
            ))}
          </ul>
        )}
      </Card>
      <LocationCard context={context} entityId={entityId} />
      <Card
        title={t('network:area.device.neighbors')}
        compact
        data-testid="netarea-device-neighbors"
        actions={
          <Link
            to={`${devicePath(entityId)}?tab=connection`}
            data-testid="netarea-device-connection"
          >
            {t('network:area.device.openConnection')}
          </Link>
        }
      >
        {context.neighbors.total === 0 ? (
          <p className="ndm-muted">{t('network:neighbors.none')}</p>
        ) : (
          <p className="netarea-counts" data-total={context.neighbors.total}>
            {Object.entries(context.neighbors.by_state).map(([state, count]) => (
              <span key={state} className="netarea-count" data-state={state}>
                <DeviceStateBadge state={state} /> <span className="ndm-num">{count}</span>
              </span>
            ))}
            {context.neighbors.unmanaged > 0 && (
              <span className="netarea-count" data-state="unmanaged">
                {t('network:area.device.unmanaged')}{' '}
                <span className="ndm-num">{context.neighbors.unmanaged}</span>
              </span>
            )}
          </p>
        )}
      </Card>
    </div>
  );
}

function LocationCard({
  context,
  entityId,
}: {
  readonly context: NetworkDeviceContext;
  readonly entityId: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const location = context.location ?? null;
  return (
    <Card title={t('network:area.device.location')} compact data-testid="netarea-device-location">
      {location === null ? (
        <p className="ndm-muted">{t('network:area.device.notPlaced')}</p>
      ) : (
        <>
          <p>
            <LocationText location={location} link />
          </p>
          <p>
            <Link to={facilityRoomPath(location.room_id)} data-testid="netarea-device-room">
              {t('network:area.device.openRoom')}
            </Link>
          </p>
          <SmallRack rackId={location.rack_id} entityId={entityId} />
        </>
      )}
    </Card>
  );
}

/** The device's rack drawn small, the device selected. */
function SmallRack({ rackId, entityId }: { readonly rackId: string; readonly entityId: string }) {
  const figureLabels = useFigureLabels();
  const query = useFacilityRack(rackId);
  const model = useMemo(
    () => (query.data === undefined ? null : toRack(query.data.data)),
    [query.data],
  );
  if (model === null) {
    return null;
  }
  const mine = model.items.find((i) => i.entity?.id === entityId) ?? null;
  return (
    <div className="netarea-rack" data-testid="netarea-device-rack">
      <RackElevation
        rack={model.rack}
        items={model.items}
        selectedId={mine?.id ?? null}
        unitPx={8}
        columnPx={132}
        figureLabels={figureLabels}
        data-testid="netarea-device-rack-figure"
      />
    </div>
  );
}

// ---------------------------------------------------------------------------------------------
// Connection
// ---------------------------------------------------------------------------------------------

export function ConnectionTab({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const impact = useDeviceImpact(entityId);
  const affected = impact.data?.data.affected;
  const affectedIds = useMemo(() => (affected ?? []).map((n) => n.id), [affected]);
  return (
    <div className="netarea-connection" data-testid="netarea-connection">
      <div className="netarea-grid">
        <ImpactCard entityId={entityId} query={impact} />
        <Card title={t('network:area.connection.map')} compact data-testid="netarea-connection-map">
          <NetworkMiniMap
            nodeIds={affectedIds}
            around={entityId}
            focusId={entityId}
            data-testid="netarea-connection-minimap"
          />
        </Card>
      </div>
      <NeighborsTab entityId={entityId} />
      <div className="netarea-grid">
        <ManualLinksCard entityId={entityId} />
        <DependenciesCard entityId={entityId} />
      </div>
    </div>
  );
}

function ImpactCard({
  entityId,
  query,
}: {
  readonly entityId: string;
  readonly query: ReturnType<typeof useDeviceImpact>;
}) {
  const { t } = useTranslation(['common', 'network']);
  const data = query.data?.data;
  const columns: DataTableColumn<TopologyImpactNode>[] = [
    {
      id: 'state',
      header: t('network:list.col.state'),
      value: (row) => row.state,
      width: 168,
      render: (row) =>
        row.kind === 'unmanaged' ? (
          <span className="ndm-muted">{t('network:area.device.unmanaged')}</span>
        ) : (
          <DeviceStateBadge state={row.state} />
        ),
    },
    {
      id: 'name',
      header: t('network:list.col.name'),
      value: (row) => row.name,
      grow: 1,
      minWidth: 160,
      render: (row) =>
        row.kind === 'device' ? (
          <Link to={devicePath(row.id)}>
            <SafeText value={row.name} />
          </Link>
        ) : (
          <Link to={topologyNodePath(row.id)}>
            <SafeText value={row.name} />
          </Link>
        ),
    },
    {
      id: 'reason',
      header: t('network:area.connection.reason'),
      value: (row) => row.reason,
      width: 160,
      render: (row) => t(`network:area.connection.reasons.${row.reason}`),
    },
  ];
  return (
    <Card
      title={t('network:area.connection.impact')}
      description={
        data === undefined
          ? t('network:area.connection.impactHint')
          : t(`network:area.connection.basis.${data.root_basis}`)
      }
      compact
      data-testid="netarea-impact"
    >
      {data === undefined ? (
        query.isError ? (
          <ErrorState
            error={errorInfo(query.error)}
            compact
            onRetry={() => {
              void query.refetch();
            }}
          />
        ) : (
          <LoadingState variant="table" rows={3} />
        )
      ) : (
        <>
          <p className="netarea-counts" data-testid="netarea-impact-counts">
            <span className="netarea-count" data-kind="devices">
              {t('network:area.connection.affectedDevices')}{' '}
              <span className="ndm-num" data-testid="netarea-impact-devices">
                {data.affected_devices}
              </span>
            </span>
            <span className="netarea-count" data-kind="unmanaged">
              {t('network:area.device.unmanaged')}{' '}
              <span className="ndm-num">{data.affected_unmanaged}</span>
            </span>
            {data.hidden_affected > 0 && (
              <span
                className="netarea-count"
                data-kind="hidden"
                data-testid="netarea-impact-hidden"
              >
                {t('network:area.connection.hidden', { count: data.hidden_affected })}
              </span>
            )}
            {data.root !== null && data.root.id !== entityId && (
              <span className="netarea-count" data-kind="root">
                {t('network:area.connection.root')}{' '}
                <Link to={devicePath(data.root.id)}>
                  <SafeText value={data.root.name} />
                </Link>
              </span>
            )}
          </p>
          {data.truncated && (
            <Notice tone="warn" className="ndm-notice">
              {t('network:area.connection.truncated')}
            </Notice>
          )}
          <DataTable
            tableId="network-impact"
            caption={t('network:area.connection.impact')}
            columns={columns}
            rows={data.affected}
            rowKey={(row) => row.id}
            rowAttributes={(row) => ({ 'data-node': row.id, 'data-reason': row.reason })}
            empty={{ title: t('network:area.connection.noImpact') }}
            maxHeight={280}
            density="compact"
          />
        </>
      )}
    </Card>
  );
}

function ManualLinksCard({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const query = useDeviceManualLinks(entityId);
  const data = query.data?.data;
  const columns: DataTableColumn<TopologyManualLink>[] = [
    {
      id: 'local',
      header: t('network:neighbors.col.local'),
      value: (row) => endOf(row, entityId).local.interface ?? null,
      minWidth: 120,
      grow: 1,
      render: (row) => <LinkEnd end={endOf(row, entityId).local} withDevice={false} />,
    },
    {
      id: 'remote',
      header: t('network:neighbors.col.remote'),
      value: (row) => endOf(row, entityId).remote.device_name,
      minWidth: 160,
      grow: 1,
      render: (row) => <LinkEnd end={endOf(row, entityId).remote} withDevice />,
    },
    {
      id: 'status',
      header: t('network:list.col.state'),
      value: (row) => row.status,
      width: 120,
      render: (row) => (
        <span data-status={row.status}>
          {t(`network:area.connection.linkStatus.${row.status}`)}
        </span>
      ),
    },
    {
      id: 'description',
      header: t('network:area.connection.description'),
      value: (row) => row.description ?? null,
      grow: 1,
      minWidth: 120,
      render: (row) =>
        row.description === null ? (
          <span className="ndm-muted">—</span>
        ) : (
          <SafeText value={row.description} />
        ),
    },
  ];
  return (
    <Card
      title={t('network:area.connection.manual')}
      description={t('network:area.connection.manualHint')}
      compact
      data-testid="netarea-manual-links"
    >
      {data === undefined ? (
        query.isError ? (
          <ErrorState error={errorInfo(query.error)} compact />
        ) : (
          <LoadingState variant="table" rows={2} />
        )
      ) : (
        <>
          <DataTable
            tableId="network-manual-links"
            caption={t('network:area.connection.manual')}
            columns={columns}
            rows={data.links}
            rowKey={(row) => row.id}
            rowAttributes={(row) => ({ 'data-observed': row.observed ? 'true' : 'false' })}
            empty={{ title: t('network:area.connection.noManual') }}
            density="compact"
          />
          {data.hidden_links > 0 && (
            <p className="ndm-muted">
              {t('network:area.connection.hiddenLinks', { count: data.hidden_links })}
            </p>
          )}
        </>
      )}
    </Card>
  );
}

type ManualEnd = TopologyManualLink['a'];

function endOf(
  link: TopologyManualLink,
  entityId: string,
): { readonly local: ManualEnd; readonly remote: ManualEnd } {
  return link.a.device === entityId
    ? { local: link.a, remote: link.b }
    : { local: link.b, remote: link.a };
}

function LinkEnd({ end, withDevice }: { readonly end: ManualEnd; readonly withDevice: boolean }) {
  return (
    <span className="ndm-name-cell">
      {withDevice && (
        <Link to={devicePath(end.device)}>
          <SafeText value={end.device_name} />
        </Link>
      )}
      {end.interface !== null && (
        <>
          {end.interface_entity_id === null ? (
            <SafeText value={end.interface} />
          ) : (
            <Link to={interfacePath(end.interface_entity_id)}>
              <SafeText value={end.interface} />
            </Link>
          )}
          {end.interface_status !== null && <InterfaceStateBadge status={end.interface_status} />}
        </>
      )}
    </span>
  );
}

function DependenciesCard({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const query = useTopology(null);
  const deps = useMemo(() => {
    if (query.data === undefined) return null;
    const graph = toTopologyModel(query.data.data).graph;
    const byId = new Map(graph.nodes.map((n) => [n.id, n]));
    const up = graph.dependencies.filter((d) => d.from === entityId).map((d) => byId.get(d.to));
    const down = graph.dependencies.filter((d) => d.to === entityId).map((d) => byId.get(d.from));
    return {
      up: up.filter((n) => n !== undefined),
      down: down.filter((n) => n !== undefined),
    };
  }, [query.data, entityId]);
  return (
    <Card
      title={t('network:area.connection.dependencies')}
      compact
      data-testid="netarea-dependencies"
    >
      {deps === null ? (
        <LoadingState variant="block" />
      ) : deps.up.length === 0 && deps.down.length === 0 ? (
        <p className="ndm-muted">{t('network:area.connection.noDependencies')}</p>
      ) : (
        <dl className="netarea-deps">
          <dt>{t('network:area.connection.dependsOn')}</dt>
          <dd data-testid="netarea-deps-up">
            {deps.up.length === 0
              ? '—'
              : deps.up.map((n) => (
                  <span key={n.id} className="netarea-dep">
                    <Link to={devicePath(n.id)}>
                      <SafeText value={n.name} />
                    </Link>{' '}
                    <DeviceStateBadge state={n.state} />
                  </span>
                ))}
          </dd>
          <dt>{t('network:area.connection.dependents')}</dt>
          <dd data-testid="netarea-deps-down">
            {deps.down.length === 0
              ? '—'
              : deps.down.map((n) => (
                  <span key={n.id} className="netarea-dep">
                    <Link to={devicePath(n.id)}>
                      <SafeText value={n.name} />
                    </Link>{' '}
                    <DeviceStateBadge state={n.state} />
                  </span>
                ))}
          </dd>
        </dl>
      )}
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Events: state events, traps and alerts of the device in one stream
// ---------------------------------------------------------------------------------------------

export function DeviceEventsTab({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const { state, set } = useUrlState(NetworkDeviceQ);
  const source = state.evsource;
  return (
    <div className="netarea-device-events">
      <div className="ndm-toolbar">
        <Segmented
          ariaLabel={t('network:area.events.source')}
          value={source}
          options={NETWORK_EVENT_SOURCES.map((value) => ({
            value,
            label: t(`network:area.events.sources.${value}`),
            'data-testid': `netarea-device-events-${value}`,
          }))}
          dense
          onChange={(next) => {
            set({ evsource: next }, { replace: true });
          }}
        />
      </div>
      {source === 'state' ? (
        <EventsTab entityId={entityId} />
      ) : (
        <DeviceStream entityId={entityId} source={source} />
      )}
    </div>
  );
}

/** The device's lines of the events screen's merged stream (all sources, traps or alerts). */
function DeviceStream({
  entityId,
  source,
}: {
  readonly entityId: string;
  readonly source: 'all' | 'trap' | 'alert';
}) {
  const { t } = useTranslation(['common', 'network']);
  const time = useTimeRange();
  const now = useClock(10_000);
  const [trap, setTrap] = useState<string | null>(null);
  const to = time.queryRange.to;
  const from = Math.max(time.queryRange.from, to - FLEET_EVENTS_RANGE_MAX_MS);
  const filter = {
    from,
    to,
    devices: [entityId],
    kinds: source === 'all' ? [] : [source],
  };
  const list = useInfiniteQuery({
    queryKey: networkFleetKeys.events({
      from: String(from),
      to: String(to),
      device: entityId,
      source,
    }),
    queryFn: ({ pageParam, signal }) =>
      listFleetEvents(filter, pageParam === null ? {} : { cursor: pageParam }, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.meta.next_cursor ?? null,
    refetchInterval: time.live ? NETWORK_REFRESH_MS : false,
    placeholderData: keepPreviousData,
    retry: false,
  });
  const rows = useMemo(() => list.data?.pages.flatMap((p) => p.data) ?? [], [list.data]);
  const columns: DataTableColumn<NetworkFleetEvent>[] = [
    {
      id: 'ts',
      header: t('network:events.col.time'),
      value: (row) => Date.parse(row.ts),
      kind: 'datetime',
      width: 176,
    },
    {
      id: 'severity',
      header: t('network:area.col.severity'),
      value: (row) => row.severity,
      width: 112,
      render: (row) => <SeverityTag severity={row.severity} />,
    },
    {
      id: 'what',
      header: t('network:area.col.what'),
      value: (row) => row.type,
      grow: 3,
      minWidth: 240,
      render: (row) => <FleetEventWhat event={row} />,
    },
    {
      id: 'ago',
      header: t('network:area.col.ago'),
      value: (row) => Date.parse(row.ts),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.ts} now={now} />,
    },
  ];
  return (
    <div className={trap === null ? undefined : 'netarea-split'}>
      <Card
        title={t('network:events.title')}
        flush={list.data !== undefined}
        data-testid="netarea-device-stream"
      >
        {from > time.queryRange.from && (
          <Notice tone="info" className="ndm-notice" data-testid="netarea-device-stream-clamped">
            {t('network:area.events.clamped')}
          </Notice>
        )}
        {list.data === undefined ? (
          list.isError ? (
            <ErrorState
              error={errorInfo(list.error)}
              onRetry={() => {
                void list.refetch();
              }}
            />
          ) : (
            <LoadingState variant="table" rows={6} />
          )
        ) : (
          <>
            <DataTable
              tableId="network-device-events"
              caption={t('network:events.title')}
              columns={columns}
              rows={rows}
              rowKey={(row) => row.key}
              onRowOpen={(row) => {
                if (row.trap_id !== null) {
                  setTrap(row.trap_id);
                }
              }}
              rowAttributes={(row) => ({
                'data-kind': row.kind,
                'data-type': row.type,
                'data-severity': row.severity,
              })}
              empty={{
                title: t('network:events.none'),
                description: t('network:events.noneHint'),
              }}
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
                  data-testid="netarea-device-events-more"
                >
                  {t('network:list.loadMore')}
                </button>
              </div>
            )}
          </>
        )}
      </Card>
      {trap !== null && (
        <aside className="netarea-side" aria-label={t('network:traps.detail')}>
          <Card
            title={t('network:traps.detail')}
            actions={
              <button
                type="button"
                className="control-button control-button--dense"
                onClick={() => {
                  setTrap(null);
                }}
                data-testid="netarea-device-trap-close"
              >
                {t('network:common.close')}
              </button>
            }
            data-testid="netarea-device-trap"
          >
            <TrapDetailBody id={trap} />
          </Card>
        </aside>
      )}
    </div>
  );
}

// ---------------------------------------------------------------------------------------------
// Ports
// ---------------------------------------------------------------------------------------------

export function PortsTab({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const query = useNetworkInterfaces(entityId, { monitored: 'all', limit: 200 });
  return (
    <Card
      title={t('network:area.ports.title')}
      description={t('network:area.ports.hint')}
      data-testid="netarea-ports"
    >
      {query.data === undefined ? (
        query.isError ? (
          <ErrorState error={errorInfo(query.error)} compact />
        ) : (
          <LoadingState variant="block" />
        )
      ) : (
        <PortPanel
          ports={query.data.data.map((i) => ({
            ifIndex: i.if_index,
            entityId: i.entity_id,
            status: i.status,
            monitored: i.monitored,
            name: i.if_name ?? i.name,
          }))}
          data-testid="netarea-port-panel"
        />
      )}
    </Card>
  );
}
