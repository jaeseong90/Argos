// SPDX-License-Identifier: Apache-2.0
//
// T-UI-660~666 (docs/15 §9.18, docs/23 §5, ADR-0011 C-340): the logs of every application and host
// `/logs` ask the global API (`/api/v1/logs/*`, never an application's path) and show each line's
// source and where it comes from; the source, host and file filters come from the range's facets,
// live in the URL and reach the request; a host deep link (`?host=`) names its host; the detail of
// a host agent line shows the source, the host (a link to its page), the file and the parsed nginx
// fields as a key/value list in a fixed order, text only; an application's screen keeps its own
// path and filters and links to the global screen with them. Collected strings are text.
// Requirements (test/README.md §5): { type: 'req', description: 'C-340' }, { type: 'req', description: 'F-S13' }
import { QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import { appBody } from '../../../test/renderApp';
import { logRequest } from '../../api/logs';
import { createQueryClient } from '../../api/queryClient';
import { untrusted } from '../../api/untrusted';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';
import enLogs from '../../locales/en/logs.json';
import { useAuthStore } from '../../state/authStore';
import { CommonQ, GlobalLogsQ, LogsQ, parseUrl } from '../../state/urlState';

import { appLogsAroundHref, globalLogsHref, hostLogsHref } from './links';
import { ATTRIBUTE_ORDER, orderedAttributes } from './LogList';
import { GlobalLogsPage, LogsPage } from './LogsPage';

export const REQ = { type: 'req', description: 'C-340' };

const FIND = { timeout: 5000 };
const SEARCH = 'POST /api/v1/logs/search';
const HISTOGRAM = 'POST /api/v1/logs/histogram';
const FACETS = 'GET /api/v1/logs/facets';
const EXPORT = 'POST /api/v1/logs/export';
const APP_SEARCH = 'POST /api/v1/apps/3/logs/search';
const RANGE = 'from=2026-12-14T08:00:00.000Z&to=2026-12-14T10:00:00.000Z';
const HOST = '7001';
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

let stub: ApiStub;

/** A Java agent line of application 3. */
function javaRow(overrides: Record<string, unknown> = {}) {
  return {
    ts: '2026-12-14T09:00:00.123Z',
    app_id: 3,
    env: 'prod',
    instance_id: 31,
    instance: 'billing-1',
    level: 'ERROR',
    logger: 'com.shop.BillingService',
    thread: 'http-nio-8080-exec-1',
    message: 'charge failed',
    tx_id: '123456789012345678',
    trace_id: null,
    exception_class: null,
    stack: null,
    truncated: false,
    mdc: {},
    source: 'java',
    host_entity_id: null,
    host: null,
    file: null,
    attributes: {},
    ...overrides,
  };
}

/** An nginx access line of host 7001 (app_id 0, instance_id 0, no thread or transaction). */
function nginxRow(overrides: Record<string, unknown> = {}) {
  return {
    ts: '2026-12-14T09:00:01.000Z',
    app_id: 0,
    env: 'prod',
    instance_id: 0,
    instance: null,
    level: 'WARN',
    logger: 'nginx',
    thread: '',
    message: '10.0.0.9 - - "GET /api/orders HTTP/1.1" 502 157',
    tx_id: null,
    trace_id: null,
    exception_class: null,
    stack: null,
    truncated: false,
    mdc: {},
    source: 'nginx',
    host_entity_id: HOST,
    host: 'rocky-web-1',
    file: '/var/log/nginx/access.log',
    attributes: {
      'network.client.ip': '10.0.0.9',
      'http.user_agent': 'curl/8.5',
      'nginx.upstream_failure': 'timeout',
      'http.status': '502',
      'http.path': '/api/orders',
      'nginx.request_time': '30.001',
      'http.method': 'GET',
      'nginx.upstream_addr': '10.0.1.5:8080',
      'nginx.upstream_status': '504',
      'zz.custom': 'z',
    },
    ...overrides,
  };
}

function facets(overrides: Record<string, unknown> = {}) {
  return {
    sources: [
      { value: 'java', count: 120 },
      { value: 'nginx', count: 80 },
      { value: 'nginx_error', count: 4 },
      { value: 'payments', count: 2 },
    ],
    hosts: [
      { entity_id: HOST, name: 'rocky-web-1', count: 84 },
      { entity_id: '7003', name: 'rocky-db-1', count: 2 },
    ],
    files: [{ value: '/var/log/nginx/access.log', count: 80 }],
    truncated: false,
    ...overrides,
  };
}

function signIn(): void {
  useAuthStore.setState({
    status: 'authenticated',
    role: 'viewer',
    permissions: [],
    user: { id: '7f000000-0000-4000-8000-000000000002', username: 'viewer' },
  });
}

function renderLogs(path = `/logs?${RANGE}`) {
  installDomStubs();
  signIn();
  const router = createMemoryRouter(
    [
      { path: '/logs', element: <GlobalLogsPage />, handle: { urlSchema: GlobalLogsQ } },
      { path: '/apps/:appId/logs', element: <LogsPage />, handle: { urlSchema: LogsQ } },
      {
        path: '/hosts/:entityId',
        element: <p data-testid="host-stub" />,
        handle: { urlSchema: CommonQ },
      },
    ],
    { initialEntries: [path] },
  );
  render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={createQueryClient()}>
        <RouterProvider router={router} />
      </QueryClientProvider>
    </I18nextProvider>,
  );
  return router;
}

function lastFilters(route = SEARCH): Record<string, unknown> {
  const body = stub.calls(route).at(-1)?.body as { filters?: Record<string, unknown> } | undefined;
  return body?.filters ?? {};
}

function openSelect(testId: string): void {
  fireEvent.mouseDown(within(screen.getByTestId(testId)).getByRole('combobox'));
}

beforeEach(() => {
  stub = installApiStub();
  stub.on('GET /api/v1/apps', () => envelope([appBody(3, 'billing', 'prod')]));
  stub.on(SEARCH, () => envelope([nginxRow(), javaRow()], { total: 2 }));
  stub.on(HISTOGRAM, () =>
    envelope({
      step_seconds: 120,
      buckets: [{ ts: '2026-12-14T09:00:00Z', error: 1, warn: 1, info: 0 }],
    }),
  );
  stub.on(FACETS, () => envelope(facets()));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

describe('T-UI-660 the logs of every application and host', () => {
  it('T-UI-660 asks the global API for the range and shows each line with its source and origin', async () => {
    renderLogs();
    const rows = await screen.findAllByTestId('log-row', {}, FIND);
    expect(rows).toHaveLength(2);
    expect(screen.getByTestId('logs-page')).toHaveAttribute('data-scope', 'global');
    expect(screen.getByTestId('logs-header')).toHaveTextContent(enLogs.page.globalTitle);
    const body = stub.calls(SEARCH)[0]?.body as { from: string; to: string; filters: object };
    expect(body.from).toBe('2026-12-14T08:00:00.000Z');
    expect(body.to).toBe('2026-12-14T10:00:00.000Z');
    expect(body.filters).toEqual({});
    expect(stub.calls(HISTOGRAM)).toHaveLength(1);
    // The facets of the same range give the filter choices.
    const facetQuery = stub.calls(FACETS)[0]?.query;
    expect(facetQuery?.get('from')).toBe('2026-12-14T08:00:00.000Z');
    expect(facetQuery?.get('to')).toBe('2026-12-14T10:00:00.000Z');
    // No application path is asked on the global screen.
    expect(stub.requests.some((r) => r.path.startsWith('/api/v1/apps/3/logs'))).toBe(false);
    // The host line names its source and host, the Java line its source and application.
    const [host, java] = rows;
    expect(within(host as HTMLElement).getByTestId('log-row-source')).toHaveTextContent(
      enLogs.source.nginx,
    );
    expect(within(host as HTMLElement).getByTestId('log-row-where')).toHaveTextContent(
      'rocky-web-1',
    );
    await waitFor(() => {
      expect(within(java as HTMLElement).getByTestId('log-row-where')).toHaveTextContent('billing');
    }, FIND);
    expect(within(java as HTMLElement).getByTestId('log-row-source')).toHaveTextContent(
      enLogs.source.java,
    );
    expect(host).toHaveAttribute('data-host-line', 'true');
    expect(java).toHaveAttribute('data-host-line', 'false');
    // The instance select is the application screen's; here source, host and file are offered.
    expect(screen.queryByTestId('logs-instance')).toBeNull();
    expect(screen.getByTestId('logs-source')).toBeInTheDocument();
    expect(screen.getByTestId('logs-host')).toBeInTheDocument();
    expect(screen.getByTestId('logs-file')).toBeInTheDocument();
  });

  it('T-UI-660 the CSV export asks the global export with the same filters', async () => {
    stub.on(EXPORT, () => new Response('ts,level\n', { headers: { 'Content-Type': 'text/csv' } }));
    renderLogs(`/logs?${RANGE}&source=nginx&host=${HOST}`);
    await screen.findAllByTestId('log-row', {}, FIND);
    fireEvent.click(screen.getByTestId('logs-export'));
    await waitFor(() => {
      expect(stub.calls(EXPORT)).toHaveLength(1);
    }, FIND);
    expect(lastFilters(EXPORT)).toEqual({ source: ['nginx'], host_entity_id: [HOST] });
  });
});

describe('T-UI-661 source, host and file filters', () => {
  it('T-UI-661 the choices come from the facets with their lines; a choice writes the URL and the request', async () => {
    const router = renderLogs();
    await screen.findAllByTestId('log-row', {}, FIND);
    await waitFor(() => {
      expect(stub.calls(FACETS)).toHaveLength(1);
    }, FIND);
    openSelect('logs-source');
    const nginx = await screen.findByTestId('logs-source-option-nginx', {}, FIND);
    expect(nginx).toHaveTextContent(enLogs.source.nginx);
    expect(nginx).toHaveTextContent('80');
    expect(screen.getByTestId('logs-source-option-nginx_error')).toHaveTextContent(
      enLogs.source.nginx_error,
    );
    // A `--log` name is shown as it is (collected text), under a test id that does not carry it.
    expect(screen.getByTestId('logs-source-option-custom-3')).toHaveTextContent('payments');
    fireEvent.click(nginx);
    await waitFor(() => {
      expect(new URLSearchParams(router.state.location.search).get('source')).toBe('nginx');
    }, FIND);
    await waitFor(() => {
      expect(lastFilters()).toEqual({ source: ['nginx'] });
    }, FIND);

    openSelect('logs-host');
    fireEvent.click(await screen.findByTestId(`logs-host-option-${HOST}`, {}, FIND));
    await waitFor(() => {
      expect(new URLSearchParams(router.state.location.search).get('host')).toBe(HOST);
    }, FIND);
    await waitFor(() => {
      expect(lastFilters()).toEqual({ source: ['nginx'], host_entity_id: [HOST] });
    }, FIND);

    // The file prefix is a text field: applied with the search button.
    fireEvent.change(screen.getByTestId('logs-file'), {
      target: { value: ' /var/log/nginx/ ' },
    });
    fireEvent.click(screen.getByTestId('logs-apply'));
    await waitFor(() => {
      expect(lastFilters()).toEqual({
        source: ['nginx'],
        host_entity_id: [HOST],
        file: '/var/log/nginx/',
      });
    }, FIND);
    expect(new URLSearchParams(router.state.location.search).get('file')).toBe('/var/log/nginx/');

    // Clear drops every filter of the screen.
    fireEvent.click(screen.getByTestId('logs-clear'));
    await waitFor(() => {
      expect(lastFilters()).toEqual({});
    }, FIND);
    const params = new URLSearchParams(router.state.location.search);
    expect(params.get('source')).toBeNull();
    expect(params.get('host')).toBeNull();
    expect(params.get('file')).toBeNull();
  });

  it('T-UI-661 says when the choices come from the busiest part of the range only', async () => {
    stub.on(FACETS, () => envelope(facets({ truncated: true })));
    renderLogs();
    expect(await screen.findByTestId('logs-facets-truncated', {}, FIND)).toHaveTextContent(
      enLogs.filters.facetsTruncated,
    );
  });

  it('T-UI-661 URL values that the API would refuse are dropped, valid ones kept', () => {
    const bad = parseUrl(GlobalLogsQ, '?source=Nginx%3Cx%3E&host=abc&file=' + 'a'.repeat(300));
    expect(bad.state.source).toBeUndefined();
    expect(bad.state.host).toBeUndefined();
    expect(bad.state.file).toBeUndefined();
    const ok = parseUrl(GlobalLogsQ, `?source=nginx_error&host=${HOST}&file=%2Fvar%2Flog%2F`);
    expect(ok.state.source).toBe('nginx_error');
    expect(ok.state.host).toBe(HOST);
    expect(ok.state.file).toBe('/var/log/');
  });
});

describe('T-UI-662 a deep link to one host', () => {
  it('T-UI-662 `?host=` asks for the host and names it from the facets', async () => {
    renderLogs(`/logs?${RANGE}&host=${HOST}`);
    await screen.findAllByTestId('log-row', {}, FIND);
    expect(lastFilters()).toEqual({ host_entity_id: [HOST] });
    await waitFor(() => {
      expect(screen.getByTestId('logs-host')).toHaveTextContent('rocky-web-1');
    }, FIND);
  });

  it('T-UI-662 a host without lines in the range is named from its host record', async () => {
    stub.on('GET /api/v1/hosts/7009', () =>
      envelope({ host: { entity_id: '7009', name: 'rocky-quiet-1' } }),
    );
    renderLogs(`/logs?${RANGE}&host=7009`);
    await waitFor(() => {
      expect(screen.getByTestId('logs-host')).toHaveTextContent('rocky-quiet-1');
    }, FIND);
    expect(lastFilters()).toEqual({ host_entity_id: ['7009'] });
  });

  it('T-UI-662 the link helpers carry the range and set the host or the time around a line', () => {
    const href = hostLogsHref(HOST, { time: { kind: 'relative', range: '6h' } });
    const url = new URL(href, 'http://x');
    expect(url.pathname).toBe('/logs');
    expect(url.searchParams.get('host')).toBe(HOST);
    expect(url.searchParams.get('from')).toBe('now-6h');
    const filtered = new URL(
      globalLogsHref({}, { levels: 'ERROR', q: untrusted('timeout') }),
      'http://x',
    );
    expect(filtered.searchParams.get('levels')).toBe('ERROR');
    expect(filtered.searchParams.get('q')).toBe('timeout');
    const around = new URL(appLogsAroundHref(3, '2026-12-14T09:00:00.000Z'), 'http://x');
    expect(around.pathname).toBe('/apps/3/logs');
    expect(around.searchParams.get('from')).toBe('2026-12-14T08:55:00.000Z');
    expect(around.searchParams.get('to')).toBe('2026-12-14T09:05:00.000Z');
  });
});

describe('T-UI-663 the detail of a host agent line', () => {
  it('T-UI-663 shows the source, the host link, the file and the parsed fields in order', async () => {
    const router = renderLogs();
    const [hostRow] = await screen.findAllByTestId('log-row', {}, FIND);
    fireEvent.click(within(hostRow as HTMLElement).getByTestId('log-row-toggle'));
    const detail = within(hostRow as HTMLElement).getByTestId('log-detail');
    expect(within(detail).getByTestId('log-detail-source')).toHaveTextContent(enLogs.source.nginx);
    expect(within(detail).getByTestId('log-detail-file')).toHaveTextContent(
      '/var/log/nginx/access.log',
    );
    const attributes = within(detail).getAllByTestId('log-detail-attribute');
    expect(attributes.map((a) => a.querySelector('dt')?.textContent)).toEqual([
      'http.method',
      'http.path',
      'http.status',
      'nginx.request_time',
      'nginx.upstream_addr',
      'nginx.upstream_status',
      'nginx.upstream_failure',
      'network.client.ip',
      'http.user_agent',
      'zz.custom',
    ]);
    expect(attributes.map((a) => a.querySelector('dd')?.textContent)).toEqual([
      'GET',
      '/api/orders',
      '502',
      '30.001',
      '10.0.1.5:8080',
      '504',
      'timeout',
      '10.0.0.9',
      'curl/8.5',
      'z',
    ]);
    // A host line has no thread, instance or transaction to show.
    expect(detail).not.toHaveTextContent(enLogs.detail.thread);
    expect(detail).not.toHaveTextContent(enLogs.detail.instance);
    expect(within(detail).queryByTestId('log-detail-transaction')).toBeNull();
    const link = within(detail).getByTestId('log-detail-host');
    expect(link).toHaveTextContent('rocky-web-1');
    expect(link).toHaveAttribute('href', `/hosts/${HOST}`);
    fireEvent.click(link);
    await waitFor(() => {
      expect(router.state.location.pathname).toBe(`/hosts/${HOST}`);
    }, FIND);
  });

  it('T-UI-663 a Java line on the global screen links to its application logs around the line', async () => {
    renderLogs();
    const rows = await screen.findAllByTestId('log-row', {}, FIND);
    const java = rows[1] as HTMLElement;
    fireEvent.click(within(java).getByTestId('log-row-toggle'));
    const detail = within(java).getByTestId('log-detail');
    expect(within(detail).queryByTestId('log-detail-source')).toBeNull();
    expect(within(detail).queryByTestId('log-detail-host')).toBeNull();
    expect(within(detail).queryByTestId('log-detail-attributes')).toBeNull();
    expect(detail).toHaveTextContent(enLogs.detail.thread);
    const app = within(detail).getByTestId('log-detail-app-logs');
    expect(app.getAttribute('href')).toContain('/apps/3/logs?');
    expect(app.getAttribute('href')).toContain('from=2026-12-14T08:55:00.123Z');
    expect(app.getAttribute('href')).toContain('to=2026-12-14T09:05:00.123Z');
  });

  it('T-UI-663 known fields come first in the fixed order, the rest by name', () => {
    expect(ATTRIBUTE_ORDER.slice(0, 3)).toEqual(['http.method', 'http.path', 'http.status']);
    const ordered = orderedAttributes({
      b: untrusted('2'),
      a: untrusted('1'),
      'http.status': untrusted('200'),
      'journald.unit': untrusted('sshd.service'),
    });
    expect(ordered.map(([key]) => String(key))).toEqual(['http.status', 'journald.unit', 'a', 'b']);
  });
});

describe('T-UI-664 collected strings of host lines are text', () => {
  it('T-UI-664 host, file, source names and parsed fields render as text (XSS seeds inert)', async () => {
    stub.on(SEARCH, () =>
      envelope(
        XSS_PAYLOADS.map((payload, i) =>
          nginxRow({
            ts: `2026-12-14T09:00:0${String(i % 10)}.000Z`,
            host: payload,
            file: payload,
            source: 'payments',
            message: payload,
            attributes: { [payload]: payload, 'http.path': payload },
          }),
        ),
        { total: XSS_PAYLOADS.length },
      ),
    );
    stub.on(FACETS, () =>
      envelope(
        facets({
          sources: [{ value: XSS, count: 1 }],
          hosts: [{ entity_id: HOST, name: XSS, count: 1 }],
          files: [{ value: XSS, count: 1 }],
        }),
      ),
    );
    renderLogs();
    const toggles = await screen.findAllByTestId('log-row-toggle', {}, FIND);
    for (const toggle of toggles) {
      fireEvent.click(toggle);
    }
    openSelect('logs-source');
    openSelect('logs-host');
    const page = screen.getByTestId('logs-page');
    expect(page).toHaveTextContent(XSS);
    // The filter bar is the screen's own <form>; any other form would be injected markup.
    expect(document.querySelectorAll('form')).toHaveLength(1);
    expect(screen.getByTestId('logs-filters').tagName).toBe('FORM');
    expect(findInjectedMarkup(document.body).filter((f) => f !== 'element <form>')).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-665 an application screen keeps its own path and links to every application and host', () => {
  it('T-UI-665 `/apps/3/logs` asks the application path, offers the instance and links to `/logs` with its filters', async () => {
    stub.on(APP_SEARCH, () => envelope([javaRow()], { total: 1 }));
    stub.on('POST /api/v1/apps/3/logs/histogram', () =>
      envelope({ step_seconds: 120, buckets: [] }),
    );
    stub.on('GET /api/v1/apps/3/instances', () => envelope([]));
    const router = renderLogs(`/apps/3/logs?${RANGE}&levels=ERROR&q=timeout`);
    await screen.findAllByTestId('log-row', {}, FIND);
    expect(screen.getByTestId('logs-page')).toHaveAttribute('data-scope', 'app');
    expect(stub.calls(SEARCH)).toHaveLength(0);
    expect(stub.calls(FACETS)).toHaveLength(0);
    expect(lastFilters(APP_SEARCH)).toEqual({ level: ['ERROR'], q: 'timeout', match: 'token' });
    expect(screen.getByTestId('logs-instance')).toBeInTheDocument();
    expect(screen.queryByTestId('logs-source')).toBeNull();
    expect(screen.queryByTestId('logs-host')).toBeNull();
    // The rows keep the application screen's columns (no source or origin column).
    expect(screen.queryByTestId('log-row-origin')).toBeNull();
    const link = screen.getByTestId('logs-open-global');
    const url = new URL(link.getAttribute('href') ?? '', 'http://x');
    expect(url.pathname).toBe('/logs');
    expect(url.searchParams.get('levels')).toBe('ERROR');
    expect(url.searchParams.get('q')).toBe('timeout');
    expect(url.searchParams.get('from')).toBe('2026-12-14T08:00:00.000Z');
    fireEvent.click(link);
    await waitFor(() => {
      expect(router.state.location.pathname).toBe('/logs');
    }, FIND);
    await waitFor(() => {
      expect(lastFilters()).toEqual({ level: ['ERROR'], q: 'timeout', match: 'token' });
    }, FIND);
  });
});

describe('T-UI-666 the request of the conditions', () => {
  it('T-UI-666 the global request carries source, host and file; an application request never a host', () => {
    const common = { from: 0, to: 60_000 };
    expect(
      logRequest({
        ...common,
        appId: null,
        sources: ['nginx'],
        hostEntityIds: [HOST],
        file: ' /var/log/ ',
      }).filters,
    ).toEqual({ source: ['nginx'], host_entity_id: [HOST], file: '/var/log/' });
    // The application path refuses host_entity_id with 400: it is never sent there.
    expect(
      logRequest({ ...common, appId: 3, sources: ['java'], hostEntityIds: [HOST] }).filters,
    ).toEqual({ source: ['java'] });
    expect(logRequest({ ...common, appId: null, sources: [], file: '   ' }).filters).toEqual({});
  });
});
