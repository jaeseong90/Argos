// SPDX-License-Identifier: Apache-2.0
//
// One monitored interface `/network/interfaces/:entityId` (docs/24 §12.4, ADR-0011 C-307): state,
// device, alias, speed (and the expected one when it runs slower), availability over 24 hours, 7
// and 30 days, the state over the global range as a timeline with its changes (flaps), then traffic
// (bits per second in and out), utilisation, packets per second, error and discard percentages and
// the speed on the shared charts. Refreshes every 15 seconds. Device strings are SafeText only.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  listNetworkEvents,
  NETWORK_EVENTS_MAX,
  NETWORK_REFRESH_MS,
  useNetworkInterface,
  useNetworkRead,
  type NetworkEvent,
  type NetworkInterfaceDetail,
} from '../../api/network';
import { Card } from '../../components/Card';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { NavIcon } from '../../components/NavIcon';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { hrefWithState, useEntityId } from '../../routes/navigation';
import { NetworkInterfaceQ } from '../../state/networkUrlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';

import { interfaceFilters, NdmCharts, type NdmChartSpec } from './charts';
import { EVENTS_MAX_RANGE_MS, EventChange, EventTypeBadge } from './events';
import { formatSpeed, interfaceStateTone, ratePair, stateSpans } from './model';
import {
  Ago,
  AvailabilityFigures,
  BitRate,
  DeviceStateBadge,
  Fact,
  InterfaceStateBadge,
  ReadState,
} from './parts';
import { devicePath, NETWORK_PATH } from './paths';

import '../../components/controls.css';
import './network.css';

export function InterfacePage() {
  const { t } = useTranslation(['common', 'network']);
  const navigate = useNavigate();
  const entityId = useEntityId();
  const { state } = useUrlState(NetworkInterfaceQ);
  const query = useNetworkInterface(entityId);
  const deviceId = query.data?.data.device.entity_id;
  const backHref = hrefWithState(
    deviceId === undefined ? NETWORK_PATH : devicePath(deviceId),
    state,
  );
  const notFound =
    entityId === null || (query.isError && isApiError(query.error) && query.error.status === 404);
  const screenState: 'loading' | 'not_found' | 'error' | 'ready' = notFound
    ? 'not_found'
    : query.data !== undefined
      ? 'ready'
      : query.isPending
        ? 'loading'
        : 'error';
  return (
    <section
      className="ndm"
      aria-labelledby="ndm-if-title"
      data-testid="ndm-interface-page"
      data-state={screenState}
      data-entity-id={entityId ?? undefined}
    >
      <Link className="ndm-back" to={backHref} data-testid="ndm-if-back">
        <span className="ndm-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {deviceId === undefined ? t('network:device.back') : t('network:interface.back')}
      </Link>
      {screenState === 'not_found' ? (
        <>
          <h1 id="ndm-if-title" className="visually-hidden">
            {t('network:interface.notFound.title')}
          </h1>
          <EmptyState
            title={t('network:interface.notFound.title')}
            description={t('network:interface.notFound.description')}
            actions={[
              {
                label: t('network:device.back'),
                primary: true,
                onClick: () => {
                  void navigate(hrefWithState(NETWORK_PATH, state));
                },
              },
            ]}
            data-testid="ndm-if-not-found"
          />
        </>
      ) : screenState === 'loading' ? (
        <LoadingState variant="block" slowHint="wait" />
      ) : screenState === 'error' || query.data === undefined ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
        />
      ) : (
        <InterfaceView detail={query.data.data} />
      )}
    </section>
  );
}

function InterfaceView({ detail }: { readonly detail: NetworkInterfaceDetail }) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const { state } = useUrlState(NetworkInterfaceQ);
  const time = useTimeRange();
  const now = useClock(10_000);
  const iface = detail.interface;
  const device = detail.device;
  const range = useMemo(
    () => ({ from: time.queryRange.from, to: time.queryRange.to }),
    [time.queryRange.from, time.queryRange.to],
  );
  const deviceName = String(device.name);
  const ifaceName = String(iface.name);
  const filters = useMemo(
    () => interfaceFilters({ name: deviceName }, { name: ifaceName }),
    [deviceName, ifaceName],
  );
  const specs = useMemo(
    (): NdmChartSpec[] => [
      {
        id: 'bps',
        title: t('network:chart.traffic'),
        metric: 'snmp_if_bits_per_second',
        unit: 'bitsPerSecond',
        groupBy: 'direction',
        time: 'avg',
        space: 'sum',
      },
      {
        id: 'utilization',
        title: t('network:chart.utilization'),
        metric: 'snmp_if_utilization_percent',
        unit: 'percent',
        groupBy: 'direction',
        time: 'avg',
        space: 'max',
      },
      {
        id: 'pps',
        title: t('network:chart.packets'),
        metric: 'snmp_if_packets_per_second',
        unit: 'rate',
        groupBy: 'direction',
        time: 'avg',
        space: 'sum',
      },
      {
        id: 'errors',
        title: t('network:chart.errors'),
        metric: 'snmp_if_error_percent',
        unit: 'percent',
        groupBy: 'direction',
        time: 'max',
        space: 'max',
      },
      {
        id: 'discards',
        title: t('network:chart.discards'),
        metric: 'snmp_if_discard_percent',
        unit: 'percent',
        groupBy: 'direction',
        time: 'max',
        space: 'max',
      },
      {
        id: 'speed',
        title: t('network:chart.speed'),
        metric: 'snmp_if_speed_bits_per_second',
        unit: 'bitsPerSecond',
        time: 'last',
        space: 'max',
      },
    ],
    [t],
  );
  const to = range.to;
  const from = Math.max(range.from, to - EVENTS_MAX_RANGE_MS);
  const deviceEntity = device.entity_id;
  const ifaceEntity = iface.entity_id ?? '';
  const events = useNetworkRead<NetworkEvent[]>(
    deviceEntity,
    'interface-events',
    { from: String(from), to: String(to), iface: ifaceEntity },
    (signal) =>
      listNetworkEvents(
        deviceEntity,
        { from, to },
        { iface: ifaceEntity, limit: NETWORK_EVENTS_MAX },
        signal,
      ),
    { refetchMs: time.live ? NETWORK_REFRESH_MS : false },
  );
  const traffic = ratePair(iface.rates, 'bps');
  const expected = iface.expected_speed ?? iface.max_speed_30d;
  const slow =
    iface.status === 'up' &&
    iface.speed_bps !== null &&
    expected !== null &&
    iface.speed_bps < expected;
  return (
    <>
      <PageHeader
        title={<SafeText value={iface.name} />}
        titleId="ndm-if-title"
        meta={
          <>
            <InterfaceStateBadge status={iface.status} data-testid="ndm-if-state" />
            {iface.critical && <span className="pill">{t('network:interfaces.critical')}</span>}
          </>
        }
        data-testid="ndm-if-header"
      />
      <Card aria-label={t('network:interface.facts')} data-testid="ndm-if-facts">
        <div className="ndm-head">
          <div className="ndm-facts">
            <Fact label={t('network:interface.device')}>
              <Link
                to={hrefWithState(devicePath(device.entity_id), state)}
                data-testid="ndm-if-device"
              >
                <SafeText value={device.name} />
              </Link>{' '}
              <DeviceStateBadge state={device.state} />
            </Fact>
            {iface.if_alias !== null && iface.if_alias !== '' && (
              <Fact label={t('network:interface.alias')}>
                <SafeText value={iface.if_alias} />
              </Fact>
            )}
            {iface.if_descr !== null && (
              <Fact label={t('network:interface.descr')}>
                <SafeText value={iface.if_descr} />
              </Fact>
            )}
            <Fact label={t('network:interface.index')}>
              <span className="ndm-num">{iface.if_index}</span>
            </Fact>
            <Fact label={t('network:interface.type')}>
              <span className="ndm-num">{iface.if_type}</span>
            </Fact>
            <Fact label={t('network:interface.speed')}>
              <span
                className={`ndm-num${slow ? ' ndm-num--warn' : ''}`}
                data-testid="ndm-if-speed-fact"
                data-slow={slow ? 'true' : undefined}
              >
                {formatSpeed(iface.custom_speed_in ?? iface.speed_bps) ?? MISSING_DASH}
                {slow &&
                  ` (${t('network:interfaces.expected', { speed: formatSpeed(expected) ?? '' })})`}
              </span>
            </Fact>
            <Fact label={t('network:interface.traffic')}>
              <span className="ndm-num">
                {t('network:chart.in')} <BitRate value={traffic.in} /> · {t('network:chart.out')}{' '}
                <BitRate value={traffic.out} />
              </span>
            </Fact>
            {iface.mac !== null && (
              <Fact label={t('network:interface.mac')}>
                <span className="ndm-mono">
                  <SafeText value={iface.mac} />
                </span>
              </Fact>
            )}
            <Fact label={t('network:interface.metricGroups')}>
              {iface.metric_groups === 'core'
                ? t('network:interface.groupsCore')
                : t('network:interface.groupsExtended')}
            </Fact>
            <Fact label={t('network:interface.lastSeen')}>
              <Ago iso={iface.last_seen} now={now} />
            </Fact>
          </div>
          <AvailabilityFigures
            availability={detail.availability}
            data-testid="ndm-if-availability"
          />
        </div>
      </Card>
      <Card
        title={t('network:interface.timeline')}
        description={t('network:events.range', {
          from: format.dateTime(from),
          to: format.dateTime(to),
        })}
        data-testid="ndm-if-timeline"
      >
        <ReadState query={events} variant="block" data-testid="ndm-if-timeline">
          {() => (
            <StateTimeline
              events={events.data?.data ?? []}
              range={{ from, to }}
              current={iface.status}
            />
          )}
        </ReadState>
      </Card>
      <NdmCharts
        specs={specs}
        filters={filters}
        range={range}
        {...(time.live ? { refetchMs: NETWORK_REFRESH_MS } : {})}
        syncKey={`ndm-if-${ifaceEntity}`}
        data-testid="ndm-if-charts"
      />
    </>
  );
}

/** The state over the range as coloured spans, the number of changes and the change list. */
export function StateTimeline({
  events,
  range,
  current,
}: {
  readonly events: readonly NetworkEvent[];
  readonly range: { readonly from: number; readonly to: number };
  readonly current: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const spans = stateSpans(events, range, current);
  const total = range.to - range.from;
  const changes = events.filter((event) => event.type === 'if_state');
  const other = events.filter((event) => event.type !== 'if_state');
  return (
    <div className="ndm-panel">
      <div
        className="ndm-timeline"
        role="img"
        aria-label={t('network:interface.timelineLabel', { count: changes.length })}
        data-testid="ndm-if-timeline-bar"
      >
        {spans.map((span) => (
          <span
            key={span.from}
            className={`ndm-timeline__span ndm-timeline__span--${interfaceStateTone(span.state)}`}
            style={{ width: `${String(total <= 0 ? 0 : ((span.to - span.from) / total) * 100)}%` }}
            data-state={span.state}
          />
        ))}
      </div>
      <p className="ndm-muted" data-testid="ndm-if-flaps" data-count={changes.length}>
        {t('network:interface.changes', { count: changes.length })}
      </p>
      {changes.length + other.length > 0 && (
        <ul className="ndm-steps" data-testid="ndm-if-events">
          {[...changes, ...other]
            .sort((a, b) => Date.parse(b.ts) - Date.parse(a.ts))
            .slice(0, 50)
            .map((event, index) => (
              <li key={`${event.ts}-${String(index)}`} data-testid="ndm-if-event">
                <span className="ndm-num">{format.dateTime(Date.parse(event.ts))}</span>
                <EventTypeBadge type={event.type} />
                <EventChange event={event} />
              </li>
            ))}
        </ul>
      )}
    </div>
  );
}
