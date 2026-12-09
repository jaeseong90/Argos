// SPDX-License-Identifier: Apache-2.0
//
// Administration > Database monitoring (ADR-0011 C-295 (4), SEC-100): the list with status and
// reason, the empty and error states with the drivers panel independent of the list, the add form
// per vendor (Oracle service, Aurora only for PostgreSQL and MySQL, native encryption only for
// Oracle, AWS fields), the connection test with steps, server version and driver support, the
// password write-only (never in a request after the drawer closed, never in the DOM after
// closing), the server's field errors, delete with the name typed again, collected text as text.
import { QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { requestBody, type TargetInput } from '../../../api/admin/integrations';
import { createQueryClient } from '../../../api/queryClient';
import { installDomStubs } from '../../../components/testing/dom';
import { createI18n } from '../../../i18n';
import { useAuthStore } from '../../../state/authStore';
import { CommonQ } from '../../../state/urlState';

import { AdminIntegrationsPage } from './AdminIntegrationsPage';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-100' };

const FIND = { timeout: 5000 };
const ID = '11111111-1111-4111-8111-111111111111';
const PASSWORD = 'S3cret-pass-ARGOS_SEED';

let stub: ApiStub;

function target(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    target_id: ID,
    name: 'orders-db',
    vendor: 'postgresql',
    variant: 'self_hosted',
    host: 'db1.example.com',
    port: 5432,
    oracle_service: null,
    database: null,
    username: 'argos_mon',
    password_set: true,
    tls_mode: 'verify_full',
    ca_bundle: null,
    driver: 'auto',
    driver_in_use: 'shipped',
    driver_version: '42.7.14',
    driver_support: 'supported',
    aws_region: null,
    cluster_identifier: null,
    cluster_endpoint: null,
    reader_endpoint: null,
    items: [
      { id: 'connection', enabled: true, interval_seconds: null, effective_interval_seconds: 60 },
    ],
    enabled: true,
    entity_id: '1234567890123',
    identity_key: 'postgresql://db1.example.com:5432',
    cluster_entity_id: null,
    server_version: '16.4',
    server_version_text: 'PostgreSQL 16.4',
    status: {
      state: 'connected',
      overall: 'ok',
      reason: null,
      hint: null,
      connected_since: '2026-12-07T00:00:00.000Z',
      last_check_at: '2026-12-07T00:01:00.000Z',
      next_check_at: '2026-12-07T00:02:00.000Z',
      consecutive_failures: 0,
    },
    warnings: [],
    created_at: '2026-12-07T00:00:00.000Z',
    created_by: 'admin',
    updated_at: '2026-12-07T00:00:00.000Z',
    updated_by: 'admin',
    ...overrides,
  };
}

const DRIVERS = {
  directory: '/data/drivers',
  directory_state: 'ok',
  scanned_at: '2026-12-07T00:00:00.000Z',
  vendors: [
    {
      vendor: 'postgresql',
      shipped: true,
      candidates: [
        {
          id: 'shipped',
          source: 'shipped',
          driver_class: 'org.postgresql.Driver',
          version: '42.7.14',
          supported_servers: '8.4+',
          jar: null,
          helpers: [],
          usable: true,
          reason: null,
          detail: null,
          used_by: [{ target_id: ID, name: 'orders-db' }],
        },
      ],
    },
    {
      vendor: 'oracle',
      shipped: false,
      candidates: [
        {
          id: 'ojdbc8-19.21.0.0.jar',
          source: 'directory',
          driver_class: 'oracle.jdbc.OracleDriver',
          version: '19.21.0.0.0',
          supported_servers: '11.2+',
          jar: {
            file: 'ojdbc8-19.21.0.0.jar',
            size_bytes: 4_000_000,
            sha256: 'a'.repeat(64),
            version: '19.21.0.0.0',
            vendor: 'oracle',
            note: null,
          },
          helpers: [],
          usable: true,
          reason: null,
          detail: null,
          used_by: [],
        },
      ],
    },
  ],
  ignored: [
    {
      file: '<img src=x onerror=alert(1)>.jar',
      size_bytes: 10,
      sha256: null,
      version: null,
      vendor: null,
      note: 'not_a_driver',
    },
  ],
};

const ITEMS = [
  {
    id: 'connection',
    vendors: ['mysql', 'oracle', 'postgresql', 'sqlserver'],
    default_interval_seconds: 60,
    minimum_interval_seconds: 15,
    enabled_by_default: true,
    optional: false,
  },
];

function renderPage() {
  installDomStubs();
  useAuthStore.setState({
    status: 'authenticated',
    role: 'admin',
    permissions: [],
    user: { id: '7f000000-0000-4000-8000-000000000001', username: 'me-admin' },
  });
  const router = createMemoryRouter(
    [
      {
        path: '/admin/integrations',
        element: <AdminIntegrationsPage />,
        handle: { urlSchema: CommonQ },
      },
    ],
    { initialEntries: ['/admin/integrations'] },
  );
  return render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={createQueryClient()}>
        <RouterProvider router={router} />
      </QueryClientProvider>
    </I18nextProvider>,
  );
}

async function ready(state = 'ready'): Promise<HTMLElement> {
  const page = await screen.findByTestId('admin-integrations', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', state);
  }, FIND);
  return page;
}

beforeEach(() => {
  stub = installApiStub();
  stub.on('GET /api/v1/admin/integrations/targets', () => envelope([target()]));
  stub.on('GET /api/v1/admin/integrations/drivers', () => envelope(DRIVERS));
  stub.on('GET /api/v1/admin/integrations/items', () => envelope(ITEMS));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

describe('list and drivers (C-295 (4))', () => {
  it('T-UI-145a lists name, engine, address, account, encryption and status; failing rows say why', async () => {
    stub.on('GET /api/v1/admin/integrations/targets', () =>
      envelope([
        target(),
        target({
          target_id: '22222222-2222-4222-8222-222222222222',
          name: 'legacy-ora',
          vendor: 'oracle',
          variant: 'aws_rds',
          host: 'ora1.abc.us-east-1.rds.amazonaws.com',
          port: 2484,
          oracle_service: 'ORCL',
          tls_mode: 'native_encryption',
          status: {
            state: 'backoff',
            overall: 'critical',
            reason: 'auth_failed',
            hint: 'The database refused the user name or password.',
            connected_since: null,
            last_check_at: '2026-12-07T00:01:00.000Z',
            next_check_at: '2026-12-07T00:01:10.000Z',
            consecutive_failures: 3,
          },
        }),
      ]),
    );
    renderPage();
    await ready();
    const rows = document.querySelectorAll('[data-table-id="admin-integrations"] [data-row-key]');
    expect(rows).toHaveLength(2);
    const failing = rows[1] as HTMLElement;
    expect(failing).toHaveTextContent('Oracle');
    expect(failing).toHaveTextContent('AWS RDS');
    expect(failing).toHaveTextContent('ORCL');
    expect(failing).toHaveTextContent('Encrypted by the server');
    expect(within(failing).getByTestId('integrations-row-status')).toHaveTextContent('Failing');
    expect(within(failing).getByTestId('integrations-row-status')).toHaveTextContent(
      'Login refused',
    );
    expect(screen.getByTestId('integrations-count')).toHaveTextContent('2 of 200');
    // The drivers panel: shipped PostgreSQL, a directory ojdbc8 with its supported servers.
    expect(await screen.findByText('Supports servers 11.2+', {}, FIND)).toBeInTheDocument();
    expect(screen.getAllByTestId('integrations-driver-none').length).toBeGreaterThan(0);
  });

  it('T-UI-145b empty, error and partial states: the drivers panel works when the list fails', async () => {
    stub.on('GET /api/v1/admin/integrations/targets', () => errorBody(503, 'storage_unavailable'));
    renderPage();
    await ready('error');
    expect(screen.getByTestId('integrations-error')).toBeInTheDocument();
    expect(await screen.findByTestId('integrations-driver-dir', {}, FIND)).toHaveTextContent(
      '/data/drivers',
    );
  });

  it('T-UI-145e an empty list says how to start; a drivers failure stays in the drivers panel', async () => {
    stub.on('GET /api/v1/admin/integrations/targets', () => envelope([]));
    stub.on('GET /api/v1/admin/integrations/drivers', () => errorBody(500, 'internal'));
    renderPage();
    await ready('empty');
    expect(screen.getByTestId('integrations-empty')).toHaveTextContent(
      'No database is monitored yet',
    );
    expect(await screen.findByTestId('integrations-drivers-error', {}, FIND)).toBeInTheDocument();
    expect(screen.getByTestId('integrations-add')).toBeEnabled();
  });

  it('T-UI-145c collected and operator text is rendered as text, never as markup', async () => {
    stub.on('GET /api/v1/admin/integrations/targets', () =>
      envelope([target({ name: '<img src=x onerror="window.__xss=1">', username: '<b>x</b>' })]),
    );
    renderPage();
    await ready();
    expect(document.querySelector('img[src="x"]')).toBeNull();
    expect(document.querySelector('[data-table-id="admin-integrations"] b')).toBeNull();
    expect(Reflect.get(window, '__xss')).toBeUndefined();
    expect(screen.getByText('<img src=x onerror="window.__xss=1">')).toBeInTheDocument();
  });
});

describe('add, test and save (C-295 (4), SEC-100)', () => {
  it('T-UI-146a the form follows the vendor: Oracle needs a service and offers native encryption, Aurora is not offered for Oracle', async () => {
    const user = userEvent.setup();
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-add'));
    const form = await screen.findByTestId('integrations-form', {}, FIND);
    expect(within(form).queryByTestId('integrations-oracle-service')).toBeNull();
    const tls = within(form).getByTestId('integrations-tls');
    expect(within(tls).queryByRole('option', { name: 'Encrypted by the server' })).toBeNull();
    expect(
      within(within(form).getByTestId('integrations-variant')).getByRole('option', {
        name: 'AWS Aurora',
      }),
    ).toBeInTheDocument();
    await user.selectOptions(within(form).getByTestId('integrations-vendor'), 'oracle');
    expect(within(form).getByTestId('integrations-oracle-service')).toBeInTheDocument();
    expect(
      within(tls).getByRole('option', { name: 'Encrypted by the server' }),
    ).toBeInTheDocument();
    expect(within(tls).queryByRole('option', { name: 'TLS, not verified' })).toBeNull();
    expect(
      within(within(form).getByTestId('integrations-variant')).queryByRole('option', {
        name: 'AWS Aurora',
      }),
    ).toBeNull();
    await user.selectOptions(within(form).getByTestId('integrations-variant'), 'aws_rds');
    expect(within(form).getByTestId('integrations-aws')).toBeInTheDocument();
    // The directory driver of Oracle is selectable next to automatic selection.
    expect(
      within(within(form).getByTestId('integrations-driver-select')).getByText(
        'ojdbc8-19.21.0.0.jar',
      ),
    ).toBeInTheDocument();
    await user.selectOptions(within(form).getByTestId('integrations-tls'), 'native_encryption');
    expect(within(form).getByTestId('integrations-tls-warning')).toBeInTheDocument();
  });

  it('T-UI-146b the connection test sends the typed values and shows steps, server version, driver support and warnings', async () => {
    const user = userEvent.setup();
    stub.on('POST /api/v1/admin/integrations/targets/test', () =>
      envelope({
        status: 'warning',
        reason: 'session_settings_partial',
        hint: 'Some session limits could not be set.',
        detail: null,
        duration_ms: 812,
        steps: [
          { step: 'driver', status: 'ok', reason: null, duration_ms: 0 },
          {
            step: 'connect',
            status: 'warning',
            reason: 'session_settings_partial',
            duration_ms: 700,
          },
          { step: 'version', status: 'ok', reason: null, duration_ms: 112 },
        ],
        server_version: '9.6',
        server_version_text: 'PostgreSQL 9.6.24',
        driver: 'shipped',
        driver_version: '42.7.14',
        driver_support: 'supported',
        unsupported_settings: [],
        refused_settings: ["SET lock_timeout = '100ms'"],
        warnings: ['cluster_endpoint_host'],
      }),
    );
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-add'));
    const form = await screen.findByTestId('integrations-form', {}, FIND);
    await user.type(within(form).getByTestId('integrations-name'), 'orders');
    await user.type(
      within(form).getByTestId('integrations-host'),
      'db.cluster-abc.us-east-1.rds.amazonaws.com',
    );
    await user.type(within(form).getByTestId('integrations-username'), 'argos_mon');
    await user.type(within(form).getByTestId('integrations-password'), PASSWORD);
    await user.click(within(form).getByTestId('integrations-test'));
    const result = await within(form).findByTestId('integrations-test-result', {}, FIND);
    expect(result).toHaveAttribute('data-status', 'warning');
    expect(within(result).getByTestId('integrations-test-version')).toHaveTextContent(
      'PostgreSQL 9.6.24',
    );
    expect(within(result).getByTestId('integrations-test-support')).toHaveTextContent(
      'Supports this server version',
    );
    expect(result).toHaveTextContent('Session limits only partly set');
    expect(result).toHaveTextContent('cluster, reader or custom endpoint');
    const sent = stub.calls('POST /api/v1/admin/integrations/targets/test')[0]?.body as Record<
      string,
      unknown
    >;
    expect(sent).toMatchObject({
      vendor: 'postgresql',
      host: 'db.cluster-abc.us-east-1.rds.amazonaws.com',
      password: PASSWORD,
      tls_mode: 'verify_full',
      driver: 'auto',
    });
    expect(sent).not.toHaveProperty('name');
  });

  it('T-UI-146c save shows the server field errors in place; after closing, the password is gone from the DOM', async () => {
    const user = userEvent.setup();
    stub.on('POST /api/v1/admin/integrations/targets', () =>
      errorBody(400, 'invalid_request', { details: [{ field: 'host', reason: 'not_allowed' }] }),
    );
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-add'));
    const form = await screen.findByTestId('integrations-form', {}, FIND);
    await user.type(within(form).getByTestId('integrations-name'), 'x');
    await user.type(within(form).getByTestId('integrations-host'), '0.0.0.0');
    await user.type(within(form).getByTestId('integrations-username'), 'mon');
    await user.type(within(form).getByTestId('integrations-password'), PASSWORD);
    await user.click(within(form).getByTestId('integrations-save'));
    expect(
      await within(form).findByText('This address cannot be monitored.', {}, FIND),
    ).toBeInTheDocument();
    await user.click(within(form).getByTestId('integrations-cancel'));
    await waitFor(() => {
      expect(screen.queryByTestId('integrations-form')).toBeNull();
    });
    expect(document.body.textContent).not.toContain(PASSWORD);
    expect(screen.queryByDisplayValue(PASSWORD)).toBeNull();
  });

  it('T-UI-146d editing keeps the saved password unless the destination changes; then Save waits for the password', async () => {
    const user = userEvent.setup();
    stub.on(`PUT /api/v1/admin/integrations/targets/${ID}`, () =>
      envelope(target({ name: 'orders-primary' })),
    );
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-edit'));
    const form = await screen.findByTestId('integrations-form', {}, FIND);
    const name = within(form).getByTestId('integrations-name');
    await user.clear(name);
    await user.type(name, 'orders-primary');
    expect(within(form).getByTestId('integrations-save')).toBeEnabled();
    const host = within(form).getByTestId('integrations-host');
    await user.clear(host);
    await user.type(host, 'db9.example.com');
    expect(within(form).getByTestId('integrations-save')).toBeDisabled();
    expect(form).toHaveTextContent('needs the password again');
    await user.clear(host);
    await user.type(host, 'db1.example.com');
    await user.click(within(form).getByTestId('integrations-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/integrations/targets/${ID}`)).toHaveLength(1);
    });
    const sent = stub.calls(`PUT /api/v1/admin/integrations/targets/${ID}`)[0]?.body as Record<
      string,
      unknown
    >;
    expect(sent).not.toHaveProperty('password');
    expect(sent).not.toHaveProperty('ca_bundle');
    expect(sent.name).toBe('orders-primary');
  });
});

describe('health and delete', () => {
  it('T-UI-147a the details drawer shows each item with reason, hint, facts and the database message as text', async () => {
    const user = userEvent.setup();
    stub.on(`GET /api/v1/admin/integrations/targets/${ID}/health`, () =>
      envelope({
        target_id: ID,
        status: {
          state: 'backoff',
          overall: 'critical',
          reason: 'tls_verification_failed',
          hint: 'The certificate is not trusted.',
          connected_since: null,
          last_check_at: '2026-12-07T00:01:00.000Z',
          next_check_at: '2026-12-07T00:01:10.000Z',
          consecutive_failures: 2,
        },
        server_version: null,
        server_version_text: null,
        driver_in_use: 'shipped',
        driver_version: '42.7.14',
        driver_support: 'unknown',
        items: [
          {
            item: 'connection',
            status: 'critical',
            reason: 'tls_verification_failed',
            hint: 'The certificate is not trusted.',
            detail: 'PKIX path building failed <script>',
            facts: { driver: 'shipped' },
            last_run_at: '2026-12-07T00:01:00.000Z',
            last_ok_at: null,
            duration_ms: 120,
            next_run_at: '2026-12-07T00:01:10.000Z',
          },
        ],
      }),
    );
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-row-name'));
    const drawer = await screen.findByTestId('integrations-health-drawer', {}, FIND);
    const item = await within(drawer).findByTestId('integrations-health-item', {}, FIND);
    expect(item).toHaveAttribute('data-status', 'critical');
    expect(item).toHaveTextContent('Certificate not trusted');
    expect(item).toHaveTextContent('PKIX path building failed <script>');
    expect(drawer.querySelector('script')).toBeNull();
    expect(within(drawer).getByTestId('integrations-health-state')).toHaveTextContent('Retrying');
    fireEvent.keyDown(drawer, { key: 'Escape' });
    await waitFor(() => {
      expect(screen.queryByTestId('integrations-health-drawer')).toBeNull();
    });
  });

  it('T-UI-147b delete asks for the name typed again and sends DELETE only then', async () => {
    const user = userEvent.setup();
    stub.on(`DELETE /api/v1/admin/integrations/targets/${ID}`, () => noContent());
    renderPage();
    await ready();
    await user.click(screen.getByRole('button', { name: /More actions/ }));
    await user.click(await screen.findByTestId('integrations-delete'));
    const dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    const ok = within(dialog).getByRole('button', { name: 'Delete' });
    expect(ok).toBeDisabled();
    await user.type(within(dialog).getByTestId('integrations-delete-name'), 'orders-db');
    await user.click(ok);
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/admin/integrations/targets/${ID}`)).toHaveLength(1);
    });
  });
});

describe('request body', () => {
  it('T-UI-145d leaves out empty optional fields, the AWS fields of a self-hosted target and the password when kept', () => {
    const input: TargetInput = {
      vendor: 'postgresql',
      variant: 'self_hosted',
      name: ' orders ',
      host: 'db1',
      port: null,
      oracleService: 'X',
      database: '',
      username: 'mon',
      password: '',
      tlsMode: 'verify_full',
      caBundle: null,
      driver: 'auto',
      awsRegion: 'us-east-1',
      clusterIdentifier: '',
      clusterEndpoint: '',
      readerEndpoint: '',
      items: {},
      enabled: true,
    };
    const body = requestBody(input);
    expect(body).toEqual({
      vendor: 'postgresql',
      variant: 'self_hosted',
      name: 'orders',
      host: 'db1',
      username: 'mon',
      tls_mode: 'verify_full',
      driver: 'auto',
      enabled: true,
    });
    const aws = requestBody(
      { ...input, variant: 'aws_aurora', awsRegion: 'us-east-1', caBundle: '' },
      { targetId: ID },
    );
    expect(aws).toMatchObject({ aws_region: 'us-east-1', ca_bundle: '', target_id: ID });
    expect(aws).not.toHaveProperty('name');
  });
});

describe('T-UI-dbm-23 setup SQL in the registration form and the details drawer (ADR-0011 C-306)', () => {
  const INSTALL = 'GET /api/v1/admin/integrations/install-sql';
  const script = {
    vendor: 'postgresql',
    variant: 'aws_rds',
    steps: [
      {
        purpose: 'Create the monitoring user',
        sql: "CREATE USER argos WITH PASSWORD '<password>';",
        connect_as: 'rds_superuser master user',
        database: null,
        required_for: ['connection'],
      },
      {
        purpose: 'Read query statistics',
        sql: 'CREATE EXTENSION IF NOT EXISTS pg_stat_statements;',
        connect_as: 'rds_superuser master user',
        database: 'orders',
        required_for: ['postgresql_query_metrics'],
      },
    ],
    notes: [],
  };

  it('T-UI-dbm-23 the form offers the setup SQL of its engine and hosting, without asking a password', async () => {
    const user = userEvent.setup();
    stub.on(INSTALL, () => envelope(script));
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-add'));
    const form = await screen.findByTestId('integrations-form', {}, FIND);
    const step = within(form).getByTestId('integrations-install-sql');
    // Closed until asked for: nothing is read.
    expect(within(step).getByTestId('integrations-install-sql-toggle')).toHaveAttribute(
      'aria-expanded',
      'false',
    );
    expect(stub.calls(INSTALL)).toHaveLength(0);
    await user.selectOptions(within(form).getByTestId('integrations-variant'), 'aws_rds');
    await user.click(within(step).getByTestId('integrations-install-sql-toggle'));
    const panel = await within(step).findByTestId('integrations-install-sql-panel', {}, FIND);
    expect(
      await within(panel).findAllByTestId('integrations-install-sql-panel-step', {}, FIND),
    ).toHaveLength(2);
    expect(
      within(panel).getByTestId('integrations-install-sql-panel-password-notice'),
    ).toBeInTheDocument();
    const request = stub.calls(INSTALL)[0];
    expect(request?.query.get('vendor')).toBe('postgresql');
    expect(request?.query.get('variant')).toBe('aws_rds');
    expect(within(step).queryByLabelText(/password/i)).toBeNull();
  });

  it('T-UI-dbm-23 a reduced item in the details drawer opens only the SQL that fixes it', async () => {
    const user = userEvent.setup();
    stub.on(INSTALL, () => envelope(script));
    stub.on(`GET /api/v1/admin/integrations/targets/${ID}/health`, () =>
      envelope({
        target_id: ID,
        status: {
          state: 'connected',
          overall: 'warning',
          reason: null,
          hint: null,
          connected_since: '2026-12-07T00:00:00.000Z',
          last_check_at: '2026-12-07T00:01:00.000Z',
          next_check_at: '2026-12-07T00:02:00.000Z',
          consecutive_failures: 0,
        },
        server_version: '16.4',
        server_version_text: 'PostgreSQL 16.4',
        driver_in_use: 'shipped',
        driver_version: '42.7.14',
        driver_support: 'supported',
        items: [
          {
            item: 'postgresql_query_metrics',
            status: 'warning',
            reason: 'insufficient_privilege',
            hint: null,
            detail: null,
            facts: {},
            last_run_at: '2026-12-07T00:01:00.000Z',
            last_ok_at: null,
            duration_ms: 12,
            next_run_at: '2026-12-07T00:02:00.000Z',
          },
        ],
      }),
    );
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-row-name'));
    const drawer = await screen.findByTestId('integrations-health-drawer', {}, FIND);
    const fix = await within(drawer).findByTestId('integrations-fix-sql', {}, FIND);
    await user.click(within(fix).getByTestId('integrations-fix-sql-toggle'));
    const panel = await within(fix).findByTestId('integrations-fix-sql-panel', {}, FIND);
    const steps = await within(panel).findAllByTestId('integrations-fix-sql-panel-step', {}, FIND);
    expect(steps).toHaveLength(1);
    expect(steps[0]).toHaveTextContent('pg_stat_statements');
    // The reported 16.4 picks the version 16 script of the target's hosting.
    const request = stub.calls(INSTALL)[0];
    expect(request?.query.get('variant')).toBe('self_hosted');
    expect(request?.query.get('version')).toBe('16');
  });
});

describe('CloudWatch credentials (docs/21 §5.4, SEC-100)', () => {
  const KEY_ID = 'AKIAIOSFODNN7EXAMPLE';
  const SECRET = 'wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY';
  const RDS = 'orders-1.abcdefghij12.ap-northeast-2.rds.amazonaws.com';

  it('T-UI-450a an RDS target offers CloudWatch: off by default, an access key needs the id and the secret, the test sends them and shows the steps and the account', async () => {
    const user = userEvent.setup();
    stub.on('POST /api/v1/admin/integrations/targets/test-cloudwatch', () =>
      envelope({
        status: 'warning',
        reason: 'aws_access_denied',
        hint: 'Attach a read-only policy with cloudwatch:GetMetricData.',
        duration_ms: 420,
        steps: [
          { step: 'credentials', status: 'ok', reason: null, detail: null, duration_ms: 100 },
          { step: 'instance', status: 'ok', reason: null, detail: null, duration_ms: 100 },
          { step: 'metrics', status: 'ok', reason: null, detail: '15 points', duration_ms: 100 },
          {
            step: 'events',
            status: 'warning',
            reason: 'aws_access_denied',
            detail: 'DescribeEvents: HTTP 403 AccessDenied',
            duration_ms: 120,
          },
        ],
        facts: { account: '123456789012', instance_class: 'db.m6g.large' },
      }),
    );
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-add'));
    const form = await screen.findByTestId('integrations-form', {}, FIND);
    expect(within(form).queryByTestId('integrations-cloudwatch')).toBeNull();
    fireEvent.change(within(form).getByTestId('integrations-variant'), {
      target: { value: 'aws_rds' },
    });
    const cw = await within(form).findByTestId('integrations-cloudwatch', {}, FIND);
    expect(within(cw).getByTestId('integrations-cloudwatch-mode')).toHaveValue('off');
    expect(within(cw).queryByTestId('integrations-cloudwatch-test')).toBeNull();
    await user.type(within(form).getByTestId('integrations-host'), RDS);
    await user.type(within(form).getByTestId('integrations-aws-region'), 'ap-northeast-2');
    fireEvent.change(within(cw).getByTestId('integrations-cloudwatch-mode'), {
      target: { value: 'access_key' },
    });
    expect(within(cw).getByTestId('integrations-cloudwatch-test')).toBeDisabled();
    expect(within(cw).getByTestId('integrations-cloudwatch-policy')).toHaveTextContent(
      'cloudwatch:GetMetricData',
    );
    await user.type(within(cw).getByTestId('integrations-cloudwatch-key-id'), KEY_ID);
    await user.type(within(cw).getByTestId('integrations-cloudwatch-secret'), SECRET);
    expect(within(cw).getByTestId('integrations-cloudwatch-secret')).toHaveAttribute(
      'type',
      'password',
    );
    await user.click(within(cw).getByTestId('integrations-cloudwatch-test'));
    const result = await within(cw).findByTestId('integrations-cloudwatch-result', {}, FIND);
    expect(result).toHaveAttribute('data-status', 'warning');
    expect(result).toHaveTextContent('123456789012');
    expect(result).toHaveTextContent('IAM policy does not allow the call');
    const sent = stub.calls('POST /api/v1/admin/integrations/targets/test-cloudwatch')[0]
      ?.body as Record<string, unknown>;
    expect(sent).toMatchObject({
      variant: 'aws_rds',
      host: RDS,
      aws_region: 'ap-northeast-2',
      cloudwatch: { auth: 'access_key', access_key_id: KEY_ID, secret_access_key: SECRET },
    });
    expect(sent).not.toHaveProperty('target_id');
  });

  it('T-UI-450b editing keeps the stored key: the secret is never shown, an untouched form sends no key, a new key id needs the secret again, off removes the settings', async () => {
    const user = userEvent.setup();
    stub.on('GET /api/v1/admin/integrations/targets', () =>
      envelope([
        target({
          variant: 'aws_rds',
          host: RDS,
          aws_region: 'ap-northeast-2',
          cloudwatch: {
            enabled: true,
            auth: 'access_key',
            access_key_id: '****************MPLE',
            secret_set: true,
            role_arn: null,
            external_id: null,
            instance_identifier: null,
            interval_seconds: 60,
            updated_at: '2026-12-07T00:00:00.000Z',
          },
        }),
      ]),
    );
    stub.on('PUT /api/v1/admin/integrations/targets/' + ID, () => envelope(target()));
    renderPage();
    await ready();
    await user.click(screen.getByTestId('integrations-edit'));
    const form = await screen.findByTestId('integrations-form', {}, FIND);
    const cw = await within(form).findByTestId('integrations-cloudwatch', {}, FIND);
    expect(within(cw).getByTestId('integrations-cloudwatch-mode')).toHaveValue('access_key');
    expect(within(cw).getByTestId('integrations-cloudwatch-secret')).toHaveValue('');
    expect(within(cw).getByTestId('integrations-cloudwatch-key-id')).toHaveAttribute(
      'placeholder',
      '****************MPLE',
    );
    await user.click(within(form).getByTestId('integrations-save'));
    await waitFor(() => {
      expect(stub.calls('PUT /api/v1/admin/integrations/targets/' + ID)).toHaveLength(1);
    }, FIND);
    const kept = stub.calls('PUT /api/v1/admin/integrations/targets/' + ID)[0]?.body as {
      cloudwatch: Record<string, unknown>;
    };
    expect(kept.cloudwatch).toMatchObject({ auth: 'access_key', interval_seconds: 60 });
    expect(kept.cloudwatch).not.toHaveProperty('access_key_id');
    expect(kept.cloudwatch).not.toHaveProperty('secret_access_key');

    await user.click(screen.getByTestId('integrations-edit'));
    const again = await screen.findByTestId('integrations-cloudwatch', {}, FIND);
    await user.type(
      within(again).getByTestId('integrations-cloudwatch-key-id'),
      'AKIA0FAKEARGOS000009',
    );
    expect(screen.getByTestId('integrations-save')).toBeDisabled();
    fireEvent.change(within(again).getByTestId('integrations-cloudwatch-mode'), {
      target: { value: 'off' },
    });
    expect(within(again).getByTestId('integrations-cloudwatch-remove')).toBeInTheDocument();
    await user.click(screen.getByTestId('integrations-save'));
    await waitFor(() => {
      expect(stub.calls('PUT /api/v1/admin/integrations/targets/' + ID)).toHaveLength(2);
    }, FIND);
    const removed = stub.calls('PUT /api/v1/admin/integrations/targets/' + ID)[1]?.body as {
      cloudwatch: Record<string, unknown>;
    };
    expect(removed.cloudwatch).toEqual({ auth: 'access_key', remove: true });
  });

  it('T-UI-450c requestBody sends no cloudwatch object for a self-hosted target or a connection test', () => {
    const input: TargetInput = {
      vendor: 'postgresql',
      variant: 'aws_rds',
      name: 'x',
      host: RDS,
      port: null,
      oracleService: '',
      database: '',
      username: 'u',
      password: '',
      tlsMode: 'verify_full',
      caBundle: null,
      driver: 'auto',
      awsRegion: 'ap-northeast-2',
      clusterIdentifier: '',
      clusterEndpoint: '',
      readerEndpoint: '',
      items: {},
      enabled: true,
      cloudwatch: {
        mode: 'instance_role',
        stored: false,
        accessKeyId: '',
        secretAccessKey: '',
        roleArn: '',
        externalId: '',
        instanceIdentifier: '',
        intervalSeconds: null,
      },
    };
    expect(requestBody(input).cloudwatch).toEqual({ auth: 'instance_role' });
    expect(requestBody(input, {})).not.toHaveProperty('cloudwatch');
    expect(requestBody({ ...input, variant: 'self_hosted' })).not.toHaveProperty('cloudwatch');
  });
});
