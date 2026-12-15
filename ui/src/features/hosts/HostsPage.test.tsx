// SPDX-License-Identifier: Apache-2.0
//
// T-UI-600~609: the host list /hosts and one host /hosts/:entityId (docs/27 §4, ADR-0011 C-336,
// C-334): the status from the host agent, the EC2 state and status checks, the server-side search,
// source, tag and environment filters and sort in the URL and the request, the team filter, the
// open alert counts, the empty state's link to the host agent installation, one host's EC2 facts
// with its status checks and scheduled events, filesystems (the fullest first), watched processes
// with the one not running, nginx, Java instances and open alerts; collected strings render as
// text; an unknown host is not found.
// Requirements (test/README.md §5): { type: 'req', description: 'C-336' }, { type: 'req', description: 'C-334' }, { type: 'req', description: 'SEC-60' }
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
import {
  activeAlert,
  ec2Instance,
  HOST_DOWN,
  HOST_EC2,
  HOST_ROCKY,
  hostDetail,
  hostList,
  hostRow,
} from '../infra/testing/fixtures';

// The host page draws its charts with uPlot.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
// The open alerts; registered after signedIn, which answers the shell's alert panel with none.
let openAlerts: Record<string, unknown>[] = [];
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () => envelope({ results: [] }));
  openAlerts = [];
});

function signIn(roles: string[]): void {
  signedIn(stub, { roles });
  stub.on('GET /api/v1/overview/alerts', () => envelope(openAlerts));
}

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

const ROCKY = hostRow(HOST_ROCKY, 'rocky-web-1');
const EC2 = hostRow(HOST_EC2, 'ec2-batch-1', {
  sources: ['ec2', 'host_agent'],
  tags: { env: 'prod', team: 'Data' },
});
const DOWN = hostRow(HOST_DOWN, 'rocky-db-1', { status: 'down', cpu_utilization: null });

function answerList(rows: readonly Record<string, unknown>[] = [ROCKY, EC2, DOWN]): void {
  stub.on('GET /api/v1/hosts', () => envelope(hostList(rows)));
  stub.on('GET /api/v1/aws/ec2/instances', () => envelope([ec2Instance(HOST_EC2, 'ec2-batch-1')]));
}

async function openList(query = '', roles: string[] = ['viewer']) {
  signIn(roles);
  const app = renderApp(`/hosts${query}`);
  const page = await screen.findByTestId('infra-hosts-page', {}, FIND);
  return { app, page };
}

function lastHostsQuery(): URLSearchParams {
  const calls = stub.calls('GET /api/v1/hosts');
  const last = calls[calls.length - 1];
  if (last === undefined) throw new Error('no host request');
  return last.query;
}

function urlParam(url: string, key: string): string | null {
  return new URLSearchParams(url.split('?')[1] ?? '').get(key);
}

function row(entityId: string): HTMLElement {
  const found = document.querySelector<HTMLElement>(`tr[data-entity-id="${entityId}"]`);
  if (found === null) throw new Error(`host ${entityId} not shown`);
  return found;
}

describe('T-UI-600~605 host list', () => {
  it('T-UI-600 lists hosts with status, sources, figures and open alerts; problems first', async () => {
    answerList();
    openAlerts = [
      activeAlert('a-1', { host: 'rocky-db-1' }),
      activeAlert('a-2', { host: 'rocky-db-1', mountpoint: '/' }, { severity: 'warn' }),
    ];
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByTestId('infra-hosts-count')).toHaveTextContent('3 hosts');
    // The EC2 host's instance status check is impaired: the EC2 state refines the status.
    await waitFor(() => {
      expect(row(HOST_EC2)).toHaveAttribute('data-health', 'impaired');
    }, FIND);
    const rows = [...document.querySelectorAll('tr[data-entity-id]')].map((r) =>
      r.getAttribute('data-entity-id'),
    );
    expect(rows).toEqual([HOST_DOWN, HOST_EC2, HOST_ROCKY]);
    expect(within(row(HOST_DOWN)).getByTestId('infra-host-health')).toHaveTextContent(
      enInfra.host.health.down,
    );
    expect(within(row(HOST_EC2)).getByTestId('infra-sources')).toHaveTextContent('EC2');
    expect(within(row(HOST_ROCKY)).getByTestId('infra-host-link')).toHaveAttribute(
      'href',
      `/hosts/${HOST_ROCKY}`,
    );
    await waitFor(() => {
      expect(within(row(HOST_DOWN)).getByTestId('infra-alert-count')).toHaveTextContent('2');
    }, FIND);
    expect(row(HOST_ROCKY)).toHaveTextContent('42.5%');
    // The summary counts every status shown.
    const summary = screen.getAllByTestId('infra-hosts-summary-item');
    expect(summary.map((s) => s.getAttribute('data-health'))).toEqual(['down', 'impaired', 'up']);
  });

  it('T-UI-601 search, source, tag and environment go to the server and the URL; the sort too', async () => {
    answerList();
    const { app } = await openList('?env=prod');
    await waitFor(() => {
      expect(lastHostsQuery().getAll('tag')).toEqual(['env:prod']);
    }, FIND);
    fireEvent.change(screen.getByTestId('infra-hosts-search'), { target: { value: 'rocky' } });
    await waitFor(() => {
      expect(lastHostsQuery().get('q')).toBe('rocky');
    }, FIND);
    expect(app.url()).toContain('q=rocky');
    fireEvent.change(screen.getByTestId('infra-hosts-source'), { target: { value: 'ec2' } });
    await waitFor(() => {
      expect(lastHostsQuery().get('source')).toBe('ec2');
    }, FIND);
    const tag = screen.getByTestId('infra-hosts-tag');
    fireEvent.change(tag, { target: { value: 'nokey' } });
    expect(screen.getByTestId('infra-hosts-tag-invalid')).toHaveTextContent(
      enInfra.hosts.filter.tagInvalid,
    );
    fireEvent.change(tag, { target: { value: 'role:web' } });
    fireEvent.submit(tag.closest('form') as HTMLFormElement);
    await waitFor(() => {
      expect(lastHostsQuery().getAll('tag')).toEqual(['env:prod', 'role:web']);
    }, FIND);
    expect(urlParam(app.url(), 'tag')).toBe('role:web');
    fireEvent.click(screen.getByTestId('data-table-sort-cpu'));
    await waitFor(() => {
      expect(lastHostsQuery().get('sort')).toBe('cpu');
    }, FIND);
    expect(urlParam(app.url(), 'sort')).toBe('cpu:desc');
    expect(lastHostsQuery().get('limit')).toBe('500');
  });

  it('T-UI-602 the team of the URL keeps the hosts of that team only', async () => {
    answerList();
    const { page } = await openList('?team=Data');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByTestId('infra-hosts-team')).toHaveTextContent('Data');
    expect(document.querySelectorAll('tr[data-entity-id]')).toHaveLength(1);
    expect(row(HOST_EC2)).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('infra-hosts-clear'));
    await waitFor(() => {
      expect(document.querySelectorAll('tr[data-entity-id]')).toHaveLength(3);
    }, FIND);
  });

  it('T-UI-603 with no host the administrator gets the install link to the host agent tab', async () => {
    answerList([]);
    const { app, page } = await openList('', ['admin']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('infra-hosts-install-link')).toHaveAttribute(
      'href',
      '/admin/integrations?tab=hosts',
    );
    fireEvent.click(screen.getByTestId('infra-hosts-empty-install'));
    await waitFor(() => {
      expect(app.url()).toBe('/admin/integrations?tab=hosts');
    }, FIND);
  });

  it('T-UI-603 with no host a viewer gets the explanation and no install action', async () => {
    answerList([]);
    const { page } = await openList('', ['viewer']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.queryByTestId('infra-hosts-empty-install')).toBeNull();
    expect(screen.queryByTestId('infra-hosts-install-link')).toBeNull();
    expect(screen.getByTestId('infra-hosts-empty')).toHaveTextContent(
      enInfra.hosts.empty.descriptionViewer,
    );
  });

  it('T-UI-604 a filter that matches nothing says so, apart from the empty installation', async () => {
    answerList([]);
    const { page } = await openList('?q=nothing');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'none');
    }, FIND);
    expect(screen.getByTestId('infra-hosts-none')).toHaveTextContent(enInfra.hosts.none.title);
  });

  it('T-UI-605 collected host names, tags and environments render as text', async () => {
    answerList([hostRow(HOST_ROCKY, XSS, { env: XSS, tags: { env: XSS, team: XSS } })]);
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(row(HOST_ROCKY)).toHaveTextContent(XSS);
    expect(findInjectedMarkup(page.querySelector('table') ?? page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-606~609 one host', () => {
  function answerHost(
    detail: Record<string, unknown> = hostDetail(ROCKY),
    id: string = HOST_ROCKY,
  ): void {
    stub.on(`GET /api/v1/hosts/${id}`, () => envelope(detail));
  }

  async function openHost(id: string = HOST_ROCKY, query = '') {
    signIn(['viewer']);
    const app = renderApp(`/hosts/${id}${query}`);
    const page = await screen.findByTestId('infra-host-page', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    return { app, page };
  }

  it('T-UI-606 header, facts, filesystems with the fullest first, the process not running, nginx and Java instances', async () => {
    answerHost();
    openAlerts = [activeAlert('a-9', { host: 'rocky-web-1', mountpoint: '/' })];
    await openHost(HOST_ROCKY, '?from=now-6h');
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('rocky-web-1');
    expect(screen.getByTestId('infra-host-back')).toHaveAttribute('href', '/hosts?from=now-6h');
    expect(screen.getByTestId('infra-host-facts')).toHaveTextContent('Rocky Linux 9.4');
    expect(screen.getByTestId('infra-host-env')).toHaveTextContent('prod');
    expect(screen.getByTestId('infra-host-team')).toHaveTextContent('Payments');
    const mounts = [
      ...screen.getByTestId('infra-host-filesystems').querySelectorAll('tr[data-mount]'),
    ].map((r) => r.getAttribute('data-mount'));
    expect(mounts).toEqual(['/', '/data']);
    expect(screen.getByTestId('infra-process-missing')).toHaveTextContent(
      enInfra.host.process.notRunning,
    );
    expect(screen.getByTestId('infra-host-nginx')).toHaveTextContent('12 active connections');
    expect(screen.getByTestId('infra-host-instance-link')).toHaveAttribute(
      'href',
      expect.stringContaining('/apps/3/'),
    );
    await waitFor(() => {
      expect(screen.getByTestId('infra-host-alerts')).toHaveTextContent('Host down');
    }, FIND);
    expect(screen.getByTestId('infra-open-alerts-link')).toHaveAttribute(
      'href',
      '/alerts?alert=a-9',
    );
  });

  it('T-UI-607 charts ask for the host agent series of this host', async () => {
    answerHost();
    await openHost();
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/metrics/query').length).toBeGreaterThan(0);
    }, FIND);
    const body = stub.calls('POST /api/v1/metrics/query')[0]?.body as {
      queries: { name: string; filters?: Record<string, string[]> }[];
    };
    const metrics = body.queries.map((q) => q.name);
    expect(metrics).toContain('host_cpu_state_percent');
    expect(metrics).toContain('host_load_5m_per_cpu');
    expect(metrics.length).toBeLessThanOrEqual(10);
    for (const q of body.queries) {
      expect(q.filters?.host).toEqual(['rocky-web-1']);
    }
  });

  it('T-UI-608 an EC2 host shows the instance facts, the impaired status check and scheduled events', async () => {
    answerHost(
      hostDetail(EC2, { agent: null, filesystems: [], processes: [], nginx: [] }),
      HOST_EC2,
    );
    stub.on(`GET /api/v1/aws/ec2/instances/${HOST_EC2}`, () =>
      envelope(ec2Instance(HOST_EC2, 'ec2-batch-1')),
    );
    await openHost(HOST_EC2);
    const ec2 = await screen.findByTestId('infra-host-ec2', {}, FIND);
    await waitFor(() => {
      expect(within(ec2).getByTestId('infra-host-ec2-id')).toHaveTextContent('i-0abc1234def567890');
    }, FIND);
    expect(ec2).toHaveTextContent('m6i.large');
    expect(ec2).toHaveTextContent('ap-northeast-2a');
    const impaired = ec2.querySelector('[data-check="instance"]');
    expect(impaired).toHaveAttribute('data-impaired', 'true');
    expect(ec2.querySelector('[data-check="system"]')).toHaveAttribute('data-impaired', 'false');
    expect(within(ec2).getByTestId('infra-host-ec2-events')).toHaveTextContent('system-reboot');
    expect(screen.getByTestId('infra-host-facts')).toHaveTextContent(enInfra.host.noAgent);
  });

  it('T-UI-668 "View logs" opens the logs of every application and host for this host, with the range', async () => {
    answerHost();
    stub.on('POST /api/v1/logs/search', () => envelope([], { total: 0 }));
    stub.on('POST /api/v1/logs/histogram', () => envelope({ step_seconds: 60, buckets: [] }));
    stub.on('GET /api/v1/logs/facets', () =>
      envelope({
        sources: [{ value: 'nginx', count: 3 }],
        hosts: [{ entity_id: HOST_ROCKY, name: 'rocky-web-1', count: 3 }],
        files: [],
        truncated: false,
      }),
    );
    const { app } = await openHost(HOST_ROCKY, '?from=now-6h');
    const link = screen.getByTestId('infra-host-logs');
    expect(link).toHaveTextContent(enInfra.host.viewLogs);
    expect(link).toHaveAttribute('href', `/logs?from=now-6h&host=${HOST_ROCKY}`);
    fireEvent.click(link);
    await waitFor(() => {
      expect(app.url()).toBe(`/logs?from=now-6h&host=${HOST_ROCKY}`);
    }, FIND);
    await screen.findByTestId('logs-page', {}, FIND);
    await waitFor(() => {
      const body = stub.calls('POST /api/v1/logs/search').at(-1)?.body as
        { filters: Record<string, unknown> } | undefined;
      expect(body?.filters).toEqual({ host_entity_id: [HOST_ROCKY] });
    }, FIND);
  });

  it('T-UI-609 an unknown host is not found; collected names of the detail render as text', async () => {
    signIn(['viewer']);
    const app = renderApp('/hosts/123456');
    const page = await screen.findByTestId('infra-host-page', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'not_found');
    }, FIND);
    expect(screen.getByTestId('infra-host-not-found')).toHaveTextContent(
      enInfra.host.notFound.title,
    );
    app.unmount();
    answerHost(
      hostDetail(hostRow(HOST_ROCKY, XSS), {
        aliases: [XSS],
        filesystems: [
          { mountpoint: XSS, size_bytes: 1, used_bytes: 1, utilization: 99, inodes_utilization: 1 },
        ],
        processes: [{ process: XSS, count: 1, cpu_percent: 1, memory_rss_bytes: 1 }],
        nginx: [
          { endpoint: XSS, up: 0, connections_active: null, last_seen: '2026-12-13T09:00:00Z' },
        ],
        instances: [{ entity_id: '9', app_id: null, instance_id: null, name: XSS }],
      }),
    );
    const { page: detail } = await openHost();
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(XSS);
    expect(findInjectedMarkup(detail)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
