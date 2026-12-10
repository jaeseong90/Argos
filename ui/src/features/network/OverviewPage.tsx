// SPDX-License-Identifier: Apache-2.0
//
// Network overview `/network` (docs/26 §3.1.1, ADR-0011 C-327): what is wrong now on the visible
// devices and where to start. Tiles of the current values (devices, down, SNMP not responding,
// warning, critical links down, traps in the last hour, open alerts, collection errors) lead to
// the filtered lists; the "now" sections (devices down or not responding with where they are,
// critical links down, open network alerts, interfaces and devices over a threshold, the last
// hour's events, a small map of the problem devices) fold away when empty, and with nothing wrong
// the page says so with the last check. Refreshes every 15 seconds; the top bar's team filter
// narrows everything (one `GET /network/overview`).
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  useNetworkOverview,
  type NetworkFleetEvent,
  type NetworkHotDevice,
  type NetworkHotInterface,
  type NetworkLinkDown,
  type NetworkOpenAlert,
  type NetworkOverview,
  type NetworkProblemDevice,
} from '../../api/networkFleet';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { useClock } from '../../state/useTimeRange';
import { formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';

import {
  FleetDevice,
  FleetEventWhat,
  LocationText,
  SeverityTag,
  useNetworkTeams,
} from './fleetParts';
import { NetworkMiniMap } from './NetworkMiniMap';
import { Ago, DeviceStateBadge } from './parts';
import {
  ADMIN_NETWORK_PATH,
  DEVICES_PATH,
  devicePath,
  EVENTS_PATH,
  interfacePath,
  INTERFACES_PATH,
} from './paths';

import '../../components/controls.css';
import './network.css';

/** Whether the overview has nothing wrong now. */
export function nothingWrong(overview: NetworkOverview): boolean {
  const t = overview.tiles;
  return (
    t.down === 0 &&
    t.unresponsive === 0 &&
    t.warning === 0 &&
    t.critical_links_down === 0 &&
    t.open_alerts === 0 &&
    t.collection_errors === 0
  );
}

interface TileSpec {
  readonly id: string;
  readonly label: string;
  readonly value: number | null;
  readonly tone: 'neutral' | 'down' | 'warn';
  readonly href: string;
  readonly note?: string;
}

function OverviewTile({ tile }: { readonly tile: TileSpec }) {
  const format = useFormat();
  const problem = tile.value !== null && tile.value > 0 && tile.tone !== 'neutral';
  return (
    <Link
      to={tile.href}
      className={`ndm-tile ndm-tile--${problem ? tile.tone : 'neutral'}`}
      data-testid={`netarea-tile-${tile.id}`}
      data-value={tile.value ?? 'null'}
    >
      <span className="ndm-tile__label">{tile.label}</span>
      <span className="ndm-tile__value" data-testid={`netarea-tile-${tile.id}-value`}>
        {tile.value === null ? MISSING_DASH : format.number(tile.value)}
      </span>
      {tile.note !== undefined && <span className="ndm-tile__note">{tile.note}</span>}
    </Link>
  );
}

export function NetworkOverviewPage() {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const canManage = useCan('network.manage');
  const teams = useNetworkTeams();
  const now = useClock(10_000);
  const query = useNetworkOverview(teams.names, teams.ready);
  const data = query.data?.data;
  const screenState: 'loading' | 'error' | 'ready' =
    data === undefined ? (query.isError ? 'error' : 'loading') : 'ready';
  return (
    <section
      className="ndm netarea"
      aria-labelledby="netarea-overview-title"
      data-testid="netarea-overview"
      data-state={screenState}
      aria-busy={query.isFetching}
    >
      <PageHeader
        title={t('network:area.overview.title')}
        titleId="netarea-overview-title"
        description={t('network:area.overview.description')}
        actions={
          canManage ? (
            <Link className="control-button" to={ADMIN_NETWORK_PATH} data-testid="netarea-admin">
              {t('network:area.overview.manage')}
            </Link>
          ) : undefined
        }
      />
      {data === undefined ? (
        query.isError ? (
          <ErrorState
            error={errorInfo(query.error)}
            onRetry={() => {
              void query.refetch();
            }}
          />
        ) : (
          <LoadingState variant="tiles" />
        )
      ) : (
        <>
          {query.isError && (
            <Notice tone="warn" data-testid="netarea-refresh-error">
              {t('network:list.refreshError')}
            </Notice>
          )}
          <div
            className="ndm-tiles"
            role="group"
            aria-label={t('network:area.overview.tiles')}
            data-testid="netarea-tiles"
          >
            {tilesOf(data, t).map((tile) => (
              <OverviewTile key={tile.id} tile={tile} />
            ))}
          </div>
          {nothingWrong(data) ? (
            <Notice tone="success" data-testid="netarea-ok">
              {data.tiles.devices === 0
                ? t('network:area.overview.noDevices')
                : t('network:area.overview.ok')}{' '}
              {data.last_check !== null && (
                <span className="ndm-muted" data-testid="netarea-last-check">
                  {t('network:area.overview.lastCheck', {
                    time: format.dateTimeWithOffset(Date.parse(data.last_check)),
                  })}
                </span>
              )}
            </Notice>
          ) : (
            <p className="ndm-muted" data-testid="netarea-last-check">
              {data.last_check === null
                ? null
                : t('network:area.overview.lastCheck', {
                    time: format.dateTimeWithOffset(Date.parse(data.last_check)),
                  })}
            </p>
          )}
          <div className="netarea-grid">
            {data.problem_devices.length > 0 && (
              <ProblemDevices rows={data.problem_devices} now={now} />
            )}
            {data.critical_links_down.length > 0 && (
              <LinksDown rows={data.critical_links_down} now={now} />
            )}
            {data.open_alerts.length > 0 && <OpenAlerts rows={data.open_alerts} now={now} />}
            {data.hot_interfaces.length > 0 && <HotInterfaces rows={data.hot_interfaces} />}
            {data.hot_devices.length > 0 && <HotDevices rows={data.hot_devices} />}
            {data.recent_events.length > 0 && <RecentEvents rows={data.recent_events} now={now} />}
            {data.map_devices.length > 0 && (
              <Card
                title={t('network:area.overview.map')}
                description={t('network:area.overview.mapHint', {
                  count: data.map_devices_total,
                })}
                data-testid="netarea-ov-map"
              >
                <NetworkMiniMap nodeIds={data.map_devices} />
              </Card>
            )}
          </div>
        </>
      )}
    </section>
  );
}

function tilesOf(
  data: NetworkOverview,
  t: ReturnType<typeof useTranslation<['common', 'network']>>['t'],
): TileSpec[] {
  const tiles = data.tiles;
  return [
    {
      id: 'devices',
      label: t('network:summary.devices'),
      value: tiles.devices,
      tone: 'neutral',
      href: DEVICES_PATH,
    },
    {
      id: 'down',
      label: t('network:summary.down'),
      value: tiles.down,
      tone: 'down',
      href: `${DEVICES_PATH}?state=down`,
    },
    {
      id: 'unresponsive',
      label: t('network:summary.unresponsive'),
      value: tiles.unresponsive,
      tone: 'warn',
      href: `${DEVICES_PATH}?state=unresponsive`,
    },
    {
      id: 'warning',
      label: t('network:area.overview.warning'),
      value: tiles.warning,
      tone: 'warn',
      href: `${INTERFACES_PATH}?filter=util`,
    },
    {
      id: 'critical-links',
      label: t('network:summary.criticalLinks'),
      value: tiles.critical_links_down,
      tone: 'down',
      href: `${INTERFACES_PATH}?filter=down,critical`,
    },
    {
      id: 'traps',
      label: t('network:summary.traps'),
      value: tiles.traps_1h ?? null,
      tone: 'neutral',
      href: `${EVENTS_PATH}?view=traps&range=1h`,
      ...(tiles.traps_1h === null ? { note: t('network:summary.trapsOff') } : {}),
    },
    {
      id: 'alerts',
      label: t('network:area.overview.openAlerts'),
      value: tiles.open_alerts,
      tone: 'down',
      href: `${EVENTS_PATH}?source=alert`,
    },
    {
      id: 'collection-errors',
      label: t('network:summary.collectionErrors'),
      value: tiles.collection_errors,
      tone: 'warn',
      href: DEVICES_PATH,
    },
  ];
}

function ProblemDevices({
  rows,
  now,
}: {
  readonly rows: readonly NetworkProblemDevice[];
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'network']);
  const columns: DataTableColumn<NetworkProblemDevice>[] = [
    {
      id: 'state',
      header: t('network:list.col.state'),
      value: (row) => row.device.state,
      width: 168,
      render: (row) => <DeviceStateBadge state={row.device.state} />,
    },
    {
      id: 'name',
      header: t('network:list.col.name'),
      value: (row) => row.device.name,
      grow: 1,
      minWidth: 140,
      render: (row) => <FleetDevice device={row.device} />,
    },
    {
      id: 'since',
      header: t('network:area.col.since'),
      value: (row) => (row.since === null ? null : Date.parse(row.since)),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.since ?? null} now={now} />,
    },
    {
      id: 'location',
      header: t('network:area.col.location'),
      value: (row) => row.location?.rack ?? null,
      grow: 1,
      minWidth: 160,
      render: (row) => <LocationText location={row.location ?? null} link />,
    },
    {
      id: 'alerts',
      header: t('network:area.col.alerts'),
      value: (row) => row.open_alerts,
      kind: 'count',
      width: 88,
      align: 'end',
    },
  ];
  return (
    <Card
      title={t('network:area.overview.problemDevices')}
      tone="down"
      flush
      data-testid="netarea-ov-devices"
    >
      <DataTable
        tableId="netarea-ov-devices"
        caption={t('network:area.overview.problemDevices')}
        columns={columns}
        rows={rows}
        rowKey={(row) => row.device.entity_id}
        rowAttributes={(row) => ({ 'data-entity-id': row.device.entity_id })}
      />
    </Card>
  );
}

function LinksDown({
  rows,
  now,
}: {
  readonly rows: readonly NetworkLinkDown[];
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'network']);
  return (
    <Card title={t('network:area.overview.linksDown')} tone="down" data-testid="netarea-ov-links">
      <ul className="netarea-list">
        {rows.map((row) => (
          <li key={`${row.device.entity_id}:${row.interface_entity_id ?? row.name}`}>
            <FleetDevice device={row.device} />{' '}
            {row.interface_entity_id === null ? (
              <SafeText value={row.name} />
            ) : (
              <Link to={interfacePath(row.interface_entity_id)} data-testid="netarea-link-iface">
                <SafeText value={row.name} />
              </Link>
            )}
            {row.if_alias !== null && (
              <span className="ndm-muted">
                {' '}
                <SafeText value={row.if_alias} />
              </span>
            )}{' '}
            <Ago iso={row.since ?? null} now={now} />
          </li>
        ))}
      </ul>
    </Card>
  );
}

function OpenAlerts({
  rows,
  now,
}: {
  readonly rows: readonly NetworkOpenAlert[];
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'network']);
  return (
    <Card title={t('network:area.overview.alerts')} data-testid="netarea-ov-alerts">
      <ul className="netarea-list">
        {rows.map((row) => (
          <li key={row.event_id} data-severity={row.severity} data-state={row.state}>
            <SeverityTag severity={row.severity} />{' '}
            <Link to={`/alerts?alert=${encodeURIComponent(row.event_id)}`}>
              <SafeText value={row.rule_name} />
            </Link>{' '}
            {row.device !== null && <FleetDevice device={row.device} />}
            {row.interface !== null && (
              <span className="ndm-muted">
                {' '}
                <SafeText value={row.interface} />
              </span>
            )}{' '}
            {row.state === 'ACKED' && <span className="pill">{t('network:area.acked')}</span>}{' '}
            <Ago iso={row.since} now={now} />
          </li>
        ))}
      </ul>
    </Card>
  );
}

function HotInterfaces({ rows }: { readonly rows: readonly NetworkHotInterface[] }) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const pct = (v: number | null | undefined, digits: number) =>
    v === null || v === undefined ? MISSING_DASH : formatPercent(v / 100, format.locale, digits);
  return (
    <Card title={t('network:area.overview.hotInterfaces')} data-testid="netarea-ov-ifaces">
      <ul className="netarea-list">
        {rows.map((row) => (
          <li
            key={`${row.device.entity_id}:${row.interface_entity_id ?? row.name}`}
            data-level={row.level}
          >
            <SeverityTag severity={row.level} /> <FleetDevice device={row.device} />{' '}
            {row.interface_entity_id === null ? (
              <SafeText value={row.name} />
            ) : (
              <Link to={interfacePath(row.interface_entity_id)}>
                <SafeText value={row.name} />
              </Link>
            )}{' '}
            <span className="ndm-num">
              {t('network:area.overview.util', { value: pct(row.utilization_percent, 1) })}
            </span>
            {(row.error_percent ?? 0) > 0 && (
              <span className="ndm-num">
                {' · '}
                {t('network:area.overview.errors', { value: pct(row.error_percent, 2) })}
              </span>
            )}
            {(row.discard_percent ?? 0) > 0 && (
              <span className="ndm-num">
                {' · '}
                {t('network:area.overview.discards', { value: pct(row.discard_percent, 2) })}
              </span>
            )}
          </li>
        ))}
      </ul>
    </Card>
  );
}

function HotDevices({ rows }: { readonly rows: readonly NetworkHotDevice[] }) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const pct = (v: number | null | undefined) =>
    v === null || v === undefined ? MISSING_DASH : formatPercent(v / 100, format.locale, 0);
  return (
    <Card title={t('network:area.overview.hotDevices')} data-testid="netarea-ov-hot-devices">
      <ul className="netarea-list">
        {rows.map((row) => (
          <li key={row.device.entity_id} data-level={row.level}>
            <SeverityTag severity={row.level} />{' '}
            <Link to={devicePath(row.device.entity_id)}>
              <SafeText value={row.device.name} />
            </Link>{' '}
            <span className="ndm-num">
              {t('network:area.overview.cpuMem', {
                cpu: pct(row.cpu_percent),
                memory: pct(row.memory_percent),
              })}
            </span>
            {row.hardware.map((h) => (
              <span key={h.kind} className="pill pill--warn" data-hw={h.kind}>
                {t(`network:area.hardware.${h.kind}`)}: {t(`network:area.hardware.${h.status}`)}
              </span>
            ))}
          </li>
        ))}
      </ul>
    </Card>
  );
}

function RecentEvents({
  rows,
  now,
}: {
  readonly rows: readonly NetworkFleetEvent[];
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'network']);
  return (
    <Card
      title={t('network:area.overview.recent')}
      actions={
        <Link to={`${EVENTS_PATH}?range=1h`} data-testid="netarea-ov-events-all">
          {t('network:area.overview.allEvents')}
        </Link>
      }
      data-testid="netarea-ov-events"
    >
      <ul className="netarea-list">
        {rows.map((row) => (
          <li key={row.key} data-kind={row.kind} data-severity={row.severity}>
            <Ago iso={row.ts} now={now} /> <SeverityTag severity={row.severity} />{' '}
            <FleetDevice device={row.device ?? null} /> <FleetEventWhat event={row} />
          </li>
        ))}
      </ul>
    </Card>
  );
}
