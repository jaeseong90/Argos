// SPDX-License-Identifier: Apache-2.0
//
// T-UI-698~709: the host agent on the host list and on one host (docs/27 §3.3.11~3.3.13, §4,
// ADR-0011 C-342~C-345): the list's Settings column (applied vN, pending, rejected with the host's
// reason in a hint, never, local) and the agent version with Outdated; one host's settings card
// (profile and where it comes from, wanted and applied version, last sync, the local policy, no
// capabilities on Amazon Linux 2), the agent's own health (queues with a full one marked, what it
// gave up sending, memory, uptime, not reporting), top processes by CPU or memory at a chosen time
// within the 8 days kept, the HTTP checks (no response, since more than 12 hours, no result) and
// the log sources (configured against seen, a quiet configured source marked, files in a hint).
// The sections are only on hosts with a host agent; "View logs" stays. Collected strings are text.
// Requirements (test/README.md §5): { type: 'req', description: 'C-342' }, { type: 'req', description: 'C-343' }, { type: 'req', description: 'C-344' }, { type: 'req', description: 'C-345' }, { type: 'req', description: 'SEC-60' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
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
import enInfra from '../../locales/en/infra.json';
import { toDateTimeLocalValue } from '../../utils/format';
import {
  HOST_DOWN,
  HOST_EC2,
  HOST_ROCKY,
  hostAgentHealth,
  hostChecks,
  hostDetail,
  hostList,
  hostLogSources,
  hostRow,
  hostSettings,
  hostTopProcesses,
} from '../infra/testing/fixtures';

// The host page draws its charts with uPlot.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const BASE = `/api/v1/hosts/${HOST_ROCKY}`;
const REJECTED = 'log path /srv2/x.log is outside the local policy';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () => envelope({ results: [] }));
  stub.on(`GET ${BASE}/processes`, () => envelope(hostTopProcesses(HOST_ROCKY)));
  stub.on(`GET ${BASE}/checks`, () => envelope(hostChecks(HOST_ROCKY)));
  stub.on(`GET ${BASE}/agent-health`, () => envelope(hostAgentHealth(HOST_ROCKY)));
  stub.on(`GET ${BASE}/log-sources`, () => envelope(hostLogSources(HOST_ROCKY)));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

function signIn(): void {
  signedIn(stub, { roles: ['viewer'] });
  stub.on('GET /api/v1/overview/alerts', () => envelope([]));
}

const AGENT = { agent_outdated: false, expected_version: '0.166.0', settings: hostSettings() };

function answerHost(agentPatch: Record<string, unknown> = {}, rowPatch = {}): void {
  const row = hostRow(HOST_ROCKY, 'rocky-web-1', rowPatch);
  const detail = hostDetail(row) as { agent: Record<string, unknown> | null };
  const agent = detail.agent === null ? null : { ...detail.agent, ...AGENT, ...agentPatch };
  stub.on(`GET ${BASE}`, () => envelope({ ...detail, agent }));
}

async function openHost(): Promise<HTMLElement> {
  signIn();
  renderApp(`/hosts/${HOST_ROCKY}`);
  const page = await screen.findByTestId('infra-host-page', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return page;
}

function hostListRow(entityId: string): HTMLElement {
  const found = document.querySelector<HTMLElement>(`tr[data-entity-id="${entityId}"]`);
  if (found === null) throw new Error(`host ${entityId} not shown`);
  return found;
}

describe('T-UI-698~699 host list', () => {
  function answerList(): void {
    stub.on('GET /api/v1/hosts', () =>
      envelope(
        hostList([
          hostRow(HOST_ROCKY, 'rocky-web-1', {
            agent_version: '0.166.0',
            agent_outdated: false,
            settings: hostSettings(),
          }),
          hostRow(HOST_DOWN, 'rocky-db-1', {
            agent_version: '0.150.0',
            agent_outdated: true,
            settings: hostSettings({
              desired_version: 4,
              applied_version: 3,
              sync_state: 'rejected',
              reason: REJECTED,
            }),
          }),
          hostRow(HOST_EC2, 'ec2-batch-1', {
            sources: ['ec2'],
            agent_version: null,
            agent_outdated: null,
            settings: null,
          }),
        ]),
      ),
    );
    stub.on('GET /api/v1/aws/ec2/instances', () => envelope([]));
  }

  it('T-UI-698 the Settings column says applied vN or rejected with the reason; an older agent is marked Outdated', async () => {
    answerList();
    signIn();
    renderApp('/hosts');
    await screen.findByTestId('infra-hosts-page', {}, FIND);
    await waitFor(() => {
      expect(hostListRow(HOST_DOWN)).toBeInTheDocument();
    }, FIND);
    const applied = within(hostListRow(HOST_ROCKY)).getByTestId('infra-host-settings-state');
    expect(applied).toHaveAttribute('data-state', 'applied');
    expect(applied).toHaveTextContent('v3 applied');
    expect(within(hostListRow(HOST_ROCKY)).queryByTestId('infra-host-agent-outdated')).toBeNull();
    expect(hostListRow(HOST_ROCKY)).toHaveTextContent('0.166.0');
    const down = hostListRow(HOST_DOWN);
    const rejected = within(down).getByTestId('infra-host-settings-state');
    expect(rejected).toHaveAttribute('data-state', 'rejected');
    expect(rejected).toHaveTextContent('v4 rejected');
    expect(within(down).getByTestId('infra-host-agent-outdated')).toHaveTextContent(
      enInfra.host.agentOutdated,
    );
    // The host's own reason is in the hint.
    fireEvent.mouseEnter(within(down).getByTestId('infra-host-settings-rejected'));
    expect(await screen.findByTestId('infra-host-settings-reason', {}, FIND)).toHaveTextContent(
      REJECTED,
    );
  });

  it('T-UI-699 a host without a host agent has no settings state and no agent version', async () => {
    answerList();
    signIn();
    renderApp('/hosts');
    await screen.findByTestId('infra-hosts-page', {}, FIND);
    await waitFor(() => {
      expect(hostListRow(HOST_EC2)).toBeInTheDocument();
    }, FIND);
    const ec2 = hostListRow(HOST_EC2);
    expect(within(ec2).queryByTestId('infra-host-settings-state')).toBeNull();
    expect(within(ec2).queryByTestId('infra-host-agent-outdated')).toBeNull();
  });
});

describe('T-UI-700~701 settings card', () => {
  it('T-UI-700 the settings card shows the profile and its source, wanted against applied, last sync and the local policy', async () => {
    answerHost({
      agent_outdated: true,
      agent_version: '0.150.0',
      settings: hostSettings({
        profile_source: 'token',
        desired_version: 4,
        applied_version: 3,
        sync_state: 'pending',
      }),
    });
    await openHost();
    const card = await screen.findByTestId('infra-host-settings', {}, FIND);
    expect(within(card).getByTestId('infra-host-settings-profile')).toHaveTextContent('web');
    expect(within(card).getByTestId('infra-host-settings-source')).toHaveTextContent(
      enInfra.host.settings.source.token,
    );
    expect(within(card).getByTestId('infra-host-settings-state')).toHaveAttribute(
      'data-state',
      'pending',
    );
    expect(within(card).getByTestId('infra-host-settings-state')).toHaveTextContent('v4 pending');
    expect(within(card).getByTestId('infra-host-settings-desired')).toHaveTextContent('v4');
    expect(within(card).getByTestId('infra-host-settings-applied')).toHaveTextContent('v3');
    expect(within(card).getByTestId('infra-host-settings-reported')).toHaveTextContent('v3');
    expect(within(card).getByTestId('infra-host-settings-mode')).toHaveTextContent(
      enInfra.host.settings.modeValue.remote,
    );
    expect(within(card).getByTestId('infra-host-settings-sync')).not.toHaveTextContent('—');
    const policy = within(card).getByTestId('infra-host-settings-policy');
    expect(policy.querySelector('[data-key="log_roots"]')).toHaveTextContent(
      'log_roots: /var/log,/opt',
    );
    expect(policy.querySelector('[data-key="remote_settings"]')).toHaveTextContent('on');
    expect(within(card).queryByTestId('infra-host-settings-no-caps')).toBeNull();
    expect(within(card).getByTestId('infra-host-settings-agent')).toHaveTextContent('0.150.0');
    expect(
      within(within(card).getByTestId('infra-host-settings-agent')).getByTestId(
        'infra-host-agent-outdated',
      ),
    ).toBeInTheDocument();
    // The header fact marks it too.
    expect(screen.getByTestId('infra-host-facts')).toHaveTextContent(enInfra.host.agentOutdated);
  });

  it('T-UI-701 a rejected version names the reason; Amazon Linux 2 runs without capabilities', async () => {
    answerHost({
      settings: hostSettings({
        desired_version: 5,
        applied_version: 0,
        sync_state: 'rejected',
        reason: REJECTED,
        policy: { remote_settings: 'on', caps: 'none' },
      }),
    });
    await openHost();
    const card = await screen.findByTestId('infra-host-settings', {}, FIND);
    expect(within(card).getByTestId('infra-host-settings-applied')).toHaveTextContent(
      enInfra.host.settings.appliedNone,
    );
    expect(within(card).getByTestId('infra-host-settings-rejected-detail')).toHaveTextContent(
      `${enInfra.host.settings.reason}: ${REJECTED}`,
    );
    expect(within(card).getByTestId('infra-host-settings-no-caps')).toHaveTextContent(
      enInfra.host.settings.noCaps,
    );
  });

  it('T-UI-701 a host that never synced says why and has no policy yet', async () => {
    answerHost({
      settings: hostSettings({
        profile_source: 'default',
        profile_name: 'Default',
        desired_version: 1,
        applied_version: 0,
        sync_state: 'never',
        last_sync: null,
        mode: null,
        reported_mode: null,
        reported_version: null,
        policy: {},
      }),
    });
    await openHost();
    const card = await screen.findByTestId('infra-host-settings', {}, FIND);
    expect(within(card).getByTestId('infra-host-settings-state')).toHaveTextContent(
      enInfra.host.settings.state.never,
    );
    expect(within(card).getByTestId('infra-host-settings-never')).toHaveTextContent(
      enInfra.host.settings.neverHelp,
    );
    expect(within(card).getByTestId('infra-host-settings-policy-none')).toHaveTextContent(
      enInfra.host.settings.policyNone,
    );
    expect(within(card).getByTestId('infra-host-settings-source')).toHaveTextContent(
      enInfra.host.settings.source.default,
    );
  });
});

describe('T-UI-702~706 agent health, top processes, HTTP checks, log sources', () => {
  it("T-UI-702 the agent's health: memory, uptime, what it gave up sending by signal, queues with a full one marked", async () => {
    answerHost();
    await openHost();
    const card = await screen.findByTestId('infra-host-agent-health', {}, FIND);
    await within(card).findAllByTestId('infra-host-agent-queue', {}, FIND);
    expect(within(card).queryByTestId('infra-host-agent-health-silent')).toBeNull();
    expect(within(card).getByTestId('infra-host-agent-memory')).toHaveTextContent('120');
    expect(within(card).getByTestId('infra-host-agent-uptime')).toHaveTextContent('5');
    const failed = within(card).getByTestId('infra-host-agent-send-failed');
    expect(failed.querySelector('[data-signal="logs"]')).toHaveAttribute('data-count', '12');
    expect(failed.querySelector('[data-signal="logs"]')).toHaveClass('infra-bad');
    expect(failed.querySelector('[data-signal="metrics"]')).not.toHaveClass('infra-bad');
    const queues = within(card).getAllByTestId('infra-host-agent-queue');
    const logs = queues.find((row) => row.getAttribute('data-signal') === 'logs');
    const metrics = queues.find((row) => row.getAttribute('data-signal') === 'metrics');
    if (logs === undefined || metrics === undefined) {
      throw new Error('both queues are listed');
    }
    expect(within(logs).getByTestId('infra-host-agent-queue-fill')).toHaveTextContent('90');
    expect(within(logs).getByTestId('infra-host-agent-queue-fill')).toHaveClass('infra-warn');
    expect(within(metrics).getByTestId('infra-host-agent-queue-fill')).not.toHaveClass(
      'infra-warn',
    );
  });

  it('T-UI-702a queue amounts in their unit: the log queue in bytes (not a raw byte count), the metrics queue in requests', async () => {
    answerHost();
    await openHost();
    const card = await screen.findByTestId('infra-host-agent-health', {}, FIND);
    const queues = await within(card).findAllByTestId('infra-host-agent-queue', {}, FIND);
    const size = (signal: string) =>
      within(queues.find((row) => row.getAttribute('data-signal') === signal) ?? card).getByTestId(
        'infra-host-agent-queue-size',
      );
    expect(size('logs')).toHaveTextContent('922MiB / 1GiB');
    expect(size('logs').textContent).not.toMatch(/1,073,741,824|1073741824|966,367,642/);
    expect(size('metrics')).toHaveTextContent('1 / 100');
    expect(within(card).getByTestId('infra-host-agent-memory')).toHaveTextContent('120MiB');
  });

  it('T-UI-702 an agent whose own metrics stopped says so', async () => {
    stub.on(`GET ${BASE}/agent-health`, () =>
      envelope(
        hostAgentHealth(HOST_ROCKY, {
          reporting: false,
          queues: [],
          send_failed_1h: {},
          refused_1h: {},
          memory_bytes: null,
          uptime_seconds: null,
        }),
      ),
    );
    answerHost();
    await openHost();
    expect(await screen.findByTestId('infra-host-agent-health-silent', {}, FIND)).toHaveTextContent(
      enInfra.host.agentHealth.notReporting,
    );
    expect(screen.getByTestId('infra-host-agent-memory')).toHaveTextContent('—');
  });

  it('T-UI-703 top processes by name, sorted by CPU and then by memory on request', async () => {
    answerHost();
    await openHost();
    const card = await screen.findByTestId('infra-host-top-processes', {}, FIND);
    const rows = await within(card).findAllByTestId('infra-host-top-process', {}, FIND);
    expect(rows.map((r) => r.getAttribute('data-name'))).toEqual(['java', 'nginx']);
    expect(rows[0]).toHaveTextContent('85.5');
    const first = stub.calls(`GET ${BASE}/processes`).at(-1)?.query;
    expect(first?.get('sort')).toBe('cpu');
    expect(first?.get('at')).toBeNull();
    fireEvent.click(within(card).getByTestId('infra-host-top-sort-memory'));
    await waitFor(() => {
      expect(stub.calls(`GET ${BASE}/processes`).at(-1)?.query.get('sort')).toBe('memory');
    }, FIND);
    expect(within(card).getByTestId('infra-host-top-snapshot')).toHaveTextContent(
      enInfra.host.topProcesses.snapshot,
    );
  });

  it('T-UI-704 a time within the 8 days kept asks for that snapshot; an older time is refused before a request; Now goes back', async () => {
    answerHost();
    await openHost();
    const card = await screen.findByTestId('infra-host-top-processes', {}, FIND);
    await within(card).findAllByTestId('infra-host-top-process', {}, FIND);
    expect(within(card).getByTestId('infra-host-top-now')).toBeDisabled();
    const hourAgo = toDateTimeLocalValue(Date.now() - 3_600_000);
    fireEvent.change(within(card).getByTestId('infra-host-top-at'), {
      target: { value: hourAgo },
    });
    await waitFor(() => {
      const at = stub.calls(`GET ${BASE}/processes`).at(-1)?.query.get('at');
      expect(at).not.toBeNull();
      expect(Math.abs(Date.parse(at ?? '') - (Date.now() - 3_600_000))).toBeLessThan(120_000);
    }, FIND);
    const asked = stub.calls(`GET ${BASE}/processes`).length;
    const tooOld = toDateTimeLocalValue(Date.now() - 10 * 86_400_000);
    fireEvent.change(within(card).getByTestId('infra-host-top-at'), {
      target: { value: tooOld },
    });
    expect(within(card).getByTestId('infra-host-top-at-error')).toHaveTextContent(
      'Choose a time in the last 8 days.',
    );
    await new Promise((resolve) => setTimeout(resolve, 300));
    expect(stub.calls(`GET ${BASE}/processes`)).toHaveLength(asked);
    stub.on(`GET ${BASE}/processes`, () =>
      envelope(hostTopProcesses(HOST_ROCKY, { snapshot_at: null, processes: [] })),
    );
    fireEvent.click(within(card).getByTestId('infra-host-top-now'));
    await waitFor(() => {
      expect(stub.calls(`GET ${BASE}/processes`).at(-1)?.query.get('at')).toBeNull();
    }, FIND);
    expect(within(card).queryByTestId('infra-host-top-at-error')).toBeNull();
    expect(await within(card).findByTestId('infra-host-top-empty', {}, FIND)).toHaveTextContent(
      enInfra.host.topProcesses.none,
    );
    expect(within(card).getByTestId('infra-host-top-snapshot')).toHaveTextContent(
      enInfra.host.topProcesses.noSnapshot,
    );
  });

  it('T-UI-705 HTTP checks: up and down, no response, since more than 12 hours, no result when stale', async () => {
    stub.on(`GET ${BASE}/checks`, () =>
      envelope(
        hostChecks(HOST_ROCKY, {
          checks: [
            ...((hostChecks(HOST_ROCKY) as { checks: unknown[] }).checks as Record<
              string,
              unknown
            >[]),
            {
              name: 'stable',
              up: true,
              status: 204,
              duration_ms: 3,
              last_at: '2026-12-13T09:59:00.000Z',
              since: '2026-12-12T22:00:00.000Z',
              since_window_start: true,
              stale: false,
            },
            {
              name: 'gone',
              up: true,
              status: 200,
              duration_ms: 5,
              last_at: '2026-12-13T09:40:00.000Z',
              since: '2026-12-13T09:00:00.000Z',
              since_window_start: false,
              stale: true,
            },
          ],
        }),
      ),
    );
    answerHost();
    await openHost();
    const card = await screen.findByTestId('infra-host-checks', {}, FIND);
    const rows = await within(card).findAllByTestId('infra-host-check', {}, FIND);
    const byName = new Map(rows.map((r) => [r.getAttribute('data-name'), r]));
    expect(byName.get('health')).toHaveAttribute('data-state', 'up');
    expect(byName.get('health')).toHaveTextContent('200');
    const payment = byName.get('payment') as HTMLElement;
    expect(payment).toHaveAttribute('data-state', 'down');
    expect(within(payment).getByTestId('infra-host-check-state')).toHaveTextContent(
      enInfra.host.checks.stateValue.down,
    );
    expect(payment).toHaveTextContent(enInfra.host.checks.noResponse);
    expect(
      within(byName.get('stable') as HTMLElement).getByTestId('infra-host-check-since'),
    ).toHaveTextContent(enInfra.host.checks.sinceWindow);
    expect(byName.get('gone')).toHaveAttribute('data-state', 'stale');
    expect(byName.get('gone')).toHaveTextContent(enInfra.host.checks.stateValue.stale);
  });

  it('T-UI-706 log sources: configured against seen, a quiet configured source marked and counted, files in a hint', async () => {
    stub.on(`GET ${BASE}/log-sources`, () => {
      const base = hostLogSources(HOST_ROCKY) as { sources: Record<string, unknown>[] };
      return envelope(
        hostLogSources(HOST_ROCKY, {
          truncated: true,
          sources: [
            ...base.sources,
            {
              source: 'legacy',
              pattern: null,
              option: 'unconfigured',
              state: 'silent',
              last_line: '2026-12-13T05:00:00.000Z',
              lines_1h: 0,
              lines_24h: 40,
              files: [],
            },
          ],
        }),
      );
    });
    answerHost();
    await openHost();
    const card = await screen.findByTestId('infra-host-log-sources', {}, FIND);
    const rows = await within(card).findAllByTestId('infra-host-log-source', {}, FIND);
    const app = rows.find((r) => r.getAttribute('data-option') === 'log') as HTMLElement;
    expect(app).toHaveAttribute('data-quiet', 'false');
    expect(app).toHaveTextContent(enInfra.host.logSources.optionValue.log);
    expect(app).toHaveTextContent('1,200');
    const nginx = rows.find(
      (r) => r.getAttribute('data-option') === 'nginx_access_log',
    ) as HTMLElement;
    expect(nginx).toHaveAttribute('data-state', 'silent');
    expect(nginx).toHaveAttribute('data-quiet', 'true');
    const journal = rows.find((r) => r.getAttribute('data-option') === 'journald') as HTMLElement;
    expect(journal).toHaveAttribute('data-state', 'not_seen');
    expect(journal).toHaveAttribute('data-quiet', 'true');
    expect(within(journal).getByTestId('infra-host-log-source-state')).toHaveTextContent(
      enInfra.host.logSources.stateValue.not_seen,
    );
    // Seen but not configured: shown, not counted as quiet.
    const legacy = rows.find(
      (r) => r.getAttribute('data-option') === 'unconfigured',
    ) as HTMLElement;
    expect(legacy).toHaveAttribute('data-quiet', 'false');
    expect(legacy).toHaveTextContent(enInfra.host.logSources.optionValue.unconfigured);
    expect(within(card).getByTestId('infra-host-log-sources-silent')).toHaveTextContent(
      '2 configured sources send nothing now',
    );
    expect(within(card).getByTestId('infra-host-log-sources-truncated')).toHaveTextContent(
      enInfra.host.logSources.truncated,
    );
    const files = within(app).getByTestId('infra-host-log-source-files');
    expect(files).toHaveTextContent('1 file');
    fireEvent.mouseEnter(files);
    expect(await screen.findByText('/var/log/app/a.log', {}, FIND)).toBeInTheDocument();
  });
});

describe('T-UI-707~709 placement and text only', () => {
  it('T-UI-707 the host agent sections are only on a host with a host agent; nothing is asked otherwise', async () => {
    const row = hostRow(HOST_ROCKY, 'ec2-only', { sources: ['ec2'] });
    stub.on(`GET ${BASE}`, () => envelope(hostDetail(row, { agent: null, processes: [] })));
    await openHost();
    expect(screen.queryByTestId('infra-host-settings')).toBeNull();
    expect(screen.queryByTestId('infra-host-agent-health')).toBeNull();
    expect(screen.queryByTestId('infra-host-top-processes')).toBeNull();
    expect(screen.queryByTestId('infra-host-checks')).toBeNull();
    expect(screen.queryByTestId('infra-host-log-sources')).toBeNull();
    expect(stub.calls(`GET ${BASE}/processes`)).toHaveLength(0);
    expect(stub.calls(`GET ${BASE}/agent-health`)).toHaveLength(0);
    expect(stub.calls(`GET ${BASE}/checks`)).toHaveLength(0);
    expect(stub.calls(`GET ${BASE}/log-sources`)).toHaveLength(0);
  });

  it('T-UI-708 a host agent host shows the five sections after its processes and keeps "View logs"', async () => {
    answerHost();
    const page = await openHost();
    await screen.findByTestId('infra-host-log-sources', {}, FIND);
    const order = [
      'infra-host-settings',
      'infra-host-agent-health',
      'infra-host-top-processes',
      'infra-host-checks',
      'infra-host-log-sources',
    ].map((id) => screen.getByTestId(id));
    for (let i = 1; i < order.length; i += 1) {
      const before = order[i - 1] as HTMLElement;
      const after = order[i] as HTMLElement;
      expect(before.compareDocumentPosition(after) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    }
    expect(within(page).getByTestId('infra-host-logs')).toHaveTextContent(enInfra.host.viewLogs);
    expect(within(page).getByTestId('infra-host-logs')).toHaveAttribute(
      'href',
      expect.stringContaining('/logs'),
    );
  });

  it('T-UI-709 collected names on the host agent sections render as text', async () => {
    answerHost({
      agent_version: XSS,
      settings: hostSettings({
        profile_name: XSS,
        sync_state: 'rejected',
        reason: XSS,
        sync_version: XSS,
        policy: { log_roots: XSS, [XSS]: 'on' },
      }),
    });
    stub.on(`GET ${BASE}/processes`, () =>
      envelope(
        hostTopProcesses(HOST_ROCKY, {
          processes: [{ name: XSS, processes: 1, cpu_percent: 1, rss_bytes: 1 }],
        }),
      ),
    );
    stub.on(`GET ${BASE}/checks`, () =>
      envelope(
        hostChecks(HOST_ROCKY, {
          checks: [
            {
              name: XSS,
              up: true,
              status: 200,
              duration_ms: 1,
              last_at: '2026-12-13T09:59:00.000Z',
              since: '2026-12-13T09:00:00.000Z',
              since_window_start: false,
              stale: false,
            },
          ],
        }),
      ),
    );
    stub.on(`GET ${BASE}/agent-health`, () =>
      envelope(
        hostAgentHealth(HOST_ROCKY, {
          queues: [{ exporter: XSS, signal: XSS, size: 1, capacity: 10, percent: 10 }],
          send_failed_1h: { [XSS]: 1 },
        }),
      ),
    );
    stub.on(`GET ${BASE}/log-sources`, () =>
      envelope(
        hostLogSources(HOST_ROCKY, {
          sources: [
            {
              source: XSS,
              pattern: XSS,
              option: XSS,
              state: XSS,
              last_line: null,
              lines_1h: 0,
              lines_24h: 0,
              files: [{ file: XSS, last_line: null, lines_1h: 0, lines_24h: 0 }],
            },
          ],
        }),
      ),
    );
    await openHost();
    for (const id of [
      'infra-host-settings',
      'infra-host-agent-health',
      'infra-host-top-processes',
      'infra-host-checks',
      'infra-host-log-sources',
    ]) {
      const card = await screen.findByTestId(id, {}, FIND);
      await waitFor(() => {
        expect(card).toHaveTextContent(XSS);
      }, FIND);
      expect(findInjectedMarkup(card)).toEqual([]);
    }
    fireEvent.mouseEnter(screen.getByTestId('infra-host-log-source-files'));
    const tip = await waitFor(() => {
      const found = document.querySelector<HTMLElement>('.infra-host-agent-files');
      if (found === null) throw new Error('no file hint');
      return found;
    }, FIND);
    expect(tip).toHaveTextContent(XSS);
    expect(findInjectedMarkup(tip)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
