// SPDX-License-Identifier: Apache-2.0
//
// T-UI-523~534 (docs/26 §3, ADR-0011 C-327): the network area screens against the API answers
// they read. The overview's tiles are the API's numbers and lead to the filtered lists; the device
// list groups its rows with counts per state and keeps saved views in the preferences; the
// interfaces of every device send their quick filters; the events screen merges the stream with
// its counts and opens a trap beside the list; the performance screen asks one ranking per metric
// and shows the capacity forecast; the device page shows its context band, the connection tab
// (impact, manual links), the merged events and the ports; the earlier addresses go on to the new
// screens; an all-applications report has a network section. Collected strings render as text.
// Requirements (test/README.md §5): { type: 'req', description: 'C-327' }, { type: 'req', description: 'SEC-131' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import enNetwork from '../../locales/en/network.json';
import enShell from '../../locales/en/shell.json';
import { useAuthStore } from '../../state/authStore';
import { bodyOf, REPORT_ID, reportBody, reportsApp } from '../reports/testing/renderReports';

import {
  DEV_CORE,
  DEV_EDGE,
  DEV_UPS,
  deviceDetail,
  deviceRef,
  deviceRow,
  IF_ACCESS,
  IF_UPLINK,
  ifaceRow,
  itemHealth,
  monitoringBody,
  summaryBody,
  trapRow,
} from './testing/fixtures';

// The device overview draws with uPlot.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const TRAP_ID = '0f5c3c2e-6a1b-4d7e-9f00-0000000000a1';
const NOW_ISO = new Date(Date.now() - 5 * 60_000).toISOString();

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

function lastQuery(route: string): URLSearchParams {
  const calls = stub.calls(route);
  const last = calls[calls.length - 1];
  if (last === undefined) throw new Error(`no ${route}`);
  return last.query;
}

async function ready(testId: string): Promise<HTMLElement> {
  const page = await screen.findByTestId(testId, {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return page;
}

const LOCATION = {
  site_id: '11',
  site: 'Seoul DC',
  room_id: '21',
  room: 'Room A',
  rack_id: '31',
  rack: 'A-01',
  u_start: 40,
  u_size: 1,
};

function overviewBody(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    as_of: NOW_ISO,
    last_check: NOW_ISO,
    tiles: {
      devices: 3,
      down: 1,
      unresponsive: 0,
      warning: 2,
      critical_links_down: 1,
      traps_1h: 14,
      open_alerts: 1,
      collection_errors: 0,
    },
    problem_devices: [
      {
        device: deviceRef(DEV_EDGE, XSS, 'down', '10.0.0.2'),
        since: NOW_ISO,
        location: LOCATION,
        open_alerts: 1,
      },
    ],
    critical_links_down: [
      {
        device: deviceRef(DEV_CORE, 'core-sw-1'),
        interface_entity_id: IF_UPLINK,
        name: 'Gi1/0/1',
        if_alias: 'uplink to edge-fw-1',
        since: NOW_ISO,
      },
    ],
    open_alerts: [],
    hot_interfaces: [],
    hot_devices: [],
    recent_events: [],
    map_devices: [],
    map_devices_total: 0,
    ...overrides,
  };
}

function fleetEvent(
  key: string,
  kind: 'state' | 'trap' | 'alert',
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    key,
    ts: NOW_ISO,
    kind,
    severity: 'warning',
    type: kind === 'state' ? 'if_state' : kind === 'trap' ? 'trap' : 'alert',
    device: deviceRef(DEV_CORE, 'core-sw-1'),
    interface_entity_id: null,
    interface: null,
    from: null,
    to: null,
    detail: null,
    trap_id: null,
    trap_name: null,
    trap_oid: null,
    repeat_count: null,
    source: null,
    alert_event_id: null,
    rule_name: null,
    ...overrides,
  };
}

function statsBody(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  const start = Date.now() - 60 * 60_000;
  return {
    step_seconds: 300,
    buckets: [
      { ts: new Date(start).toISOString(), state: 1, trap: 0, alert: 0, critical: 1 },
      { ts: new Date(start + 300_000).toISOString(), state: 0, trap: 1, alert: 0, critical: 0 },
    ],
    devices: [{ device: deviceRef(DEV_CORE, 'core-sw-1'), state: 1, trap: 1, alert: 0, total: 2 }],
    state: 1,
    trap: 1,
    alert: 0,
    traps_enabled: true,
    ...overrides,
  };
}

function fleetIface(
  entityId: string,
  name: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    entity_id: entityId,
    device: deviceRef(DEV_CORE, 'core-sw-1'),
    if_index: 1,
    name,
    if_alias: null,
    status: 'up',
    critical: false,
    rank: 5,
    speed_bps: 1_000_000_000,
    expected_speed: null,
    speed_degraded: false,
    in_bps: 1_000_000,
    out_bps: 2_000_000,
    in_utilization: 0.1,
    out_utilization: 0.2,
    error_percent: 0,
    discard_percent: 0,
    changes_24h: 0,
    last_change: NOW_ISO,
    ...overrides,
  };
}

// ---------------------------------------------------------------------------------------------
// Overview
// ---------------------------------------------------------------------------------------------

describe('T-UI-523 network overview', () => {
  it('T-UI-523 tiles are the API numbers and lead to the filtered lists; problem devices with where they are, as text', async () => {
    stub.on('GET /api/v1/network/overview', () => envelope(overviewBody()));
    signedIn(stub, { roles: ['viewer'] });
    renderApp('/network');
    const page = await ready('netarea-overview');
    const tile = (id: string) => screen.getByTestId(`netarea-tile-${id}`);
    expect(tile('devices')).toHaveAttribute('data-value', '3');
    expect(tile('down')).toHaveAttribute('data-value', '1');
    expect(tile('down')).toHaveAttribute('href', '/network/devices?state=down');
    expect(tile('warning')).toHaveAttribute('data-value', '2');
    expect(tile('critical-links')).toHaveAttribute(
      'href',
      '/network/interfaces?filter=down,critical',
    );
    expect(tile('traps')).toHaveAttribute('data-value', '14');
    expect(tile('traps').getAttribute('href')).toContain('/network/events?view=traps');
    expect(tile('alerts').getAttribute('href')).toContain('/network/events?source=alert');
    // Something is wrong: no "all good" notice.
    expect(screen.queryByTestId('netarea-ok')).toBeNull();
    const devices = screen.getByTestId('netarea-ov-devices');
    expect(devices).toHaveTextContent(XSS);
    expect(devices).toHaveTextContent('Seoul DC');
    expect(devices).toHaveTextContent('A-01');
    expect(screen.getByTestId('netarea-ov-links')).toHaveTextContent('Gi1/0/1');
    // The request: no team filter without one chosen.
    expect(lastQuery('GET /api/v1/network/overview').getAll('team')).toEqual([]);
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-523 nothing wrong: the page says so with the last check; traps off is a dash with a note', async () => {
    stub.on('GET /api/v1/network/overview', () =>
      envelope(
        overviewBody({
          tiles: {
            devices: 3,
            down: 0,
            unresponsive: 0,
            warning: 0,
            critical_links_down: 0,
            traps_1h: null,
            open_alerts: 0,
            collection_errors: 0,
          },
          problem_devices: [],
          critical_links_down: [],
        }),
      ),
    );
    signedIn(stub, { roles: ['viewer'] });
    renderApp('/network');
    await ready('netarea-overview');
    expect(screen.getByTestId('netarea-ok')).toHaveTextContent(enNetwork.area.overview.ok);
    expect(screen.getByTestId('netarea-last-check')).toBeInTheDocument();
    expect(screen.getByTestId('netarea-tile-traps')).toHaveAttribute('data-value', 'null');
    expect(screen.getByTestId('netarea-tile-traps')).toHaveTextContent(enNetwork.summary.trapsOff);
    expect(screen.queryByTestId('netarea-ov-devices')).toBeNull();
  });
});

// ---------------------------------------------------------------------------------------------
// Devices: groups and saved views
// ---------------------------------------------------------------------------------------------

describe('T-UI-524 network devices: groups and saved views', () => {
  const ROWS = [
    deviceRow(DEV_EDGE, 'edge-fw-1', { state: 'down', type: 'firewall', location: LOCATION }),
    deviceRow(DEV_CORE, 'core-sw-1', { location: LOCATION }),
    deviceRow(DEV_UPS, 'ups-1', { type: 'ups', location: null }),
  ];

  function answer(views: readonly Record<string, unknown>[] = []): void {
    stub.on('GET /api/v1/network/summary', () => envelope(summaryBody()));
    stub.on('GET /api/v1/network/devices', () => envelope(ROWS));
    let stored = {
      alert_sound: {
        enabled: false,
        min_severity: 'critical',
        repeat_s: 60,
        volume: 70,
        resolved_chime: false,
      },
      desktop_notify: { enabled: false, min_severity: 'critical' },
      alert_scope: 'all_visible',
      network_device_views: views,
      updated_at: null as string | null,
    };
    stub.on('GET /api/v1/auth/me/preferences', () => envelope(stored));
    stub.on('PUT /api/v1/auth/me/preferences', (request) => {
      const body = request.body as { network_device_views: Record<string, unknown>[] };
      stored = { ...stored, network_device_views: body.network_device_views, updated_at: NOW_ISO };
      return envelope(stored);
    });
  }

  it('T-UI-524 grouped by site: one table per site with its counts per state in words; devices without a site last', async () => {
    answer();
    signedIn(stub, { roles: ['viewer'] });
    renderApp('/network/devices?group=site');
    await ready('ndm-list-page');
    const sections = await screen.findAllByTestId('netarea-group-section', {}, FIND);
    expect(sections).toHaveLength(2);
    expect(sections[0]).toHaveTextContent('Seoul DC');
    expect(sections[0]).toHaveAttribute('data-total', '2');
    const counts = within(sections[0] ?? document.body).getByTestId('netarea-group-counts');
    expect(counts).toHaveTextContent(`${enNetwork.state.device.down} 1`);
    expect(counts).toHaveTextContent(`${enNetwork.state.device.up} 1`);
    expect(sections[1]).toHaveTextContent(enNetwork.area.devices.ungrouped);
    expect(sections[1]).toHaveAttribute('data-total', '1');
  });

  it('T-UI-524 saves the current query under a name (the whole list is written) and opens a saved view', async () => {
    answer([{ name: 'Down', query: 'state=down' }]);
    signedIn(stub, { roles: ['viewer'] });
    const app = renderApp('/network/devices?type=switch');
    await ready('ndm-list-page');
    const views = await screen.findByTestId('netarea-views', {}, FIND);
    fireEvent.change(within(views).getByTestId('netarea-views-name'), {
      target: { value: 'Switches' },
    });
    fireEvent.click(within(views).getByTestId('netarea-views-save'));
    await waitFor(() => {
      expect(stub.calls('PUT /api/v1/auth/me/preferences')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('PUT /api/v1/auth/me/preferences')[0]?.body).toEqual({
      network_device_views: [
        { name: 'Down', query: 'state=down' },
        { name: 'Switches', query: 'type=switch' },
      ],
    });
    // Saving does not write the sound settings.
    expect(Object.keys(stub.calls('PUT /api/v1/auth/me/preferences')[0]?.body as object)).toEqual([
      'network_device_views',
    ]);
    // Opening a saved view goes to the device list with its query.
    const user = userEvent.setup();
    await user.click(within(screen.getByTestId('netarea-views-open')).getByRole('combobox'));
    const option = await waitFor(() => {
      const found = [...document.querySelectorAll<HTMLElement>('.ant-select-item-option')].find(
        (node) => node.textContent === 'Down',
      );
      if (found === undefined) throw new Error('saved view Down not listed');
      return found;
    }, FIND);
    await user.click(option);
    await waitFor(() => {
      const url = new URL(app.url(), 'http://argos.test');
      expect(url.pathname).toBe('/network/devices');
      expect(url.searchParams.get('state')).toBe('down');
      expect(url.searchParams.get('type')).toBeNull();
    }, FIND);
  });
});

// ---------------------------------------------------------------------------------------------
// Interfaces of every device
// ---------------------------------------------------------------------------------------------

describe('T-UI-525 network interfaces', () => {
  it('T-UI-525 rows of every device with their device; the quick filters and the search go into the request', async () => {
    stub.on('GET /api/v1/network/interfaces', () =>
      envelope([
        fleetIface(IF_UPLINK, 'Gi1/0/1', { status: 'down', critical: true, rank: 0 }),
        fleetIface(IF_ACCESS, XSS, {
          device: deviceRef(DEV_EDGE, 'edge-fw-1'),
          speed_degraded: true,
          expected_speed: 1_000_000_000,
          speed_bps: 100_000_000,
        }),
      ]),
    );
    signedIn(stub, { roles: ['viewer'] });
    const app = renderApp('/network/interfaces?filter=down,critical');
    const page = await ready('netarea-interfaces');
    expect(lastQuery('GET /api/v1/network/interfaces').getAll('filter').join(',')).toContain(
      'down',
    );
    expect(lastQuery('GET /api/v1/network/interfaces').getAll('filter').join(',')).toContain(
      'critical',
    );
    const links = await screen.findAllByTestId('netarea-if-link', {}, FIND);
    expect(links[0]).toHaveAttribute(
      'href',
      expect.stringContaining(`/network/interfaces/${IF_UPLINK}`),
    );
    expect(screen.getAllByTestId('netarea-if-device')[1]).toHaveTextContent('edge-fw-1');
    expect(screen.getByTestId('netarea-if-speed-degraded')).toBeInTheDocument();
    expect(screen.getAllByTestId('netarea-if-critical').length).toBeGreaterThan(0);
    fireEvent.click(screen.getByTestId('netarea-if-filter-down'));
    await waitFor(() => {
      expect(app.url()).not.toContain('down');
    }, FIND);
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

// ---------------------------------------------------------------------------------------------
// Events: the stream, the counts and the trap beside the list
// ---------------------------------------------------------------------------------------------

describe('T-UI-526 network events', () => {
  function answer(): void {
    stub.on('GET /api/v1/network/events', () =>
      envelope([
        fleetEvent('s:1', 'state', {
          severity: 'critical',
          type: 'device_down',
          from: 'up',
          to: 'down',
          device: deviceRef(DEV_EDGE, 'edge-fw-1', 'down'),
        }),
        fleetEvent('t:1', 'trap', {
          trap_id: TRAP_ID,
          trap_name: XSS,
          trap_oid: '1.3.6.1.6.3.1.1.5.3',
          repeat_count: 3,
        }),
      ]),
    );
    stub.on('GET /api/v1/network/events/stats', () => envelope(statsBody()));
    stub.on(`GET /api/v1/network/traps/${TRAP_ID}`, () =>
      envelope({
        trap: trapRow(TRAP_ID, { trap_name: XSS }),
        credential_id: null,
        uptime_ticks: null,
        description: null,
        reference: null,
        v1: null,
        varbinds: [],
      }),
    );
  }

  it('T-UI-526 the merged stream and its counts from the same filter; source and severity go into both requests', async () => {
    answer();
    signedIn(stub, { roles: ['viewer'] });
    renderApp('/network/events?source=trap&severity=warning');
    const page = await screen.findByTestId('netarea-events', {}, FIND);
    const list = await screen.findByTestId('netarea-events-list', {}, FIND);
    await waitFor(() => {
      expect(within(list).getAllByRole('row').length).toBeGreaterThan(2);
    }, FIND);
    for (const route of ['GET /api/v1/network/events', 'GET /api/v1/network/events/stats']) {
      expect(lastQuery(route).getAll('kind')).toEqual(['trap']);
      expect(lastQuery(route).getAll('severity').sort()).toEqual(['critical', 'warning']);
    }
    const bars = screen.getByTestId('netarea-events-bars');
    expect(bars).toHaveAttribute('data-step', '300');
    expect(bars).toHaveTextContent(`${enNetwork.area.kind.state} 1`);
    expect(bars).toHaveTextContent(`${enNetwork.area.kind.trap} 1`);
    expect(list).toHaveTextContent(XSS);
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-526 opening a trap shows it beside the list (in the URL) and closing drops it', async () => {
    answer();
    signedIn(stub, { roles: ['viewer'] });
    const app = renderApp(`/network/events?trap=${TRAP_ID}`);
    const panel = await screen.findByTestId('netarea-trap-panel', {}, FIND);
    await waitFor(() => {
      expect(stub.calls(`GET /api/v1/network/traps/${TRAP_ID}`).length).toBeGreaterThan(0);
    }, FIND);
    expect(app.url()).toContain(`trap=${TRAP_ID}`);
    fireEvent.click(within(panel).getByTestId('netarea-trap-panel-close'));
    await waitFor(() => {
      expect(app.url()).not.toContain('trap=');
      expect(screen.queryByTestId('netarea-trap-panel')).toBeNull();
    }, FIND);
  });
});

// ---------------------------------------------------------------------------------------------
// Performance
// ---------------------------------------------------------------------------------------------

describe('T-UI-527 network performance', () => {
  it('T-UI-527 one ranking per metric with the API values; the capacity tab shows the forecast dates', async () => {
    stub.on('GET /api/v1/network/performance/top', (request) =>
      envelope({
        metric: request.query.get('metric'),
        unit: 'percent',
        source: 'metric_point_1m',
        rows: [
          {
            rank: 1,
            device: deviceRef(DEV_CORE, 'core-sw-1'),
            interface_entity_id: IF_UPLINK,
            interface: 'Gi1/0/1',
            value: 91.5,
            avg: 40,
            max: 91.5,
          },
        ],
      }),
    );
    stub.on('GET /api/v1/network/performance/capacity', () =>
      envelope({
        from: '2026-11-10',
        to: '2026-12-10',
        interfaces: 1,
        with_forecast: 1,
        rows: [
          {
            device: deviceRef(DEV_CORE, 'core-sw-1'),
            interface_entity_id: IF_UPLINK,
            interface: 'Gi1/0/1',
            if_alias: XSS,
            days: 20,
            last_p95: 59.5,
            slope: 1,
            r_squared: 0.99,
            date_80: '2026-12-30',
            date_90: '2027-01-09',
            status: 'forecast',
            daily: Array.from({ length: 30 }, (_, i) => (i < 10 ? null : 30.5 + i)),
          },
        ],
      }),
    );
    signedIn(stub, { roles: ['viewer'] });
    const app = renderApp('/network/performance');
    await screen.findByTestId('netarea-perf-top', {}, FIND);
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/network/performance/top')).toHaveLength(11);
    }, FIND);
    const metrics = stub
      .calls('GET /api/v1/network/performance/top')
      .map((call) => call.query.get('metric'))
      .sort();
    expect(new Set(metrics).size).toBe(11);
    const card = screen.getByTestId('netarea-top-if_util_max');
    await waitFor(() => {
      expect(within(card).getByTestId('netarea-top-value')).toHaveTextContent('91.5');
    }, FIND);
    fireEvent.click(screen.getByTestId('netarea-perf-tab-capacity'));
    const capacity = await screen.findByTestId('netarea-capacity', {}, FIND);
    await waitFor(() => {
      expect(within(capacity).getByTestId('netarea-cap-date80')).toBeInTheDocument();
    }, FIND);
    expect(app.url()).toContain('tab=capacity');
    expect(findInjectedMarkup(capacity)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

// ---------------------------------------------------------------------------------------------
// One device: context, connection, events, ports
// ---------------------------------------------------------------------------------------------

const BASE = `/api/v1/network/devices/${DEV_CORE}`;
const CORE = deviceRow(DEV_CORE, 'core-sw-1', { location: LOCATION });

function answerDevice(): void {
  stub.on(`GET ${BASE}`, () => envelope(deviceDetail(CORE)));
  stub.on(`GET ${BASE}/monitoring`, () =>
    envelope(monitoringBody(DEV_CORE, [itemHealth('snmp_reachability', 'ok')])),
  );
  stub.on(`GET ${BASE}/interfaces`, () =>
    envelope([
      ifaceRow(1, 'Gi1/0/1', { entity_id: IF_UPLINK }),
      ifaceRow(2, 'Gi1/0/2', { entity_id: IF_ACCESS, status: 'down', oper_status: 2 }),
    ]),
  );
  stub.on(`GET ${BASE}/events`, () => envelope([]));
  stub.on(`GET ${BASE}/neighbors`, () => envelope([]));
  stub.on(`GET ${BASE}/context`, () =>
    envelope({
      since: NOW_ISO,
      open_alerts: [
        {
          event_id: '7e000000-0000-4000-8000-000000000001',
          rule_name: XSS,
          severity: 'critical',
          state: 'FIRING',
          since: NOW_ISO,
          device: deviceRef(DEV_CORE, 'core-sw-1'),
          interface: 'Gi1/0/2',
          value: 1,
          threshold: 0,
        },
      ],
      location: LOCATION,
      recent_changes: [
        {
          ts: NOW_ISO,
          type: 'if_state',
          from: 'up',
          to: 'down',
          detail: null,
          interface_entity_id: IF_ACCESS,
        },
      ],
      neighbors: { total: 3, by_state: { up: 1, down: 1 }, unmanaged: 1 },
    }),
  );
}

async function openDevice(
  query = '',
): Promise<{ app: ReturnType<typeof renderApp>; page: HTMLElement }> {
  signedIn(stub, { roles: ['viewer'] });
  const app = renderApp(`/network/devices/${DEV_CORE}${query}`);
  const page = await ready('ndm-device-page');
  return { app, page };
}

describe('T-UI-528 device context band', () => {
  it('T-UI-528 open alerts, recent changes, where it is and its neighbours by state, as text', async () => {
    answerDevice();
    const { page } = await openDevice();
    const band = await screen.findByTestId('netarea-device-context', {}, FIND);
    expect(within(band).getByTestId('netarea-device-alerts')).toHaveTextContent(XSS);
    expect(within(band).getByTestId('netarea-device-changes').querySelectorAll('li')).toHaveLength(
      1,
    );
    expect(within(band).getByTestId('netarea-device-room')).toHaveAttribute(
      'href',
      expect.stringContaining('21'),
    );
    expect(within(band).getByTestId('netarea-device-location')).toHaveTextContent('A-01');
    const neighbours = within(band).getByTestId('netarea-device-neighbors');
    expect(neighbours.querySelector('[data-state="unmanaged"]')).toHaveTextContent('1');
    expect(within(neighbours).getByTestId('netarea-device-connection')).toHaveAttribute(
      'href',
      `/network/devices/${DEV_CORE}?tab=connection`,
    );
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-529 device connection tab', () => {
  it('T-UI-529 impact of the device going down, the manual links and the neighbours; the old neighbours address opens it', async () => {
    answerDevice();
    stub.on('GET /api/v1/network/topology/impact', () =>
      envelope({
        device: DEV_CORE,
        state: 'up',
        as_of: NOW_ISO,
        root: null,
        root_basis: 'self',
        affected: [
          { id: DEV_EDGE, kind: 'device', name: 'edge-fw-1', state: 'up', reason: 'path' },
          { id: 'u:aa', kind: 'unmanaged', name: XSS, state: 'unknown', reason: 'path' },
        ],
        affected_devices: 1,
        affected_unmanaged: 1,
        hidden_affected: 2,
        links: [],
        truncated: false,
      }),
    );
    stub.on('GET /api/v1/network/topology/manual-links', () =>
      envelope({ links: [], hidden_links: 0 }),
    );
    // The earlier neighbours tab address opens the connection tab.
    const { page } = await openDevice('?tab=neighbors');
    const tab = await screen.findByTestId('netarea-connection', {}, FIND);
    expect(lastQuery('GET /api/v1/network/topology/impact').get('device')).toBe(DEV_CORE);
    const impact = within(tab).getByTestId('netarea-impact');
    await waitFor(() => {
      expect(within(impact).getByTestId('netarea-impact-devices')).toHaveTextContent('1');
    }, FIND);
    expect(within(impact).getByTestId('netarea-impact-hidden')).toHaveTextContent('2');
    expect(impact).toHaveTextContent(XSS);
    expect(within(tab).getByTestId('netarea-manual-links')).toBeInTheDocument();
    expect(within(tab).getByTestId('ndm-neighbors')).toBeInTheDocument();
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-530 device events tab', () => {
  it('T-UI-530 all sources read the merged stream of the device; state keeps the state table', async () => {
    answerDevice();
    stub.on('GET /api/v1/network/events', () =>
      envelope([fleetEvent('t:9', 'trap', { trap_id: TRAP_ID, trap_name: 'linkDown' })]),
    );
    const { app } = await openDevice('?tab=events');
    const stream = await screen.findByTestId('netarea-device-stream', {}, FIND);
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/network/events').length).toBeGreaterThan(0);
    }, FIND);
    expect(lastQuery('GET /api/v1/network/events').getAll('device')).toEqual([DEV_CORE]);
    await waitFor(() => {
      expect(stream).toHaveTextContent('linkDown');
    }, FIND);
    fireEvent.click(screen.getByTestId('netarea-device-events-state'));
    await waitFor(() => {
      expect(app.url()).toContain('evsource=state');
    }, FIND);
    expect(await screen.findByTestId('ndm-events', {}, FIND)).toBeInTheDocument();
  });
});

describe('T-UI-531 device ports tab', () => {
  it('T-UI-531 every interface of the device on the port panel, monitored or not', async () => {
    answerDevice();
    await openDevice('?tab=ports');
    const ports = await screen.findByTestId('netarea-ports', {}, FIND);
    await waitFor(() => {
      expect(within(ports).getByTestId('netarea-port-panel')).toBeInTheDocument();
    }, FIND);
    const query = stub
      .calls(`GET ${BASE}/interfaces`)
      .map((call) => call.query)
      .find((q) => q.get('monitored') === 'all');
    expect(query?.get('limit')).toBe('200');
  });
});

// ---------------------------------------------------------------------------------------------
// Earlier addresses
// ---------------------------------------------------------------------------------------------

describe('T-UI-532 earlier network addresses', () => {
  it('T-UI-532 /network with a list key goes on to the device list; /network alone is the overview', async () => {
    stub.on('GET /api/v1/network/summary', () => envelope(summaryBody()));
    stub.on('GET /api/v1/network/devices', () => envelope([]));
    stub.on('GET /api/v1/network/overview', () => envelope(overviewBody()));
    signedIn(stub, { roles: ['viewer'] });
    const app = renderApp('/network?state=down&from=now-6h');
    await screen.findByTestId('ndm-list-page', {}, FIND);
    const url = new URL(app.url(), 'http://argos.test');
    expect(url.pathname).toBe('/network/devices');
    expect(url.searchParams.get('state')).toBe('down');
    expect(url.searchParams.get('from')).toBe('now-6h');
  });

  it('T-UI-532 /network/traps with its filters goes on to the trap view of the events screen', async () => {
    stub.on('GET /api/v1/network/traps', () => envelope([]));
    stub.on('GET /api/v1/admin/network/traps/settings', () => envelope({}));
    signedIn(stub, { roles: ['viewer'] });
    const app = renderApp(`/network/traps?device=${DEV_CORE}&from=now-6h`);
    await screen.findByTestId('netarea-events', {}, FIND);
    const url = new URL(app.url(), 'http://argos.test');
    expect(url.pathname).toBe('/network/events');
    expect(url.searchParams.get('view')).toBe('traps');
    expect(url.searchParams.get('device')).toBe(DEV_CORE);
    expect(url.searchParams.get('from')).toBe('now-6h');
  });
});

// ---------------------------------------------------------------------------------------------
// Report: the network section
// ---------------------------------------------------------------------------------------------

describe('T-UI-533 report network section', () => {
  beforeEach(() => {
    useAuthStore.getState().setSession({
      user: { id: '6f1f0c3e-0000-4000-8000-0000000000aa', username: 'alice' },
      roles: ['viewer'],
      must_change_password: false,
      session_expires_at: '2099-01-01T00:00:00.000Z',
    });
  });
  afterEach(() => {
    useAuthStore.getState().setAnonymous();
  });

  it('T-UI-533 an all-applications report shows the stored network figures and lists, names as text', async () => {
    stub.on(`GET /api/v1/reports/${REPORT_ID}`, () =>
      envelope(
        reportBody(
          bodyOf({
            scope: { app_id: null, app_name: null, env: null },
            apps: [],
            network: {
              devices: 12,
              device_availability: 0.9991,
              critical_links: 4,
              critical_link_availability: 0.95,
              device_downs: 7,
              lowest_availability: [
                { entity_id: DEV_EDGE, name: XSS, availability: 0.9, downs: 5 },
              ],
              most_downs: [{ entity_id: DEV_EDGE, name: XSS, availability: null, downs: 5 }],
              top_utilization: [
                {
                  entity_id: IF_UPLINK,
                  name: 'Gi1/0/1',
                  device: 'core-sw-1',
                  max_utilization: 73.5,
                  avg_utilization: 20,
                },
              ],
            },
          }),
        ),
      ),
    );
    render(reportsApp(`/reports/${REPORT_ID}`).element);
    const section = await screen.findByTestId('report-network', {}, FIND);
    expect(within(section).getByTestId('report-network-devices')).toHaveTextContent('12');
    expect(within(section).getByTestId('report-network-downs')).toHaveTextContent('7');
    expect(within(section).getByTestId('report-network-lowest')).toHaveTextContent(XSS);
    expect(within(section).getByTestId('report-network-links')).toHaveTextContent('73.5');
    expect(findInjectedMarkup(section)).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-533 an application report has no network section', async () => {
    stub.on(`GET /api/v1/reports/${REPORT_ID}`, () =>
      envelope(reportBody(bodyOf({ network: null }))),
    );
    render(reportsApp(`/reports/${REPORT_ID}`).element);
    await waitFor(() => {
      expect(screen.getByTestId('report-view')).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.queryByTestId('report-network')).toBeNull();
  });
});

// ---------------------------------------------------------------------------------------------
// Menu
// ---------------------------------------------------------------------------------------------

describe('T-UI-534 network area menu', () => {
  it('T-UI-534 the seven screens of the network area in the side menu, the current one marked', async () => {
    stub.on('GET /api/v1/network/overview', () => envelope(overviewBody()));
    signedIn(stub, { roles: ['viewer'] });
    renderApp('/network');
    await ready('netarea-overview');
    const nav = screen.getByRole('navigation', { name: enShell.menu.label });
    const hrefs = within(nav)
      .getAllByRole('link')
      .map((a) => a.getAttribute('href') ?? '')
      .map((href) => href.split('?')[0]);
    for (const path of [
      '/network',
      '/network/devices',
      '/network/interfaces',
      '/network/topology',
      '/network/events',
      '/network/facility',
      '/network/performance',
    ]) {
      expect(hrefs).toContain(path);
    }
    const current = within(nav)
      .getAllByRole('link')
      .find((a) => a.getAttribute('aria-current') === 'page');
    expect(current?.getAttribute('href')?.split('?')[0]).toBe('/network');
  });
});
