// SPDX-License-Identifier: Apache-2.0
//
// T-UI-ndm-20~24 (docs/24 §12.4~§12.6, ADR-0011 C-307): one interface (header, the device it
// belongs to, availability, the state timeline with its changes, the charts by the interface's
// reserved tags), the trap list (filters in the URL and in the request, one device's traps, the
// unmatched traps and the listener line for administrators only, the rewritten-source note), one
// trap (varbinds, the v1 fields, the definition's text, gone after retention), the device profiles
// (origin filter, problems, the administrators' reload) and the availability figures. Collected
// strings (trap names, varbinds, descriptions) render as text.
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

import {
  DEV_CORE,
  DEV_EDGE,
  deviceRef,
  eventRow,
  IF_ACCESS,
  ifaceRow,
  profilesBody,
  trapRow,
  trapSettings,
} from './testing/fixtures';

// The interface charts draw with uPlot.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
const TRAP_A = '0f5c3c2e-6a1b-4d7e-9f00-000000000001';
const TRAP_B = '0f5c3c2e-6a1b-4d7e-9f00-000000000002';
const TRAP_C = '0f5c3c2e-6a1b-4d7e-9f00-000000000003';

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

// ---------------------------------------------------------------------------------------------
// One interface
// ---------------------------------------------------------------------------------------------

const ACCESS = ifaceRow(2, 'Gi1/0/2', {
  entity_id: IF_ACCESS,
  if_alias: 'printer floor 3',
  status: 'up',
  critical: true,
  speed_bps: 100_000_000,
  expected_speed: 1_000_000_000,
});

function answerInterface(availability: Record<string, unknown>): void {
  stub.on(`GET /api/v1/network/interfaces/${IF_ACCESS}`, () =>
    envelope({
      device: deviceRef(DEV_CORE, 'core-sw-1', 'up', '10.0.0.1'),
      interface: ACCESS,
      availability,
    }),
  );
  stub.on(`GET /api/v1/network/devices/${DEV_CORE}/events`, () =>
    envelope([
      eventRow('if_state', new Date(Date.now() - 50 * 60_000).toISOString(), {
        from: 'up',
        to: 'down',
        interface_entity_id: IF_ACCESS,
      }),
      eventRow('if_state', new Date(Date.now() - 20 * 60_000).toISOString(), {
        from: 'down',
        to: 'up',
        interface_entity_id: IF_ACCESS,
      }),
      eventRow('speed_change', new Date(Date.now() - 10 * 60_000).toISOString(), {
        from: '1000000000',
        to: '100000000',
        interface_entity_id: IF_ACCESS,
      }),
    ]),
  );
}

describe('T-UI-ndm one interface', () => {
  it('T-UI-ndm-20 header, its device, the slow link, the timeline of state changes and the charts', async () => {
    answerInterface({ h24: 1, d7: 0.985, d30: 0.9991 });
    signedIn(stub);
    renderApp(`/network/interfaces/${IF_ACCESS}?from=now-1h`);
    const page = await screen.findByTestId('ndm-interface-page', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Gi1/0/2');
    expect(screen.getByTestId('ndm-if-state')).toHaveTextContent(enNetwork.state.interface.up);
    expect(screen.getByTestId('ndm-if-device')).toHaveAttribute(
      'href',
      `/network/devices/${DEV_CORE}?from=now-1h`,
    );
    expect(screen.getByTestId('ndm-if-back')).toHaveAttribute(
      'href',
      `/network/devices/${DEV_CORE}?from=now-1h`,
    );
    expect(screen.getByTestId('ndm-if-facts')).toHaveTextContent('printer floor 3');
    expect(screen.getByTestId('ndm-if-speed-fact')).toHaveTextContent('100Mbps (expected 1Gbps)');
    // T-UI-ndm-24: availability with the nines it needs, below 99% marked.
    expect(screen.getByTestId('ndm-if-availability-h24')).toHaveTextContent('100.000%');
    expect(screen.getByTestId('ndm-if-availability-d7')).toHaveClass('ndm-availability__item--low');
    expect(screen.getByTestId('ndm-if-availability-d30')).toHaveTextContent('99.91%');
    // The timeline: the interface's events of the range, two state changes, newest first.
    const flaps = await screen.findByTestId('ndm-if-flaps', {}, FIND);
    expect(flaps).toHaveAttribute('data-count', '2');
    expect(flaps).toHaveTextContent('2 state changes');
    expect(lastQuery(`GET /api/v1/network/devices/${DEV_CORE}/events`).get('interface')).toBe(
      IF_ACCESS,
    );
    const spans = screen.getByTestId('ndm-if-timeline-bar').querySelectorAll('[data-state]');
    expect([...spans].map((span) => span.getAttribute('data-state'))).toEqual(['up', 'down', 'up']);
    const events = screen.getAllByTestId('ndm-if-event');
    expect(events).toHaveLength(3);
    expect(within(events[0] ?? page).getByTestId('ndm-event-type')).toHaveTextContent(
      enNetwork.event.speed_change,
    );
    // The charts ask for the interface's series by device and interface name.
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/metrics/query').length).toBeGreaterThan(0);
    }, FIND);
    const body = stub.calls('POST /api/v1/metrics/query')[0]?.body as {
      queries: { name: string; filters: Record<string, string[]>; group_by?: string[] }[];
    };
    expect(body.queries.map((q) => q.name)).toEqual([
      'snmp_if_bits_per_second',
      'snmp_if_utilization_percent',
      'snmp_if_packets_per_second',
      'snmp_if_error_percent',
      'snmp_if_discard_percent',
      'snmp_if_speed_bits_per_second',
    ]);
    expect(body.queries[0]?.filters).toEqual({ device: ['core-sw-1'], interface: ['Gi1/0/2'] });
    expect(body.queries[0]?.group_by).toEqual(['direction']);
  });

  it('T-UI-ndm-20 an unknown interface is not found', async () => {
    stub.on('GET /api/v1/network/interfaces/999', () => errorBody(404, 'not_found'));
    signedIn(stub);
    renderApp('/network/interfaces/999');
    const page = await screen.findByTestId('ndm-interface-page', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'not_found');
    }, FIND);
    expect(screen.getByTestId('ndm-if-not-found')).toBeInTheDocument();
  });
});

// ---------------------------------------------------------------------------------------------
// Traps
// ---------------------------------------------------------------------------------------------

const TRAPS = [
  trapRow(TRAP_A, { repeat_count: 12, flags: ['dedup_summary'] }),
  trapRow(TRAP_B, {
    severity: 'warning',
    trap_name: null,
    trap_mib: null,
    trap_oid: '1.3.6.1.4.1.99999.0.7',
    device: null,
    device_entity_id: null,
    match_method: 'unmatched',
    source: '172.17.0.1',
    flags: ['source_rewritten'],
  }),
  trapRow(TRAP_C, {
    severity: 'info',
    trap_name: 'coldStart',
    trap_mib: 'SNMPv2-MIB',
    device: deviceRef(DEV_EDGE, 'edge-fw-1'),
    device_entity_id: DEV_EDGE,
    match_method: 'engine_id',
    version: 'v3',
    engine_id: '80001f8880aabbccdd',
  }),
];

function answerTraps(rows: readonly Record<string, unknown>[] = TRAPS): void {
  stub.on('GET /api/v1/network/traps', () => envelope(rows));
}

async function openTraps(path: string, roles: string[] = ['viewer']) {
  signedIn(stub, { roles });
  const app = renderApp(path);
  const page = await screen.findByTestId('ndm-traps-page', {}, FIND);
  await waitFor(() => {
    expect(page.querySelectorAll('tr[data-severity]').length).toBeGreaterThan(0);
  }, FIND);
  return { app, page };
}

function trapRowEl(page: HTMLElement, index: number): HTMLElement {
  const found = page.querySelectorAll<HTMLElement>('tr[data-severity]')[index];
  if (found === undefined) throw new Error(`trap row ${String(index)} not shown`);
  return found;
}

describe('T-UI-ndm traps', () => {
  it('T-UI-ndm-21 T-SEC-120c (component) trap list: severity in words, name or OID, the device or unmatched, repeats; viewers see no admin parts', async () => {
    answerTraps();
    const { page } = await openTraps('/network/traps');
    const first = trapRowEl(page, 0);
    expect(within(first).getByTestId('ndm-trap-severity')).toHaveTextContent(
      enNetwork.traps.severity.critical,
    );
    expect(first).toHaveTextContent('linkDown');
    expect(first).toHaveTextContent('IF-MIB');
    expect(within(first).getByTestId('ndm-trap-device')).toHaveAttribute(
      'href',
      `/network/devices/${DEV_CORE}`,
    );
    expect(within(first).getByTestId('ndm-trap-repeat')).toHaveTextContent('×12');
    const unmatched = trapRowEl(page, 1);
    expect(unmatched).toHaveAttribute('data-match', 'unmatched');
    expect(unmatched).toHaveTextContent('1.3.6.1.4.1.99999.0.7');
    expect(within(unmatched).getByTestId('ndm-trap-unmatched')).toHaveTextContent(
      enNetwork.traps.unmatched,
    );
    // A rewritten source is marked.
    expect(unmatched.querySelector('td[data-column="source"]')).toHaveTextContent('172.17.0.1 *');
    expect(trapRowEl(page, 2).querySelector('td[data-column="version"]')).toHaveTextContent('v3');
    // Viewers: no unmatched switch, no listener, no settings, no unmatched sources.
    expect(screen.queryByTestId('ndm-traps-unmatched')).toBeNull();
    expect(screen.queryByTestId('ndm-traps-listener')).toBeNull();
    expect(screen.queryByTestId('ndm-traps-settings')).toBeNull();
    expect(screen.queryByTestId('ndm-traps-unmatched-sources')).toBeNull();
    expect(stub.calls('GET /api/v1/admin/network/traps/settings')).toHaveLength(0);
    expect(stub.calls('GET /api/v1/admin/network/traps/unmatched-sources')).toHaveLength(0);
    const query = lastQuery('GET /api/v1/network/traps');
    expect(query.get('limit')).toBe('100');
    expect(query.get('unmatched')).toBeNull();
  });

  it('T-UI-ndm-21 T-SEC-120c (component) filters from the URL, one device from its page; the device filter can be cleared', async () => {
    answerTraps();
    const { app } = await openTraps(
      `/network/traps?severity=critical&match=agent_addr&q=1.3.6.1.6.3.1.1.5&device=${DEV_CORE}&unmatched=1`,
    );
    const query = lastQuery('GET /api/v1/network/traps');
    expect(query.get('severity')).toBe('critical');
    expect(query.get('match')).toBe('agent_addr');
    expect(query.get('q')).toBe('1.3.6.1.6.3.1.1.5');
    expect(query.get('device')).toBe(DEV_CORE);
    // `unmatched` is an administrator's filter: a viewer's link with it asks for every trap.
    expect(query.get('unmatched')).toBeNull();
    const from = Date.parse(query.get('from') ?? '');
    const to = Date.parse(query.get('to') ?? '');
    expect(to - from).toBeGreaterThan(0);
    fireEvent.click(screen.getByTestId('ndm-traps-device-clear'));
    await waitFor(() => {
      expect(app.url()).not.toContain('device=');
    });
    await waitFor(() => {
      expect(lastQuery('GET /api/v1/network/traps').get('device')).toBeNull();
    }, FIND);
  });

  it('T-UI-ndm-21 administrators: the listener line, the rewritten-source note, unmatched only, unmatched sources', async () => {
    answerTraps();
    stub.on('GET /api/v1/admin/network/traps/settings', () =>
      envelope(trapSettings({ last_hour_total: 40, last_hour_rewritten: 10 })),
    );
    stub.on('GET /api/v1/admin/network/traps/unmatched-sources', () =>
      envelope([
        {
          source: '172.17.0.1',
          count: 31,
          last_trap_oid: '1.3.6.1.4.1.99999.0.7',
          last_seen: '2026-12-09T00:00:00.000Z',
          rewritten: true,
        },
      ]),
    );
    const { app } = await openTraps('/network/traps', ['admin']);
    expect(await screen.findByTestId('ndm-traps-listener', {}, FIND)).toHaveTextContent(
      'Listening on UDP port 162; 40 traps in the last hour.',
    );
    const rewritten = screen.getByTestId('ndm-traps-rewritten');
    expect(rewritten).toHaveTextContent('25%');
    expect(rewritten).toHaveTextContent('(10)');
    expect(screen.getByTestId('ndm-traps-settings')).toHaveAttribute(
      'href',
      '/admin/network?tab=traps',
    );
    const sources = await screen.findByTestId('ndm-traps-unmatched-sources', {}, FIND);
    await waitFor(() => {
      expect(sources).toHaveTextContent('172.17.0.1');
    }, FIND);
    expect(sources).toHaveTextContent(enNetwork.traps.flag.source_rewritten);
    fireEvent.click(screen.getByTestId('ndm-traps-unmatched'));
    await waitFor(() => {
      expect(app.url()).toContain('unmatched=1');
    });
    await waitFor(() => {
      expect(lastQuery('GET /api/v1/network/traps').get('unmatched')).toBe('true');
    }, FIND);
  });

  it('T-UI-ndm-21 the listener off or failing says so; no traps: the administrators’ hint', async () => {
    answerTraps([]);
    stub.on('GET /api/v1/admin/network/traps/settings', () =>
      envelope(trapSettings({ listening: false, error: 'bind_failed', last_hour_total: 0 })),
    );
    stub.on('GET /api/v1/admin/network/traps/unmatched-sources', () => envelope([]));
    signedIn(stub, { roles: ['admin'] });
    renderApp('/network/traps');
    const listener = await screen.findByTestId('ndm-traps-listener', {}, FIND);
    expect(listener).toHaveTextContent(enNetwork.traps.listenerError.bind_failed);
    expect(screen.queryByTestId('ndm-traps-rewritten')).toBeNull();
    expect(await screen.findByText(enNetwork.traps.noneHintAdmin, {}, FIND)).toBeInTheDocument();
  });

  it('T-UI-ndm-22 T-SEC-120a (component) one trap: OID, varbinds, the v1 fields and the definition as text; closing drops it from the URL', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=window.__xss=1>';
    answerTraps([trapRow(TRAP_A, { trap_name: payload, trap_mib: payload, version: 'v1' })]);
    stub.on(`GET /api/v1/network/traps/${TRAP_A}`, () =>
      envelope({
        trap: trapRow(TRAP_A, {
          trap_name: payload,
          version: 'v1',
          flags: ['truncated'],
          device: deviceRef(DEV_CORE, payload),
        }),
        credential_id: 'c-1',
        uptime_ticks: 360_000,
        description: `A linkDown trap. ${payload}`,
        reference: 'https://www.rfc-editor.org/rfc/rfc2863',
        v1: { enterprise: '1.3.6.1.4.1.9', agent_addr: '10.0.0.1', generic: 2, specific: 0 },
        varbinds: [
          { oid: '1.3.6.1.2.1.2.2.1.1.2', name: 'ifIndex', type: 'Integer32', value: '2' },
          { oid: '1.3.6.1.2.1.31.1.1.1.18.2', name: null, type: 'OctetString', value: payload },
        ],
      }),
    );
    const { app, page } = await openTraps(`/network/traps?trap=${TRAP_A}`);
    const dialog = await screen.findByTestId('ndm-trap-detail', {}, FIND);
    expect(await within(dialog).findByTestId('ndm-trap-oid', {}, FIND)).toHaveTextContent(
      '1.3.6.1.6.3.1.1.5.3',
    );
    const varbinds = within(dialog).getAllByTestId('ndm-trap-varbind');
    expect(varbinds).toHaveLength(2);
    expect(varbinds[0]).toHaveTextContent('ifIndex');
    expect(varbinds[1]).toHaveTextContent(payload);
    expect(within(dialog).getByTestId('ndm-trap-v1')).toHaveTextContent('1.3.6.1.4.1.9');
    expect(within(dialog).getByTestId('ndm-trap-description')).toHaveTextContent(payload);
    expect(dialog).toHaveTextContent(enNetwork.traps.flag.truncated);
    expect(dialog).toHaveTextContent('1h');
    expect(findInjectedMarkup(dialog)).toEqual([]);
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
    for (const element of document.querySelectorAll('[title]')) {
      expect(element.getAttribute('title')).not.toContain(payload);
    }
    fireEvent.click(within(dialog).getByTestId('ndm-trap-close'));
    await waitFor(() => {
      expect(app.url()).not.toContain('trap=');
      expect(screen.queryByTestId('ndm-trap-detail')).toBeNull();
    }, FIND);
  });

  it('T-UI-ndm-22 a trap past its retention is gone', async () => {
    answerTraps();
    stub.on(`GET /api/v1/network/traps/${TRAP_B}`, () => errorBody(404, 'not_found'));
    await openTraps(`/network/traps?trap=${TRAP_B}`);
    expect(await screen.findByTestId('ndm-trap-detail-gone', {}, FIND)).toHaveTextContent(
      enNetwork.traps.detailGone,
    );
  });
});

// ---------------------------------------------------------------------------------------------
// Profiles
// ---------------------------------------------------------------------------------------------

describe('T-UI-ndm device profiles', () => {
  it('T-UI-ndm-23 profiles: built-in and own, by origin and in use, problems and conflicts; viewers cannot reload', async () => {
    stub.on('GET /api/v1/network/profiles', () =>
      envelope(
        profilesBody({
          problems: [
            {
              file: 'broken.yaml',
              origin: 'user',
              profile: null,
              errors: ['metrics[2].symbol: OID expected'],
            },
          ],
          builtin_conflicts: ['cisco-catalyst'],
        }),
      ),
    );
    signedIn(stub);
    renderApp('/network/profiles');
    const card = await screen.findByTestId('ndm-profiles', {}, FIND);
    await waitFor(() => {
      expect(card.querySelectorAll('tr[data-name]')).toHaveLength(3);
    }, FIND);
    expect(screen.getByTestId('ndm-profiles-problems')).toHaveTextContent('broken.yaml');
    expect(screen.getByTestId('ndm-profile-problem')).toHaveTextContent(
      'metrics[2].symbol: OID expected',
    );
    expect(screen.getByTestId('ndm-profiles-conflicts')).toHaveTextContent('cisco-catalyst');
    expect(screen.queryByTestId('ndm-profiles-reload')).toBeNull();
    const origin = screen.getByTestId('ndm-profiles-origin');
    fireEvent.click(within(origin).getByRole('radio', { name: enNetwork.profiles.origin.user }));
    await waitFor(() => {
      expect(
        [...card.querySelectorAll('tr[data-name]')].map((r) => r.getAttribute('data-name')),
      ).toEqual(['local-firewall']);
    });
    fireEvent.click(within(origin).getByRole('radio', { name: enNetwork.profiles.origin.used }));
    await waitFor(() => {
      expect(card.querySelectorAll('tr[data-name]')).toHaveLength(2);
    });
  });

  it('T-UI-ndm-23 an administrator reloads the profiles and is told how many were loaded', async () => {
    stub.on('GET /api/v1/network/profiles', () => envelope(profilesBody()));
    stub.on('POST /api/v1/admin/network/profiles/reload', () => envelope(profilesBody()));
    signedIn(stub, { roles: ['admin'] });
    renderApp('/network/profiles');
    fireEvent.click(await screen.findByTestId('ndm-profiles-reload', {}, FIND));
    expect(await screen.findByTestId('ndm-profiles-reloaded', {}, FIND)).toHaveTextContent('3');
    expect(stub.calls('POST /api/v1/admin/network/profiles/reload')).toHaveLength(1);
  });
});
