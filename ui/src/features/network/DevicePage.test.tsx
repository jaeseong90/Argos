// SPDX-License-Identifier: Apache-2.0
//
// T-UI-ndm-10~17: one network device /network/devices/:entityId (docs/24 §12.3, ADR-0011 C-307):
// the header (state, facts, 24h/7d/30d availability, the device's traps), the overview (charts by
// the device's reserved tags, busiest interfaces, latest events), the interfaces (filters in the
// URL and in the request, why an interface is not monitored, slow links, the administrator's
// override), the hardware tree, the neighbours, the events, the metrics, the administrators'
// settings (with the device's teams, T-UI-ndm-38) and the collection state with its reasons and
// hints translated. Collected strings render as text; an unknown or malformed device is not
// found.
// Requirements (test/README.md §5): { type: 'req', description: 'C-307' }, { type: 'req', description: 'SEC-124' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import enNetwork from '../../locales/en/network.json';
import { locationAnswer, RACK_ID, ITEM_ROUTER } from '../facility/testing/wireFixtures';

import {
  adminDevice,
  credentialRow,
  DEV_CORE,
  DEV_EDGE,
  deviceDetail,
  deviceRef,
  deviceRow,
  eventRow,
  hardwarePart,
  IF_ACCESS,
  IF_UPLINK,
  ifaceRow,
  itemHealth,
  monitoringBody,
  rates,
} from './testing/fixtures';

// The overview and metrics tabs draw with uPlot.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
const BASE = `/api/v1/network/devices/${DEV_CORE}`;
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

const CORE = deviceRow(DEV_CORE, 'core-sw-1');

const INTERFACES = [
  ifaceRow(1, 'Gi1/0/1', {
    entity_id: IF_UPLINK,
    if_alias: 'uplink to edge-fw-1',
    critical: true,
    critical_auto: true,
    speed_bps: 100_000_000,
    max_speed_30d: 1_000_000_000,
    rates: rates({ in_utilization_percent: 95, out_utilization_percent: 30 }),
  }),
  ifaceRow(2, 'Gi1/0/2', {
    entity_id: IF_ACCESS,
    status: 'down',
    oper_status: 2,
    rates: rates({ in_error_percent: 2.5 }),
    last_change_ticks: 86_400 * 12 * 100 - 360_000,
  }),
  ifaceRow(3, 'Lo0', { monitored: false, filter_reason: 'software_loopback', rates: null }),
  ifaceRow(4, 'Vlan99', { monitored: false, filter_reason: 'vendor_rule', rates: null }),
];

const EVENTS = [
  eventRow('device_down', '2026-12-08T22:00:00.000Z', { from: 'up', to: 'down' }),
  eventRow('if_state', '2026-12-08T21:00:00.000Z', {
    from: 'up',
    to: 'down',
    interface_entity_id: IF_ACCESS,
  }),
  eventRow('speed_change', '2026-12-08T20:00:00.000Z', { from: '1000000000', to: '100000000' }),
];

function answerDevice(
  detail: Record<string, unknown> = deviceDetail(CORE),
  items: readonly Record<string, unknown>[] = [itemHealth('snmp_reachability', 'ok')],
  monitoring: Record<string, unknown> = {},
): void {
  stub.on(`GET ${BASE}`, () => envelope(detail));
  stub.on(`GET ${BASE}/monitoring`, () => envelope(monitoringBody(DEV_CORE, items, monitoring)));
  stub.on(`GET ${BASE}/interfaces`, () => envelope(INTERFACES));
  stub.on(`GET ${BASE}/events`, () => envelope(EVENTS));
}

async function openDevice(query = '', roles: string[] = ['viewer'], id = DEV_CORE) {
  signedIn(stub, { roles });
  const app = renderApp(`/network/devices/${id}${query}`);
  const page = await screen.findByTestId('ndm-device-page', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return { app, page };
}

function ifRow(ifIndex: number): HTMLElement {
  const found = document.querySelector<HTMLElement>(`tr[data-if-index="${String(ifIndex)}"]`);
  if (found === null) throw new Error(`interface ${String(ifIndex)} not shown`);
  return found;
}

function lastQuery(route: string): URLSearchParams {
  const calls = stub.calls(route);
  const last = calls[calls.length - 1];
  if (last === undefined) throw new Error(`no ${route}`);
  return last.query;
}

describe('T-UI-ndm one network device', () => {
  it('T-UI-ndm-10 header and overview: facts, availability windows, traps link, busiest interfaces, latest events', async () => {
    answerDevice();
    const { page } = await openDevice('?from=now-6h');
    expect(page).toHaveAttribute('data-entity-id', DEV_CORE);
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('core-sw-1');
    expect(screen.getByTestId('ndm-device-state')).toHaveTextContent(enNetwork.state.device.up);
    expect(screen.getByTestId('ndm-device-address')).toHaveTextContent('10.0.0.1');
    expect(screen.getByTestId('ndm-device-profile')).toHaveTextContent('cisco-catalyst');
    const facts = screen.getByTestId('ndm-device-facts');
    for (const text of ['Rack 4, Seoul DC', 'noc@example.invalid', 'FOC2401X0AB', '17.9.4']) {
      expect(facts).toHaveTextContent(text);
    }
    expect(screen.getByTestId('ndm-device-descr')).toHaveTextContent('Cisco IOS XE Software');
    // Availability: 24 hours with the nines it needs, 7 days marked low, 30 days unknown.
    expect(screen.getByTestId('ndm-device-availability-h24')).toHaveTextContent('99.95%');
    expect(screen.getByTestId('ndm-device-availability-d7')).toHaveTextContent('98.0%');
    expect(screen.getByTestId('ndm-device-availability-d7')).toHaveClass(
      'ndm-availability__item--low',
    );
    expect(screen.getByTestId('ndm-device-availability-d30')).toHaveTextContent('—');
    // The device's traps keep the global keys.
    expect(screen.getByTestId('ndm-device-traps-link')).toHaveAttribute(
      'href',
      `/network/traps?from=now-6h&device=${DEV_CORE}`,
    );
    expect(screen.getByTestId('ndm-device-back')).toHaveAttribute(
      'href',
      '/network/devices?from=now-6h',
    );
    // Overview: busiest monitored interfaces (server sort) and the last day's events.
    const busiest = await screen.findAllByTestId('ndm-device-busiest-row', {}, FIND);
    expect(busiest).toHaveLength(INTERFACES.length);
    const busyQuery = stub
      .calls(`GET ${BASE}/interfaces`)
      .map((call) => call.query)
      .find((q) => q.get('sort') === 'utilization');
    expect(busyQuery?.get('monitored')).toBe('true');
    expect(busyQuery?.get('limit')).toBe('5');
    expect(within(busiest[0] ?? page).getByTestId('ndm-if-link')).toHaveAttribute(
      'href',
      `/network/interfaces/${IF_UPLINK}?from=now-6h`,
    );
    const latest = await screen.findAllByTestId('ndm-device-latest-event', {}, FIND);
    expect(latest).toHaveLength(3);
    expect(within(latest[0] ?? page).getByTestId('ndm-event-type')).toHaveTextContent(
      enNetwork.event.device_down,
    );
    // The charts ask for the device's series by its reserved tags.
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/metrics/query').length).toBeGreaterThan(0);
    }, FIND);
    const body = stub.calls('POST /api/v1/metrics/query')[0]?.body as {
      queries: { name: string; filters: Record<string, string[]> }[];
    };
    expect(body.queries.map((q) => q.name)).toEqual([
      'snmp_cpu_utilization_percent',
      'snmp_memory_utilization_percent',
      'snmp_device_response_ms',
      'snmp_device_ping_rtt_ms',
    ]);
    expect(body.queries[0]?.filters).toEqual({
      device: ['core-sw-1'],
      device_namespace: ['default'],
    });
  });

  it('T-UI-ndm-11 interfaces: URL filters in the request, why not monitored, slow link, critical, last change', async () => {
    answerDevice();
    await openDevice('?tab=interfaces&ifstate=down&critical=1&monitored=all&ifsort=errors');
    expect(screen.getByTestId('ndm-device-tab-interfaces')).toHaveAttribute(
      'aria-selected',
      'true',
    );
    await waitFor(() => {
      expect(ifRow(1)).toBeInTheDocument();
    }, FIND);
    const query = stub
      .calls(`GET ${BASE}/interfaces`)
      .map((call) => call.query)
      .find((q) => q.get('sort') === 'errors');
    expect(query?.get('state')).toBe('down');
    expect(query?.get('critical')).toBe('true');
    expect(query?.get('monitored')).toBe('all');
    // Why an interface is not monitored, in words; a code the UI does not know as sent.
    expect(within(ifRow(3)).getByTestId('ndm-if-filter-reason')).toHaveTextContent(
      enNetwork.interfaces.filterReason.software_loopback,
    );
    expect(within(ifRow(4)).getByTestId('ndm-if-filter-reason')).toHaveTextContent('vendor_rule');
    // A link slower than its usual speed, the critical mark, high utilisation and errors.
    const speed = within(ifRow(1)).getByTestId('ndm-if-speed');
    expect(speed).toHaveAttribute('data-slow', 'true');
    expect(speed).toHaveTextContent('100Mbps (expected 1Gbps)');
    expect(within(ifRow(1)).getByTestId('ndm-if-critical-pill')).toBeInTheDocument();
    expect(
      within(ifRow(1)).getByTestId('ndm-if-utilization').querySelector('.ndm-num--critical'),
    ).not.toBeNull();
    expect(ifRow(2)).toHaveAttribute('data-status', 'down');
    expect(within(ifRow(2)).getByTestId('ndm-if-status')).toHaveTextContent(
      enNetwork.state.interface.down,
    );
    expect(ifRow(2).querySelector('td[data-column="errors"] .ndm-num--warn')).not.toBeNull();
    expect(ifRow(2).querySelector('td[data-column="lastChange"]')).toHaveTextContent('1h ago');
    // A viewer gets no override action.
    expect(screen.queryByTestId('ndm-if-edit')).toBeNull();
    // The search filters the loaded rows by name and alias.
    fireEvent.change(screen.getByTestId('ndm-if-search'), { target: { value: 'edge-fw' } });
    await waitFor(() => {
      expect(document.querySelectorAll('tr[data-if-index]')).toHaveLength(1);
    });
  });

  it('T-UI-ndm-11 an administrator overrides an interface: the expected speed and the metric groups', async () => {
    answerDevice();
    stub.on(`PUT /api/v1/admin/network/interfaces/${IF_ACCESS}`, () => envelope(INTERFACES[1]));
    await openDevice('?tab=interfaces', ['admin']);
    await waitFor(() => {
      expect(ifRow(2)).toBeInTheDocument();
    }, FIND);
    fireEvent.click(within(ifRow(2)).getByTestId('ndm-if-edit'));
    const dialog = await screen.findByTestId('ndm-if-override', {}, FIND);
    expect(dialog).toHaveTextContent('Gi1/0/2');
    fireEvent.change(within(dialog).getByTestId('ndm-if-override-speed'), {
      target: { value: '12.x' },
    });
    expect(within(dialog).getByTestId('ndm-if-override-save')).toBeDisabled();
    fireEvent.change(within(dialog).getByTestId('ndm-if-override-speed'), {
      target: { value: '1000' },
    });
    fireEvent.click(within(dialog).getByTestId('ndm-if-override-extended'));
    fireEvent.click(within(dialog).getByTestId('ndm-if-override-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/network/interfaces/${IF_ACCESS}`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`PUT /api/v1/admin/network/interfaces/${IF_ACCESS}`)[0]?.body).toEqual({
      expected_speed: 1_000_000_000,
      metric_groups: 'core',
    });
    await waitFor(() => {
      expect(screen.queryByTestId('ndm-if-override')).toBeNull();
    }, FIND);
  });

  it('T-UI-ndm-12 hardware: the parts as a tree with their classes and facts; none: the hint', async () => {
    answerDevice();
    stub.on(`GET ${BASE}/hardware`, () =>
      envelope([
        hardwarePart(1, 0, 'chassis', 'C9300-48P', { serial: 'FOC2401X0AB', model: 'C9300-48P' }),
        hardwarePart(2, 1, 'powerSupply', 'PSU 1', { fru: true }),
        hardwarePart(3, 1, 'mystery', null, { descr: 'Unnamed module' }),
      ]),
    );
    await openDevice('?tab=hardware');
    const rows = await screen.findAllByTestId('ndm-hardware-row', {}, FIND);
    expect(rows.map((r) => r.getAttribute('data-depth'))).toEqual(['0', '1', '1']);
    expect(rows[0]).toHaveTextContent(enNetwork.hardware.class.chassis);
    expect(rows[0]).toHaveTextContent('FOC2401X0AB');
    expect(rows[1]).toHaveTextContent(enNetwork.hardware.fru);
    expect(rows[2]).toHaveTextContent(enNetwork.hardware.class.other);
    expect(rows[2]).toHaveTextContent('Unnamed module');
  });

  it('T-UI-ndm-12 hardware the device does not report: the empty hint', async () => {
    answerDevice();
    stub.on(`GET ${BASE}/hardware`, () => envelope([]));
    await openDevice('?tab=hardware');
    expect(await screen.findByTestId('ndm-hardware-empty', {}, FIND)).toHaveTextContent(
      enNetwork.hardware.none,
    );
  });

  it('T-UI-ndm-13 neighbours: a known device is a link, an unknown system says so', async () => {
    answerDevice();
    stub.on(`GET ${BASE}/neighbors`, () =>
      envelope([
        {
          protocol: 'lldp',
          local_if_index: 1,
          local_interface: 'Gi1/0/1',
          remote_chassis_id: '00:aa:bb:cc:dd:ee',
          remote_port_id: 'port1',
          remote_port_desc: 'wan',
          remote_sys_name: 'edge-fw-1',
          remote_mgmt_address: '10.0.0.2',
          matched_device: deviceRef(DEV_EDGE, 'edge-fw-1', 'down', '10.0.0.2'),
          last_seen: '2026-12-09T00:00:00.000Z',
        },
        {
          protocol: 'cdp',
          local_if_index: 7,
          local_interface: null,
          remote_chassis_id: 'SEP001122334455',
          remote_port_id: 'Port 1',
          remote_port_desc: null,
          remote_sys_name: null,
          remote_mgmt_address: null,
          matched_device: null,
          last_seen: null,
        },
      ]),
    );
    await openDevice('?tab=neighbors');
    const link = await screen.findByTestId('ndm-neighbor-device', {}, FIND);
    expect(link).toHaveAttribute('href', `/network/devices/${DEV_EDGE}`);
    const table = screen.getByTestId('ndm-neighbors');
    expect(table).toHaveTextContent('LLDP');
    expect(table).toHaveTextContent('CDP');
    expect(table).toHaveTextContent('#7');
    expect(table).toHaveTextContent(enNetwork.neighbors.unknownSystem);
  });

  it('T-UI-ndm-14 events: types in words, interface changes in words, one type from the URL, the interface link', async () => {
    answerDevice();
    const { app } = await openDevice('?tab=events&evsource=state');
    const table = await screen.findByTestId('ndm-events', {}, FIND);
    await waitFor(() => {
      expect(table.querySelectorAll('tr[data-type]')).toHaveLength(3);
    }, FIND);
    const ifState = table.querySelector<HTMLElement>('tr[data-type="if_state"]');
    expect(ifState).toHaveTextContent(
      `${enNetwork.state.interface.up} → ${enNetwork.state.interface.down}`,
    );
    expect(within(ifState ?? table).getByTestId('ndm-event-interface')).toHaveAttribute(
      'href',
      `/network/interfaces/${IF_ACCESS}`,
    );
    expect(table.querySelector('tr[data-type="speed_change"]')).toHaveTextContent(
      '1Gbps → 100Mbps',
    );
    const eventsQuery = lastQuery(`GET ${BASE}/events`);
    expect(eventsQuery.get('limit')).toBe('500');
    app.unmount();
    resetShellState();
    stub = installApiStub();
    stub.on('GET /api/v1/teams', () => envelope([]));
    answerDevice();
    await openDevice('?tab=events&evsource=state&event=if_state');
    const filtered = await screen.findByTestId('ndm-events', {}, FIND);
    await waitFor(() => {
      expect(filtered.querySelectorAll('tr[data-type]')).toHaveLength(1);
    }, FIND);
    expect(filtered.querySelector('tr[data-type="if_state"]')).not.toBeNull();
  });

  it('T-UI-ndm-15 metrics: the device response time first, any snmp_ metric by name', async () => {
    answerDevice();
    stub.on('GET /api/v1/metrics/names', () =>
      envelope([
        {
          name: 'snmp_if_bits_per_second',
          kind: 'gauge',
          unit: 'bits_per_second',
          entity_kind: 'network_interface',
          series_count: 12,
          dropped_points_24h: 0,
        },
        {
          name: 'snmp_device_response_ms',
          kind: 'gauge',
          unit: 'milliseconds',
          entity_kind: 'network_device',
          series_count: 1,
          dropped_points_24h: 0,
        },
      ]),
    );
    await openDevice('?tab=metrics');
    await screen.findByTestId('ndm-metrics-pick', {}, FIND);
    expect(lastQuery('GET /api/v1/metrics/names').get('prefix')).toBe('snmp_');
    await waitFor(() => {
      const bodies = stub
        .calls('POST /api/v1/metrics/query')
        .map((call) => call.body as { queries: { name: string; filters: unknown }[] });
      expect(bodies.some((b) => b.queries[0]?.name === 'snmp_device_response_ms')).toBe(true);
    }, FIND);
  });

  it('T-UI-ndm-15 metrics without any snmp_ series: says so', async () => {
    answerDevice();
    stub.on('GET /api/v1/metrics/names', () => envelope([]));
    await openDevice('?tab=metrics');
    expect(await screen.findByTestId('ndm-metrics-none', {}, FIND)).toHaveTextContent(
      enNetwork.metrics.none,
    );
  });

  it('T-UI-ndm-16 settings are the administrators’ tab: a viewer opening it lands on the overview', async () => {
    answerDevice();
    await openDevice('?tab=settings');
    expect(screen.queryByTestId('ndm-device-tab-settings')).toBeNull();
    expect(screen.getByTestId('ndm-device-tab-overview')).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByTestId('ndm-device-panel-overview')).toBeInTheDocument();
  });

  it('T-UI-ndm-16 an administrator sees the settings with the credential by name and the edit link', async () => {
    answerDevice();
    stub.on(`GET /api/v1/admin/network/devices/d-${DEV_CORE}`, () =>
      envelope(
        adminDevice(`d-${DEV_CORE}`, DEV_CORE, 'core-sw-1', {
          credential_id: 'c-1',
          tags: { site: 'seoul' },
        }),
      ),
    );
    stub.on('GET /api/v1/admin/network/credentials', () =>
      envelope([credentialRow('c-1', 'core-readonly')]),
    );
    stub.on(`GET /api/v1/admin/network/devices/d-${DEV_CORE}/dependencies`, () =>
      envelope({ parents: [deviceRef(DEV_EDGE, 'edge-fw-1')] }),
    );
    await openDevice('?tab=settings', ['admin']);
    expect(screen.getByTestId('ndm-device-tab-settings')).toHaveAttribute('aria-selected', 'true');
    expect(await screen.findByTestId('ndm-settings-credential', {}, FIND)).toHaveTextContent(
      'core-readonly',
    );
    expect(screen.getByTestId('ndm-settings-tags')).toHaveTextContent('seoul');
    await waitFor(() => {
      expect(screen.getByTestId('ndm-settings-parents')).toHaveTextContent('edge-fw-1');
    }, FIND);
    expect(screen.getByTestId('ndm-settings-edit')).toHaveAttribute(
      'href',
      `/admin/network?tab=devices&edit=d-${DEV_CORE}`,
    );
  });

  it('T-UI-ndm-38 settings: the device’s teams by name, changed with the team list and saved as the address with the complete list', async () => {
    answerDevice();
    const teamA = 'a0000000-0000-4000-8000-00000000000a';
    const teamB = 'b0000000-0000-4000-8000-00000000000b';
    let teams = [{ id: teamA, name: 'Network ops' }];
    stub.on(`GET /api/v1/admin/network/devices/d-${DEV_CORE}`, () =>
      envelope(adminDevice(`d-${DEV_CORE}`, DEV_CORE, 'core-sw-1', { teams })),
    );
    stub.on(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`, (request) => {
      const ids = (request.body as { teams: string[] }).teams;
      teams = ids.map((id) => ({ id, name: id === teamA ? 'Network ops' : XSS }));
      return envelope(adminDevice(`d-${DEV_CORE}`, DEV_CORE, 'core-sw-1', { teams }));
    });
    stub.on('GET /api/v1/admin/network/credentials', () => envelope([]));
    stub.on(`GET /api/v1/admin/network/devices/d-${DEV_CORE}/dependencies`, () =>
      envelope({ parents: [] }),
    );
    stub.on('GET /api/v1/admin/teams', () =>
      envelope([
        {
          id: teamA,
          name: 'Network ops',
          description: null,
          member_count: 2,
          service_count: 0,
          created_at: '2026-11-01T00:00:00.000Z',
          updated_at: '2026-11-01T00:00:00.000Z',
        },
        {
          id: teamB,
          name: XSS,
          description: null,
          member_count: 1,
          service_count: 0,
          created_at: '2026-11-01T00:00:00.000Z',
          updated_at: '2026-11-01T00:00:00.000Z',
        },
      ]),
    );
    await openDevice('?tab=settings', ['admin']);
    const card = await screen.findByTestId('ndm-settings-teams', {}, FIND);
    expect(
      await within(card).findByTestId('ndm-settings-teams-current', {}, FIND),
    ).toHaveTextContent('Network ops');
    const save = within(card).getByTestId('ndm-settings-teams-save');
    expect(save).toBeDisabled();
    const checkA = await within(card).findByTestId(`ndm-device-team-${teamA}`, {}, FIND);
    const checkB = within(card).getByTestId(`ndm-device-team-${teamB}`);
    expect(checkA).toBeChecked();
    expect(checkB).not.toBeChecked();
    fireEvent.click(checkB);
    expect(save).toBeEnabled();
    fireEvent.click(checkB);
    expect(save).toBeDisabled();
    fireEvent.click(checkA);
    fireEvent.click(checkB);
    fireEvent.click(save);
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`)[0]?.body).toEqual({
      address: '10.0.0.1',
      teams: [teamB],
    });
    expect(await within(card).findByTestId('ndm-settings-teams-saved', {}, FIND)).toHaveTextContent(
      enNetwork.settings.teamsSaved,
    );
    await waitFor(() => {
      expect(within(card).getByTestId('ndm-settings-teams-current')).toHaveTextContent(XSS);
    }, FIND);
    expect(findInjectedMarkup(card)).toEqual([]);
    expect(xssFired()).toBe(false);

    // Clearing every team sends an empty list and shows "No team".
    fireEvent.click(within(card).getByTestId(`ndm-device-team-${teamB}`));
    fireEvent.click(within(card).getByTestId('ndm-settings-teams-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`)).toHaveLength(2);
    }, FIND);
    expect(stub.calls(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`)[1]?.body).toEqual({
      address: '10.0.0.1',
      teams: [],
    });
    expect(await within(card).findByTestId('ndm-settings-teams-none', {}, FIND)).toHaveTextContent(
      enNetwork.settings.noTeams,
    );
  });

  it('T-UI-ndm-38 a refused team change is shown and nothing else changes', async () => {
    answerDevice();
    const teamA = 'a0000000-0000-4000-8000-00000000000a';
    stub.on(`GET /api/v1/admin/network/devices/d-${DEV_CORE}`, () =>
      envelope(adminDevice(`d-${DEV_CORE}`, DEV_CORE, 'core-sw-1')),
    );
    stub.on(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`, () =>
      errorBody(400, 'invalid_request', { details: [{ field: 'teams', reason: 'not_found' }] }),
    );
    stub.on('GET /api/v1/admin/network/credentials', () => envelope([]));
    stub.on(`GET /api/v1/admin/network/devices/d-${DEV_CORE}/dependencies`, () =>
      envelope({ parents: [] }),
    );
    stub.on('GET /api/v1/admin/teams', () =>
      envelope([
        {
          id: teamA,
          name: 'Network ops',
          description: null,
          member_count: 2,
          service_count: 0,
          created_at: '2026-11-01T00:00:00.000Z',
          updated_at: '2026-11-01T00:00:00.000Z',
        },
      ]),
    );
    await openDevice('?tab=settings', ['admin']);
    const card = await screen.findByTestId('ndm-settings-teams', {}, FIND);
    expect(within(card).getByTestId('ndm-settings-teams-none')).toBeInTheDocument();
    fireEvent.click(await within(card).findByTestId(`ndm-device-team-${teamA}`, {}, FIND));
    fireEvent.click(within(card).getByTestId('ndm-settings-teams-save'));
    expect(
      await within(card).findByTestId('ndm-settings-teams-error', {}, FIND),
    ).toBeInTheDocument();
    expect(within(card).getByTestId('ndm-settings-teams-none')).toBeInTheDocument();
    expect(within(card).getByTestId(`ndm-device-team-${teamA}`)).toBeChecked();
  });

  it('T-UI-ndm-17 collection: the failing item under the header with its reason and hint in words, the tab', async () => {
    answerDevice(deviceDetail(CORE), [
      itemHealth('snmp_reachability', 'ok'),
      itemHealth('snmp_interfaces', 'critical', {
        reason: 'usm_wrong_digest',
        hint: 'server hint not shown for a known code',
        budget_exceeded_in_a_row: 3,
      }),
      itemHealth('snmp_topology', 'warning', {
        reason: 'vendor_quirk',
        hint: 'The device answers LLDP slowly.',
      }),
      itemHealth('ping', 'unknown', { enabled: false }),
    ]);
    const { app } = await openDevice();
    const notice = await screen.findByTestId('ndm-device-collection-notice', {}, FIND);
    expect(notice).toHaveTextContent(enNetwork.device.collectionFailing);
    expect(notice).toHaveTextContent(enNetwork.reason.usm_wrong_digest.text);
    expect(notice).toHaveTextContent(enNetwork.reason.usm_wrong_digest.hint);
    expect(notice).not.toHaveTextContent('server hint not shown');
    expect(screen.getByTestId('ndm-device-tab-collection')).toHaveTextContent('1');
    fireEvent.click(screen.getByTestId('ndm-device-open-collection'));
    await waitFor(() => {
      expect(app.url()).toContain('tab=collection');
    });
    const card = await screen.findByTestId('ndm-collection', {}, FIND);
    expect(screen.getByTestId('ndm-collection-overall')).toHaveAttribute('data-state', 'ok');
    const failing = card.querySelector<HTMLElement>('tr[data-item="snmp_interfaces"]');
    expect(failing).toHaveAttribute('data-status', 'critical');
    expect(within(failing ?? card).getByTestId('ndm-collection-reason')).toHaveTextContent(
      enNetwork.reason.usm_wrong_digest.text,
    );
    expect(failing).toHaveTextContent('3 times in a row');
    expect(failing).toHaveTextContent(enNetwork.item.snmp_interfaces);
    // A code the UI does not know: the code and the server's hint.
    const other = card.querySelector<HTMLElement>('tr[data-item="snmp_topology"]');
    expect(within(other ?? card).getByTestId('ndm-collection-reason')).toHaveTextContent(
      'vendor_quirkThe device answers LLDP slowly.',
    );
    expect(card.querySelector('tr[data-item="ping"]')).toHaveTextContent(enNetwork.collection.off);
    expect(screen.queryByTestId('ndm-collection-runner-off')).toBeNull();
  });

  it('T-UI-ndm-17 collection with the runner off says so; a disabled device says it is not polled', async () => {
    answerDevice(
      deviceDetail(CORE, { enabled: false }),
      [itemHealth('snmp_reachability', 'unknown')],
      { runner_enabled: false, overall: 'unknown' },
    );
    await openDevice('?tab=collection');
    expect(await screen.findByTestId('ndm-collection-runner-off', {}, FIND)).toHaveTextContent(
      enNetwork.collection.runnerOff,
    );
    expect(screen.getByTestId('ndm-device-disabled')).toHaveTextContent(enNetwork.device.disabled);
  });

  it('T-UI-ndm-10 T-SEC-120a (component) collected strings of the device render as text; unknown and malformed ids are not found', async () => {
    const payload = XSS_PAYLOADS[1] ?? '"><svg/onload=window.__xss=1>';
    answerDevice(
      deviceDetail(
        deviceRow(DEV_CORE, payload, {
          vendor: payload,
          model: payload,
          sys_name: payload,
          os_version: payload,
          teams: [payload],
        }),
        { sys_descr: payload, sys_location: payload, sys_contact: payload, serial: payload },
      ),
    );
    const { page, app } = await openDevice();
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(payload);
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
    for (const element of document.querySelectorAll('[title]')) {
      expect(element.getAttribute('title')).not.toContain(payload);
    }
    app.unmount();
    resetShellState();
    stub = installApiStub();
    stub.on('GET /api/v1/teams', () => envelope([]));
    stub.on('GET /api/v1/network/devices/999', () => errorBody(404, 'not_found'));
    signedIn(stub);
    renderApp('/network/devices/999');
    const missing = await screen.findByTestId('ndm-device-page', {}, FIND);
    await waitFor(() => {
      expect(missing).toHaveAttribute('data-state', 'not_found');
    }, FIND);
    expect(screen.getByTestId('ndm-device-not-found')).toHaveTextContent(
      enNetwork.device.notFound.title,
    );
  });

  it('T-UI-428 the header links to the device on the topology map and says where it is mounted', async () => {
    answerDevice();
    stub.on('GET /api/v1/facility/locate', () => envelope(locationAnswer()));
    const { page } = await openDevice();
    expect(within(page).getByTestId('ndm-device-map-link')).toHaveAttribute(
      'href',
      `/network/topology?node=${DEV_CORE}`,
    );
    const rack = await within(page).findByTestId('ndm-device-rack', {}, FIND);
    expect(rack).toHaveTextContent('Seoul / Room A / A-01');
    expect(rack).toHaveTextContent('U40–U41');
    expect(within(rack).getByTestId('ndm-device-rack-link')).toHaveAttribute(
      'href',
      `/network/facility/racks/${RACK_ID}?item=${ITEM_ROUTER}`,
    );
    expect(stub.calls('GET /api/v1/facility/locate')[0]?.query.get('entity')).toBe(DEV_CORE);
  });

  it('T-UI-428 a device in no rack says so; a refused location read shows nothing', async () => {
    answerDevice();
    stub.on('GET /api/v1/facility/locate', () => envelope([]));
    const first = await openDevice();
    expect(await within(first.page).findByTestId('ndm-device-rack', {}, FIND)).toHaveTextContent(
      'Not placed in a rack',
    );
    first.app.unmount();
    stub.on('GET /api/v1/facility/locate', () => errorBody(500, 'internal'));
    const second = await openDevice();
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/facility/locate').length).toBeGreaterThan(1);
    });
    expect(within(second.page).queryByTestId('ndm-device-rack')).toBeNull();
  });
});
