// SPDX-License-Identifier: Apache-2.0
//
// T-UI-ndm-1~6: the network device list /network (docs/24 §12.2, ADR-0011 C-307): the summary
// tiles (down and SNMP not responding filter the table), the devices down now as direct links,
// the table columns, the filters and the sort in the URL and in the request, the 15-second
// refresh, the team filter, the state display, collected strings as text, the empty states; and
// T-UI-ndm-39's list part: the team name of the team administration link in the URL.
// Requirements (test/README.md §5): { type: 'req', description: 'C-307' }, { type: 'req', description: 'SEC-124' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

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

import { DEV_CORE, DEV_EDGE, DEV_UPS, deviceRef, deviceRow, summaryBody } from './testing/fixtures';

let stub: ApiStub;
const FIND = { timeout: 5000 };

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

const ROWS = [
  deviceRow(DEV_EDGE, 'edge-fw-1', {
    state: 'down',
    address: '10.0.0.2',
    port: 1161,
    vendor: 'Fortinet',
    model: 'FG-100F',
    type: 'firewall',
    cpu_percent: null,
    memory_percent: null,
    response_ms: null,
    uptime_seconds: null,
    collection: 'critical',
  }),
  deviceRow(DEV_CORE, 'core-sw-1', { cpu_percent: 93, memory_percent: 72 }),
  deviceRow(DEV_UPS, 'ups-1', {
    vendor: 'APC',
    model: null,
    type: 'ups',
    namespace: 'dc2',
    interfaces_total: 0,
    interfaces_up: 0,
    interfaces_monitored: 0,
  }),
];

function answerList(rows: readonly Record<string, unknown>[] = ROWS, nextCursor?: string): void {
  stub.on('GET /api/v1/network/summary', () => envelope(summaryBody()));
  stub.on('GET /api/v1/network/devices', () =>
    envelope(rows, nextCursor === undefined ? {} : { next_cursor: nextCursor }),
  );
}

async function openList(path = '/network/devices', roles: string[] = ['viewer']) {
  signedIn(stub, { roles });
  const app = renderApp(path);
  const page = await screen.findByTestId('ndm-list-page', {}, FIND);
  return { app, page };
}

async function ready(page: HTMLElement): Promise<void> {
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
}

function lastDevicesQuery(): URLSearchParams {
  const calls = stub.calls('GET /api/v1/network/devices');
  const last = calls[calls.length - 1];
  if (last === undefined) throw new Error('no devices request');
  return last.query;
}

function row(entityId: string): HTMLElement {
  const found = document.querySelector<HTMLElement>(`tr[data-entity-id="${entityId}"]`);
  if (found === null) throw new Error(`row ${entityId} not shown`);
  return found;
}

function cell(entityId: string, column: string): HTMLElement {
  const found = row(entityId).querySelector<HTMLElement>(`td[data-column="${column}"]`);
  if (found === null) throw new Error(`cell ${column} not shown`);
  return found;
}

describe('T-UI-ndm network device list', () => {
  it('T-UI-ndm-1 summary tiles: counts, problems coloured, down filters the table and toggles back', async () => {
    answerList();
    const { app, page } = await openList();
    await ready(page);
    const tiles = await screen.findByTestId('ndm-summary', {}, FIND);
    expect(within(tiles).getByTestId('ndm-tile-devices-value')).toHaveTextContent('3');
    expect(within(tiles).getByTestId('ndm-tile-down')).toHaveAttribute('data-value', '1');
    expect(within(tiles).getByTestId('ndm-tile-down')).toHaveClass('ndm-tile--down');
    expect(within(tiles).getByTestId('ndm-tile-unresponsive')).toHaveClass('ndm-tile--neutral');
    expect(within(tiles).getByTestId('ndm-tile-critical-links-value')).toHaveTextContent('1');
    expect(within(tiles).getByTestId('ndm-tile-collection-errors')).toHaveClass('ndm-tile--warn');
    expect(within(tiles).getByTestId('ndm-tile-traps-value')).toHaveTextContent('14');
    // The devices down now are direct links to their pages.
    const down = screen.getByTestId('ndm-down-now');
    expect(within(down).getByTestId('ndm-down-link')).toHaveAttribute(
      'href',
      `/network/devices/${DEV_EDGE}`,
    );
    expect(within(down).getByTestId('ndm-down-link')).toHaveTextContent('edge-fw-1');
    // Pressing Down filters the table (URL and request); pressing it again clears the filter.
    fireEvent.click(within(tiles).getByTestId('ndm-tile-down'));
    await waitFor(() => {
      expect(app.url()).toContain('state=down');
    });
    await waitFor(() => {
      expect(lastDevicesQuery().get('state')).toBe('down');
    }, FIND);
    expect(within(tiles).getByTestId('ndm-tile-down')).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(within(tiles).getByTestId('ndm-tile-down'));
    await waitFor(() => {
      expect(app.url()).not.toContain('state=');
    });
  });

  it('T-UI-ndm-1 traps tile says reception is off; more devices down than links: "+N more"', async () => {
    stub.on('GET /api/v1/network/summary', () =>
      envelope(
        summaryBody({
          traps_1h: null,
          devices_by_state: { down: 10 },
          devices_total: 10,
          down_devices: Array.from({ length: 10 }, (_, i) =>
            deviceRef(String(700 + i), `down-${String(i)}`, 'down'),
          ),
        }),
      ),
    );
    stub.on('GET /api/v1/network/devices', () => envelope(ROWS));
    const { page } = await openList();
    await ready(page);
    const traps = await screen.findByTestId('ndm-tile-traps', {}, FIND);
    expect(traps).toHaveAttribute('data-value', 'null');
    expect(traps).toHaveTextContent(enNetwork.summary.trapsOff);
    expect(screen.getAllByTestId('ndm-down-link')).toHaveLength(8);
    expect(screen.getByTestId('ndm-down-more')).toHaveTextContent('+2 more');
  });

  it('T-UI-ndm-2 table: state, name link, address with its port, model, CPU colour, interfaces up of total', async () => {
    answerList();
    const { page } = await openList('/network/devices?from=now-6h');
    await ready(page);
    await waitFor(() => {
      expect(row(DEV_CORE)).toBeInTheDocument();
    }, FIND);
    expect(within(row(DEV_CORE)).getByTestId('ndm-row-link')).toHaveAttribute(
      'href',
      `/network/devices/${DEV_CORE}?from=now-6h`,
    );
    expect(cell(DEV_EDGE, 'address')).toHaveTextContent('10.0.0.2:1161');
    expect(cell(DEV_CORE, 'address')).toHaveTextContent(/^10\.0\.0\.1$/);
    expect(cell(DEV_CORE, 'model')).toHaveTextContent('CiscoC9300-48P');
    expect(cell(DEV_CORE, 'cpu').querySelector('.ndm-num--critical')).not.toBeNull();
    expect(cell(DEV_CORE, 'memory').querySelector('.ndm-num--warn')).not.toBeNull();
    expect(cell(DEV_EDGE, 'cpu')).toHaveTextContent('—');
    expect(within(row(DEV_CORE)).getByTestId('ndm-row-interfaces')).toHaveTextContent('5 / 52');
    expect(cell(DEV_UPS, 'interfaces')).toHaveTextContent('—');
    // The profiles screen keeps the global keys; viewers get no register action. The traps are
    // the events menu item now (docs/26 §3.1.5), not a link of the list.
    expect(screen.queryByTestId('ndm-traps-link')).toBeNull();
    expect(screen.getByTestId('ndm-profiles-link')).toHaveAttribute(
      'href',
      '/network/profiles?from=now-6h',
    );
    expect(screen.queryByTestId('ndm-register')).toBeNull();
    // One page of 200 rows.
    expect(stub.calls('GET /api/v1/network/devices')[0]?.query.get('limit')).toBe('200');
  });

  it('T-UI-ndm-3 filters and sort from the URL go to the request; the search waits for the last key', async () => {
    answerList();
    const { app, page } = await openList(
      '/network/devices?state=unresponsive&vendor=Cisco&namespace=dc2&tag=site%3Aseoul&sort=cpu%3Adesc',
    );
    await ready(page);
    let query = lastDevicesQuery();
    expect(query.get('state')).toBe('unresponsive');
    expect(query.get('vendor')).toBe('Cisco');
    expect(query.get('namespace')).toBe('dc2');
    expect(query.get('tag')).toBe('site:seoul');
    expect(query.get('sort')).toBe('cpu');
    expect(document.querySelector('th[data-column="cpu"]')).toHaveAttribute(
      'aria-sort',
      'descending',
    );
    // Sorting by memory writes the URL and asks the server for that order.
    fireEvent.click(screen.getByTestId('data-table-sort-memory'));
    await waitFor(() => {
      expect(new URLSearchParams(app.router.state.location.search).get('sort')).toBe('memory:desc');
    });
    await waitFor(() => {
      expect(lastDevicesQuery().get('sort')).toBe('memory');
    }, FIND);
    // The search box writes q after the debounce.
    fireEvent.change(screen.getByTestId('ndm-search'), { target: { value: '  core ' } });
    await waitFor(() => {
      expect(new URLSearchParams(app.router.state.location.search).get('q')).toBe('core');
    }, FIND);
    await waitFor(() => {
      query = lastDevicesQuery();
      expect(query.get('q')).toBe('core');
    }, FIND);
  });

  it('T-UI-ndm-3 next page by cursor; the team filter asks for one team', async () => {
    stub.on('GET /api/v1/teams', () =>
      envelope([
        {
          id: 'a0000000-0000-4000-8000-000000000001',
          name: 'Network',
          description: null,
          member_count: 3,
          mine: true,
          app_ids: [1],
        },
      ]),
    );
    stub.on('GET /api/v1/network/summary', () => envelope(summaryBody()));
    stub.on('GET /api/v1/network/devices', (request) =>
      request.query.get('cursor') === 'page-2'
        ? envelope([deviceRow('509', 'access-sw-9')])
        : envelope(ROWS, { next_cursor: 'page-2' }),
    );
    const { page } = await openList();
    await ready(page);
    expect(lastDevicesQuery().get('team')).toBe('Network');
    fireEvent.click(await screen.findByTestId('ndm-load-more', {}, FIND));
    await waitFor(() => {
      expect(row('509')).toBeInTheDocument();
    }, FIND);
    expect(lastDevicesQuery().get('cursor')).toBe('page-2');
    expect(screen.queryByTestId('ndm-load-more')).toBeNull();
  });

  it('T-UI-ndm-4 state display: down in words, the collection problem marked, worst first by default', async () => {
    answerList();
    const { page } = await openList();
    await ready(page);
    await waitFor(() => {
      expect(row(DEV_EDGE)).toBeInTheDocument();
    }, FIND);
    expect(row(DEV_EDGE)).toHaveAttribute('data-state', 'down');
    const badge = within(row(DEV_EDGE)).getByTestId('ndm-row-state');
    expect(badge).toHaveTextContent(enNetwork.state.device.down);
    expect(badge).toHaveClass('status-badge--down');
    expect(within(row(DEV_EDGE)).getByTestId('ndm-row-collection')).toHaveTextContent(
      enNetwork.list.collectionProblem,
    );
    expect(within(row(DEV_CORE)).queryByTestId('ndm-row-collection')).toBeNull();
    expect(lastDevicesQuery().get('sort')).toBe('state');
    expect(screen.getByTestId('ndm-updated')).toBeInTheDocument();
  });

  it('T-UI-ndm-5 T-SEC-120a (component) collected strings (name, vendor, model, sysName) render as text', async () => {
    const rows = XSS_PAYLOADS.slice(0, 6).map((payload, index) =>
      deviceRow(String(800 + index), payload, {
        vendor: payload,
        model: payload,
        sys_name: payload,
        teams: [payload],
      }),
    );
    stub.on('GET /api/v1/network/summary', () =>
      envelope(
        summaryBody({
          down_devices: [deviceRef('800', XSS_PAYLOADS[0] ?? '<b>x</b>', 'down')],
        }),
      ),
    );
    stub.on('GET /api/v1/network/devices', () => envelope(rows));
    const { page } = await openList();
    await ready(page);
    await waitFor(() => {
      expect(row('805')).toBeInTheDocument();
    }, FIND);
    expect(within(row('801')).getByTestId('ndm-row-link')).toHaveTextContent(XSS_PAYLOADS[1] ?? '');
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
    for (const element of document.querySelectorAll('[title]')) {
      for (const payload of XSS_PAYLOADS) {
        expect(element.getAttribute('title')).not.toContain(payload);
      }
    }
  });

  it('T-UI-ndm-6 empty for a viewer: who registers devices, no register action', async () => {
    answerList([]);
    stub.on('GET /api/v1/network/summary', () =>
      envelope(summaryBody({ devices_total: 0, devices_by_state: {}, down_devices: [] })),
    );
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('ndm-empty')).toHaveTextContent(enNetwork.list.empty.description);
    expect(screen.queryByTestId('ndm-register-empty')).toBeNull();
    expect(screen.queryByTestId('ndm-register')).toBeNull();
  });

  it('T-UI-ndm-6 empty for an administrator: the register action opens the administration', async () => {
    answerList([]);
    const { app, page } = await openList('/network/devices', ['admin']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('ndm-empty')).toHaveTextContent(
      enNetwork.list.empty.descriptionAdmin,
    );
    expect(screen.getByTestId('ndm-register')).toHaveAttribute('href', '/admin/network');
    fireEvent.click(screen.getByTestId('ndm-register-empty'));
    await waitFor(() => {
      expect(app.url()).toBe('/admin/network');
    });
  });

  it('T-UI-ndm-6 a team with no device: the team empty state offers all teams', async () => {
    stub.on('GET /api/v1/teams', () =>
      envelope([
        {
          id: 'a0000000-0000-4000-8000-000000000001',
          name: 'Network',
          description: null,
          member_count: 3,
          mine: true,
          app_ids: [1],
        },
      ]),
    );
    answerList([]);
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('ndm-team-empty')).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('ndm-team-all'));
    await waitFor(() => {
      expect(lastDevicesQuery().get('team')).toBeNull();
    }, FIND);
  });

  it('T-UI-ndm-39 the team administration link: a team name in the URL asks for that team over the top bar filter', async () => {
    stub.on('GET /api/v1/teams', () =>
      envelope([
        {
          id: 'a0000000-0000-4000-8000-000000000001',
          name: 'Network',
          description: null,
          member_count: 3,
          mine: true,
          app_ids: [1],
        },
      ]),
    );
    answerList();
    const { page } = await openList(`/network/devices?team=${encodeURIComponent('Core & edge')}`, [
      'admin',
    ]);
    await ready(page);
    await waitFor(() => {
      expect(lastDevicesQuery().get('team')).toBe('Core & edge');
    }, FIND);
    expect(row(DEV_EDGE)).toBeInTheDocument();
  });

  it('T-UI-ndm-6 a failed first read is an error with retry; the summary failing leaves the table', async () => {
    stub.on('GET /api/v1/network/summary', () => errorBody(500, 'internal_error'));
    let fail = true;
    stub.on('GET /api/v1/network/devices', () =>
      fail ? errorBody(500, 'internal_error') : envelope(ROWS),
    );
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'error');
    }, FIND);
    expect(await screen.findByTestId('ndm-summary-error', {}, FIND)).toHaveTextContent(
      enNetwork.summary.error,
    );
    fail = false;
    fireEvent.click(within(page).getByRole('button', { name: /retry/i }));
    await ready(page);
    expect(row(DEV_CORE)).toBeInTheDocument();
  });
});
