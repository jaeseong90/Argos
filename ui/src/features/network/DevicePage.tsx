// SPDX-License-Identifier: Apache-2.0
//
// One network device `/network/devices/:entityId` (docs/24 §12.2, ADR-0011 C-307): the header
// answers "is it up, since when, what is it" (state and since, address, vendor and model, type,
// OS version, profile, uptime, last poll, sysDescr) with the availability of the last 24 hours, 7
// and 30 days; a collection problem shows right under it with its reason in words and what to do.
// Tabs: overview (CPU, memory, response time and ping charts on the global range, the busiest
// interfaces, the latest events), interfaces, hardware, neighbours, events, metrics, settings
// (administrators) and collection state. The device and its reads refresh every 15 seconds.
//
// A device the user may not see answers 404 like one that does not exist (PD-5). Every string the
// device reported (sysName, sysDescr, location, contact, serial, aliases) is SafeText only.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import { useEntityLocation, type FacilityLocation } from '../../api/facility';
import {
  getNetworkMonitoring,
  useNetworkDevice,
  useNetworkRead,
  type NetworkDeviceDetail,
  type NetworkMonitoring,
} from '../../api/network';
import { Card } from '../../components/Card';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { NavIcon } from '../../components/NavIcon';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { hrefWithState, useEntityId } from '../../routes/navigation';
import { NetworkDeviceQ, type NetworkDeviceTab } from '../../state/networkUrlState';
import { useCan } from '../../state/permissions';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';

import { ConnectionTab, DeviceContextBand, DeviceEventsTab, PortsTab } from './deviceAreaTabs';
import {
  CollectionTab,
  HardwareTab,
  InterfacesTab,
  MetricsTab,
  OverviewTab,
  SettingsTab,
} from './deviceTabs';
import { addressText, formatSpeed } from './model';
import { DeviceType } from './NetworkListPage';
import { Ago, AvailabilityFigures, DeviceStateBadge, Fact, NetworkTabs, useReason } from './parts';
import { DEVICES_PATH, facilityRackPath, topologyNodePath, TRAPS_PATH } from './paths';

import '../../components/controls.css';
import './network.css';

export function DevicePage() {
  const { t } = useTranslation(['common', 'network']);
  const navigate = useNavigate();
  const entityId = useEntityId();
  const { state } = useUrlState(NetworkDeviceQ);
  const query = useNetworkDevice(entityId);
  const listHref = hrefWithState(DEVICES_PATH, state);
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
      aria-labelledby="ndm-device-title"
      data-testid="ndm-device-page"
      data-state={screenState}
      data-entity-id={entityId ?? undefined}
    >
      <Link className="ndm-back" to={listHref} data-testid="ndm-device-back">
        <span className="ndm-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {t('network:device.back')}
      </Link>
      {screenState === 'not_found' ? (
        <>
          <h1 id="ndm-device-title" className="visually-hidden">
            {t('network:device.notFound.title')}
          </h1>
          <EmptyState
            title={t('network:device.notFound.title')}
            description={t('network:device.notFound.description')}
            actions={[
              {
                label: t('network:device.back'),
                primary: true,
                onClick: () => {
                  void navigate(listHref);
                },
              },
            ]}
            data-testid="ndm-device-not-found"
          />
        </>
      ) : screenState === 'loading' ? (
        <LoadingState variant="block" slowHint="wait" />
      ) : screenState === 'error' || query.data === undefined || entityId === null ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
        />
      ) : (
        <DeviceView detail={query.data.data} entityId={entityId} />
      )}
    </section>
  );
}

function DeviceView({
  detail,
  entityId,
}: {
  readonly detail: NetworkDeviceDetail;
  readonly entityId: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const { state, set } = useUrlState(NetworkDeviceQ);
  const canManage = useCan('network.manage');
  const now = useClock(10_000);
  const monitoring = useNetworkRead<NetworkMonitoring>(entityId, 'monitoring', {}, (signal) =>
    getNetworkMonitoring(entityId, signal),
  );
  const items = monitoring.data?.data.items ?? [];
  const failing = items.filter((item) => item.enabled && item.status === 'critical');
  const warning = items.filter((item) => item.enabled && item.status === 'warning');
  // Settings is the administrators' tab; a viewer who opens a link to it lands on the overview.
  const tab: NetworkDeviceTab = state.tab === 'settings' && !canManage ? 'overview' : state.tab;
  const tabs = useMemo(
    () => [
      { id: 'overview' as const, label: t('network:device.tab.overview') },
      { id: 'interfaces' as const, label: t('network:device.tab.interfaces') },
      { id: 'ports' as const, label: t('network:device.tab.ports') },
      { id: 'hardware' as const, label: t('network:device.tab.hardware') },
      { id: 'connection' as const, label: t('network:device.tab.connection') },
      { id: 'events' as const, label: t('network:device.tab.events') },
      { id: 'metrics' as const, label: t('network:device.tab.metrics') },
      ...(canManage ? [{ id: 'settings' as const, label: t('network:device.tab.settings') }] : []),
      {
        id: 'collection' as const,
        label: t('network:device.tab.collection'),
        count: failing.length,
      },
    ],
    [t, canManage, failing.length],
  );
  return (
    <>
      <DeviceHeader
        detail={detail}
        now={now}
        trapsHref={deviceTrapsHref(hrefWithState(TRAPS_PATH, state), detail.device.entity_id)}
      />
      {(failing.length > 0 || warning.length > 0) && (
        <CollectionNotice
          failing={failing.length > 0}
          items={failing.length > 0 ? failing : warning}
          onOpen={() => {
            set({ tab: 'collection' }, { replace: false });
          }}
        />
      )}
      {!detail.enabled && (
        <Notice tone="muted" data-testid="ndm-device-disabled">
          {t('network:device.disabled')}
        </Notice>
      )}
      <NetworkTabs
        tabs={tabs}
        value={tab}
        onChange={(next) => {
          set({ tab: next }, { replace: false });
        }}
        label={t('network:device.tabs')}
        idPrefix="ndm-device"
      />
      <div
        className="ndm-panel"
        role="tabpanel"
        id="ndm-device-panel"
        aria-labelledby={`ndm-device-tab-${tab}`}
        data-testid={`ndm-device-panel-${tab}`}
      >
        {tab === 'overview' && (
          <>
            <OverviewTab detail={detail} entityId={entityId} />
            <DeviceContextBand entityId={entityId} />
          </>
        )}
        {tab === 'interfaces' && <InterfacesTab detail={detail} entityId={entityId} />}
        {tab === 'ports' && <PortsTab entityId={entityId} />}
        {tab === 'hardware' && <HardwareTab entityId={entityId} />}
        {tab === 'connection' && <ConnectionTab entityId={entityId} />}
        {tab === 'events' && <DeviceEventsTab entityId={entityId} />}
        {tab === 'metrics' && <MetricsTab detail={detail} />}
        {tab === 'settings' && canManage && <SettingsTab detail={detail} />}
        {tab === 'collection' && <CollectionTab query={monitoring} />}
      </div>
    </>
  );
}

/** The traps of one device: the trap list with its `device` filter, the global keys carried. */
export function deviceTrapsHref(base: string, entityId: string): string {
  return `${base}${base.includes('?') ? '&' : '?'}device=${encodeURIComponent(entityId)}`;
}

/**
 * Where the device is mounted (docs/25 §3.4): site / room / rack and its units, a link to the rack
 * with the item selected; one line per place (a device may be listed in more than one rack).
 */
function RackLocation({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const query = useEntityLocation(entityId);
  const places: readonly FacilityLocation[] | null = query.data?.data ?? null;
  if (places === null) {
    return null;
  }
  return (
    <Fact label={t('network:device.rack')}>
      {places.length === 0 ? (
        <span className="ndm-muted" data-testid="ndm-device-rack">
          {t('network:device.notInRack')}
        </span>
      ) : (
        <span className="ndm-rack-places" data-testid="ndm-device-rack">
          {places.map((place) => (
            <span key={place.item_id} className="ndm-rack-place">
              <Link
                to={facilityRackPath(place.rack_id, place.item_id)}
                data-testid="ndm-device-rack-link"
              >
                <SafeText value={place.site} />
                {' / '}
                <SafeText value={place.room} />
                {' / '}
                <SafeText value={place.rack} />
              </Link>{' '}
              <span className="ndm-num">
                {place.u_size > 1
                  ? t('network:device.rackUnits', {
                      start: place.u_start,
                      end: place.u_start + place.u_size - 1,
                    })
                  : t('network:device.rackUnit', { start: place.u_start })}
              </span>
            </span>
          ))}
        </span>
      )}
    </Fact>
  );
}

function DeviceHeader({
  detail,
  now,
  trapsHref,
}: {
  readonly detail: NetworkDeviceDetail;
  readonly now: number;
  readonly trapsHref: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const device = detail.device;
  return (
    <>
      <PageHeader
        title={<SafeText value={device.name} />}
        titleId="ndm-device-title"
        meta={
          <>
            <DeviceStateBadge state={device.state} data-testid="ndm-device-state" />
            {detail.state_since !== null && (
              <span className="ndm-muted" data-testid="ndm-device-since">
                {t('network:device.since')} <Ago iso={detail.state_since} now={now} />
              </span>
            )}
          </>
        }
        actions={
          <>
            <Link
              className="control-button"
              to={topologyNodePath(device.entity_id)}
              data-testid="ndm-device-map-link"
            >
              {t('network:device.viewOnMap')}
            </Link>
            <Link className="control-button" to={trapsHref} data-testid="ndm-device-traps-link">
              {t('network:device.traps')}
            </Link>
          </>
        }
        data-testid="ndm-device-header"
      />
      <Card data-testid="ndm-device-facts" aria-label={t('network:device.facts')}>
        <div className="ndm-head">
          <div className="ndm-facts">
            <Fact label={t('network:device.address')}>
              <span className="ndm-mono" data-testid="ndm-device-address">
                {addressText(device.address, device.port)}
              </span>
            </Fact>
            <Fact label={t('network:device.vendorModel')}>
              {device.vendor === null && device.model === null ? (
                <span className="ndm-muted">{MISSING_DASH}</span>
              ) : (
                <span className="ndm-vendor-model">
                  {device.vendor !== null && <SafeText value={device.vendor} />}
                  {device.model !== null && <SafeText value={device.model} />}
                </span>
              )}
            </Fact>
            <Fact label={t('network:device.type')}>
              <DeviceType type={device.type} />
            </Fact>
            {device.os_version !== null && (
              <Fact label={t('network:device.osVersion')}>
                <SafeText value={device.os_version} />
              </Fact>
            )}
            <Fact label={t('network:device.profile')}>
              {device.profile === null ? (
                <span className="ndm-muted">{MISSING_DASH}</span>
              ) : (
                <span className="ndm-mono" data-testid="ndm-device-profile">
                  {device.profile}
                  {detail.profile_pinned ? ` · ${t('network:device.pinned')}` : ''}
                </span>
              )}
            </Fact>
            <Fact label={t('network:device.uptime')}>
              {device.uptime_seconds === null ? (
                <span className="ndm-muted">{MISSING_DASH}</span>
              ) : (
                <span className="ndm-num" data-testid="ndm-device-uptime">
                  {format.duration(device.uptime_seconds * 1000)}
                </span>
              )}
            </Fact>
            <Fact label={t('network:device.response')}>
              {device.response_ms === null ? (
                <span className="ndm-muted">{MISSING_DASH}</span>
              ) : (
                <span className="ndm-num">{format.duration(device.response_ms)}</span>
              )}
            </Fact>
            <Fact label={t('network:device.lastPoll')}>
              <Ago iso={device.last_poll_at} now={now} data-testid="ndm-device-last-poll" />
            </Fact>
            <Fact label={t('network:device.interfaces')}>
              <span className="ndm-num">
                {t('network:list.interfacesUp', {
                  up: device.interfaces_up,
                  total: device.interfaces_monitored,
                })}
              </span>
            </Fact>
            {device.sys_name !== null && (
              <Fact label={t('network:device.sysName')}>
                <SafeText value={device.sys_name} />
              </Fact>
            )}
            {detail.sys_location !== null && (
              <Fact label={t('network:device.location')}>
                <SafeText value={detail.sys_location} />
              </Fact>
            )}
            <RackLocation entityId={device.entity_id} />
            {detail.sys_contact !== null && (
              <Fact label={t('network:device.contact')}>
                <SafeText value={detail.sys_contact} />
              </Fact>
            )}
            {detail.serial !== null && (
              <Fact label={t('network:device.serial')}>
                <SafeText value={detail.serial} />
              </Fact>
            )}
            {detail.sys_object_id !== null && (
              <Fact label={t('network:device.sysObjectId')}>
                <span className="ndm-mono">{detail.sys_object_id}</span>
              </Fact>
            )}
            <Fact label={t('network:device.source')}>
              {t(`network:device.sourceOf.${detail.source}`)}
            </Fact>
            {detail.counter_bits !== null && (
              <Fact label={t('network:device.counters')}>
                {t('network:device.counterBits', { bits: detail.counter_bits })}
              </Fact>
            )}
            {device.teams.length > 0 && (
              <Fact label={t('network:device.teams')}>
                <span className="ndm-teams">
                  {device.teams.map((name) => (
                    <SafeText key={name} value={name} />
                  ))}
                </span>
              </Fact>
            )}
          </div>
          <AvailabilityFigures
            availability={detail.availability}
            data-testid="ndm-device-availability"
          />
        </div>
        {detail.sys_descr !== null && (
          <p className="ndm-muted ndm-descr" data-testid="ndm-device-descr">
            <SafeText value={detail.sys_descr} />
          </p>
        )}
      </Card>
    </>
  );
}

/** "Collection is failing: <item> <reason>. <hint>" under the header, with a link to the tab. */
function CollectionNotice({
  failing,
  items,
  onOpen,
}: {
  readonly failing: boolean;
  readonly items: NetworkMonitoring['items'];
  readonly onOpen: () => void;
}) {
  const { t } = useTranslation(['common', 'network']);
  const reasonOf = useReason();
  const first = items[0];
  if (first === undefined) {
    return null;
  }
  const reason = reasonOf(first.reason, first.hint);
  return (
    <Notice
      tone={failing ? 'error' : 'warn'}
      title={
        failing ? t('network:device.collectionFailing') : t('network:device.collectionWarning')
      }
      actions={
        <button
          type="button"
          className="control-button"
          onClick={onOpen}
          data-testid="ndm-device-open-collection"
        >
          {t('network:device.openCollection')}
        </button>
      }
      data-testid="ndm-device-collection-notice"
    >
      <span data-reason={first.reason ?? ''}>
        {reason.text ?? t('network:device.noReason')}
        {reason.hint !== null && <> · {reason.hint}</>}
      </span>
      {items.length > 1 && (
        <span className="ndm-muted">
          {' '}
          {t('network:device.moreItems', { count: items.length - 1 })}
        </span>
      )}
    </Notice>
  );
}

/** A link speed in words for headers ("1Gbps"), or the dash. */
export function SpeedText({ bps }: { readonly bps: number | null }) {
  const text = formatSpeed(bps);
  return text === null ? (
    <span className="ndm-muted">{MISSING_DASH}</span>
  ) : (
    <span className="ndm-num">{text}</span>
  );
}
