// SPDX-License-Identifier: Apache-2.0
//
// T-UI-ndm-30~37: Administration › Network devices /admin/network (docs/24 §12.7, ADR-0011 C-307,
// SEC-120): the SNMPv3 protocols with the weak ones warned (30), the CSV import checked before it
// runs (31), credentials whose secrets are write-only and gone from the page, the storage and the
// URL once the form closes (32), the discovery range input with its address count and estimated
// time (33), the run confirmation with the same figures (34), the trap settings with the engine
// ID to copy, the retention and the severity overrides (35), the device form's connection test
// and upstream devices and the recommended alert rules (36), the device's teams in the form with
// the 16 limit and the CSV teams column (37).
// Requirements (test/README.md §5): { type: 'req', description: 'C-307' }, { type: 'req', description: 'SEC-120' }, { type: 'req', description: 'SEC-122' }, { type: 'req', description: 'SEC-124' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import enNetwork from '../../../locales/en/network.json';
import { domContains } from '../../admin/testing/fixtures';
import {
  adminDevice,
  credentialRow,
  DEV_CORE,
  DEV_EDGE,
  deviceRef,
  profilesBody,
  rangeRow,
  trapSettings,
} from '../testing/fixtures';

let stub: ApiStub;
const FIND = { timeout: 5000 };
// Secrets typed into the forms: none may stay in the page, the storage or the URL.
const SECRET_AUTH = 'ArgosSeedAuthPass-7f3a';
const SECRET_PRIV = 'ArgosSeedPrivPass-91c2';
const SECRET_COMMUNITY = 'ArgosSeedCommunity-55d0';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('GET /api/v1/admin/network/credentials', () =>
    envelope([
      credentialRow('c-1', 'core-readonly'),
      credentialRow('c-2', 'legacy-v2c', {
        version: 'v2c',
        user: null,
        auth_protocol: null,
        priv_protocol: null,
        security_level: null,
        auth_passphrase_set: false,
        priv_passphrase_set: false,
        community_set: true,
        warnings: ['v2c_plaintext'],
        devices: 0,
      }),
      credentialRow('c-3', 'old-md5', {
        auth_protocol: 'md5',
        priv_protocol: 'des',
        warnings: ['weak_auth', 'weak_privacy'],
      }),
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(navigator, 'clipboard');
});

async function openAdmin(query: string) {
  signedIn(stub, { roles: ['admin'] });
  const app = renderApp(`/admin/network${query}`);
  const page = await screen.findByTestId('ndm-admin-page', {}, FIND);
  return { app, page };
}

/**
 * Every place a secret could linger once the form is closed: the document (text, field values,
 * attributes), the browser storage and the URL.
 */
function secretTraces(app: { url: () => string }, secrets: readonly string[]): string[] {
  const leaks = new Set<string>();
  for (const secret of secrets) {
    if (domContains(secret)) leaks.add('DOM');
    for (const [name, storage] of [
      ['localStorage', localStorage],
      ['sessionStorage', sessionStorage],
    ] as const) {
      for (let i = 0; i < storage.length; i += 1) {
        const key = storage.key(i) ?? '';
        if (key.includes(secret) || (storage.getItem(key) ?? '').includes(secret)) leaks.add(name);
      }
    }
    if (app.url().includes(secret) || window.location.href.includes(secret)) leaks.add('URL');
  }
  return [...leaks];
}

function credentialRowEl(id: string): HTMLElement {
  const found = document.querySelector<HTMLElement>(`tr[data-credential-id="${id}"]`);
  if (found === null) throw new Error(`credential ${id} not shown`);
  return found;
}

/**
 * The option labels of an Ant Design select opened for the first time: its list renders in a
 * new portal at the end of the body (Escape would also close the drawer, so it stays open).
 */
async function optionLabels(testId: string): Promise<string[]> {
  const user = userEvent.setup();
  const before = document.querySelectorAll('.ant-select-dropdown').length;
  await user.click(within(screen.getByTestId(testId)).getByRole('combobox'));
  await waitFor(() => {
    expect(document.querySelectorAll('.ant-select-dropdown').length).toBeGreaterThan(before);
  });
  const list = [...document.querySelectorAll('.ant-select-dropdown')].at(-1);
  return [...(list?.querySelectorAll('.ant-select-item-option') ?? [])].map(
    (node) => node.textContent,
  );
}

/** One team of `GET /admin/teams` (`AdminTeam`). */
function adminTeam(id: string, name: string) {
  return {
    id,
    name,
    description: null,
    member_count: 0,
    service_count: 0,
    created_at: '2026-11-01T00:00:00.000Z',
    updated_at: '2026-11-01T00:00:00.000Z',
  };
}

describe('T-UI-ndm administration of network devices', () => {
  it('T-UI-ndm-30 SNMPv3: six authentication and six privacy protocols, the weak ones marked and warned', async () => {
    await openAdmin('?tab=credentials');
    await waitFor(() => {
      expect(credentialRowEl('c-3')).toBeInTheDocument();
    }, FIND);
    // The list marks the weak credentials in short words.
    expect(
      within(credentialRowEl('c-2'))
        .getAllByTestId('ndm-credential-warning')
        .map((pill) => pill.textContent),
    ).toEqual([enNetwork.credentials.warning.v2c_plaintext.short]);
    expect(
      within(credentialRowEl('c-3'))
        .getAllByTestId('ndm-credential-warning')
        .map((pill) => pill.getAttribute('data-warning')),
    ).toEqual(['weak_auth', 'weak_privacy']);
    // A new credential: SNMPv3, SHA-256 and AES-128 by default, no warning.
    fireEvent.click(screen.getByTestId('ndm-credential-add'));
    const form = await screen.findByTestId('ndm-credential-form', {}, FIND);
    expect(within(form).queryByTestId('ndm-credential-form-warnings')).toBeNull();
    const weak = enNetwork.credentials.weak;
    expect(await optionLabels('ndm-credential-form-auth')).toEqual([
      'SHA-256',
      'SHA-384',
      'SHA-512',
      'SHA-224',
      `SHA-1 (${weak})`,
      `MD5 (${weak})`,
    ]);
    expect(await optionLabels('ndm-credential-form-priv')).toEqual([
      'AES-128',
      'AES-192 (Blumenthal)',
      'AES-256 (Blumenthal)',
      'AES-192 (Cisco)',
      'AES-256 (Cisco)',
      `DES (${weak})`,
      enNetwork.credentials.noPrivacy,
    ]);
    // SNMPv2c: the community in plain text is warned.
    fireEvent.click(within(form).getByRole('radio', { name: 'SNMPv2c' }));
    const warnings = await within(form).findByTestId('ndm-credential-form-warnings');
    expect(warnings).toHaveTextContent(enNetwork.credentials.warning.v2c_plaintext.long);
    expect(within(form).getByTestId('ndm-credential-form-community')).toHaveAttribute(
      'type',
      'password',
    );
    fireEvent.click(within(form).getByTestId('ndm-credential-form-cancel'));
    // An MD5 and DES credential opens with both warnings.
    fireEvent.click(within(credentialRowEl('c-3')).getByTestId('ndm-credential-edit'));
    const edit = await screen.findByTestId('ndm-credential-form', {}, FIND);
    const items = [
      ...within(edit).getByTestId('ndm-credential-form-warnings').querySelectorAll('li'),
    ];
    expect(items.map((li) => li.getAttribute('data-warning'))).toEqual([
      'weak_auth',
      'weak_privacy',
    ]);
    expect(items[0]).toHaveTextContent(enNetwork.credentials.warning.weak_auth.long);
  });

  it('T-UI-ndm-32 a new credential: secrets go to the server once and are gone after the form closes', async () => {
    stub.on('POST /api/v1/admin/network/credentials', () =>
      envelope(credentialRow('c-9', 'branch-ro'), {}, 201),
    );
    const { app } = await openAdmin('?tab=credentials');
    fireEvent.click(await screen.findByTestId('ndm-credential-add', {}, FIND));
    const form = await screen.findByTestId('ndm-credential-form', {}, FIND);
    // Saving without the secrets shows what is missing and sends nothing.
    fireEvent.click(within(form).getByTestId('ndm-credential-form-save'));
    await waitFor(() => {
      expect(form).toHaveTextContent(enNetwork.admin.form.error.required);
    });
    expect(stub.calls('POST /api/v1/admin/network/credentials')).toHaveLength(0);
    fireEvent.change(within(form).getByTestId('ndm-credential-form-name'), {
      target: { value: 'branch-ro' },
    });
    fireEvent.change(within(form).getByTestId('ndm-credential-form-user'), {
      target: { value: 'argos-ro' },
    });
    const auth = within(form).getByTestId('ndm-credential-form-auth-pass');
    const priv = within(form).getByTestId('ndm-credential-form-priv-pass');
    for (const input of [auth, priv]) {
      expect(input).toHaveAttribute('type', 'password');
      expect(input).toHaveAttribute('autocomplete', 'new-password');
    }
    fireEvent.change(auth, { target: { value: SECRET_AUTH } });
    fireEvent.change(priv, { target: { value: SECRET_PRIV } });
    // While the form is open the typed secrets are in its fields (the check below would see them).
    expect(secretTraces(app, [SECRET_AUTH, SECRET_PRIV])).toEqual(['DOM']);
    fireEvent.change(within(form).getByTestId('ndm-credential-form-scope'), {
      target: { value: '10.30.0.0/24\n10.31.0.0/24' },
    });
    fireEvent.click(within(form).getByTestId('ndm-credential-form-usage-trap'));
    fireEvent.click(within(form).getByTestId('ndm-credential-form-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/network/credentials')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/network/credentials')[0]?.body).toEqual({
      name: 'branch-ro',
      version: 'v3',
      user: 'argos-ro',
      auth_protocol: 'sha256',
      auth_passphrase: SECRET_AUTH,
      priv_protocol: 'aes128',
      priv_passphrase: SECRET_PRIV,
      scope: ['10.30.0.0/24', '10.31.0.0/24'],
      usage: ['poll', 'trap'],
      priority: 100,
    });
    await waitFor(() => {
      expect(screen.queryByTestId('ndm-credential-form')).toBeNull();
    }, FIND);
    expect(secretTraces(app, [SECRET_AUTH, SECRET_PRIV])).toEqual([]);
  });

  it('T-UI-ndm-32 a typed community is gone after cancel; editing keeps stored secrets unless retyped', async () => {
    stub.on('PUT /api/v1/admin/network/credentials/c-2', () =>
      envelope(credentialRow('c-2', 'legacy-v2c', { version: 'v2c' })),
    );
    const { app } = await openAdmin('?tab=credentials');
    await waitFor(() => {
      expect(credentialRowEl('c-2')).toBeInTheDocument();
    }, FIND);
    fireEvent.click(within(credentialRowEl('c-2')).getByTestId('ndm-credential-edit'));
    let form = await screen.findByTestId('ndm-credential-form', {}, FIND);
    const community = within(form).getByTestId('ndm-credential-form-community');
    expect(community).toHaveValue('');
    expect(community).toHaveAttribute('placeholder', enNetwork.credentials.stored);
    expect(form).toHaveTextContent(enNetwork.credentials.keepSecret);
    fireEvent.change(community, { target: { value: SECRET_COMMUNITY } });
    expect(secretTraces(app, [SECRET_COMMUNITY])).toEqual(['DOM']);
    fireEvent.click(within(form).getByTestId('ndm-credential-form-cancel'));
    await waitFor(() => {
      expect(screen.queryByTestId('ndm-credential-form')).toBeNull();
    });
    expect(secretTraces(app, [SECRET_COMMUNITY])).toEqual([]);
    // Reopened: empty again; saving without a new community keeps the stored one.
    fireEvent.click(within(credentialRowEl('c-2')).getByTestId('ndm-credential-edit'));
    form = await screen.findByTestId('ndm-credential-form', {}, FIND);
    expect(within(form).getByTestId('ndm-credential-form-community')).toHaveValue('');
    fireEvent.click(within(form).getByTestId('ndm-credential-form-save'));
    await waitFor(() => {
      expect(stub.calls('PUT /api/v1/admin/network/credentials/c-2')).toHaveLength(1);
    }, FIND);
    const body = stub.calls('PUT /api/v1/admin/network/credentials/c-2')[0]?.body as Record<
      string,
      unknown
    >;
    expect(body.version).toBe('v2c');
    expect(body).not.toHaveProperty('community');
    expect(body).not.toHaveProperty('auth_passphrase');
  });

  it('T-UI-ndm-31 CSV import: rows counted, checked first (dry run) with refused rows, then imported', async () => {
    stub.on('GET /api/v1/admin/network/devices', () => envelope([]));
    stub.on('POST /api/v1/admin/network/devices/import', (request) => {
      const body = request.body as { dry_run: boolean };
      return envelope(
        body.dry_run
          ? { rows: 3, created: 0, dry_run: true, refused: { '3': 'address_blocked' } }
          : { rows: 3, created: 2, dry_run: false, refused: { '3': 'address_blocked' } },
      );
    });
    await openAdmin('?tab=devices');
    fireEvent.click(await screen.findByTestId('ndm-admin-import', {}, FIND));
    const drawer = await screen.findByTestId('ndm-import', {}, FIND);
    expect(within(drawer).getByTestId('ndm-import-rows')).toHaveTextContent('0 rows');
    expect(within(drawer).getByTestId('ndm-import-check')).toBeDisabled();
    expect(within(drawer).getByTestId('ndm-import-run')).toBeDisabled();
    const csv = [
      'address,port,namespace,name,credential,profile,tags',
      '10.40.0.1,161,default,branch-sw-1,core-readonly,,site=busan',
      '10.40.0.2,161,default,branch-sw-2,core-readonly,,site=busan',
      '127.0.0.1,161,default,loop,core-readonly,,',
    ].join('\n');
    fireEvent.change(within(drawer).getByTestId('ndm-import-csv'), { target: { value: csv } });
    expect(within(drawer).getByTestId('ndm-import-rows')).toHaveTextContent('3 rows');
    fireEvent.click(within(drawer).getByTestId('ndm-import-check'));
    const result = await within(drawer).findByTestId('ndm-import-result', {}, FIND);
    expect(result).toHaveAttribute('data-dry-run', 'true');
    expect(result).toHaveTextContent('Checked 3 rows: 1 refused.');
    const refused = within(result).getAllByTestId('ndm-import-refused-row');
    expect(refused).toHaveLength(1);
    expect(refused[0]).toHaveTextContent('3address_blocked');
    expect(stub.calls('POST /api/v1/admin/network/devices/import')[0]?.body).toEqual({
      csv,
      dry_run: true,
    });
    const run = within(drawer).getByTestId('ndm-import-run');
    expect(run).toHaveTextContent('Import 2 devices');
    fireEvent.click(run);
    await waitFor(() => {
      expect(within(drawer).getByTestId('ndm-import-result')).toHaveAttribute(
        'data-dry-run',
        'false',
      );
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/network/devices/import')[1]?.body).toEqual({
      csv,
      dry_run: false,
    });
    expect(within(drawer).getByTestId('ndm-import-result')).toHaveTextContent(
      'Imported 2 devices; 1 rows refused.',
    );
    expect(within(drawer).getByTestId('ndm-import-done')).toBeInTheDocument();
  });

  it('T-UI-ndm-33 a discovery range: address count and time while typing, ranges checked before saving', async () => {
    stub.on('GET /api/v1/admin/network/discovery/ranges', () => envelope([]));
    stub.on('POST /api/v1/admin/network/discovery/ranges', () =>
      envelope(rangeRow('r-9', 'branch-scan'), {}, 201),
    );
    await openAdmin('?tab=discovery');
    fireEvent.click(await screen.findByTestId('ndm-range-add', {}, FIND));
    const form = await screen.findByTestId('ndm-range-form', {}, FIND);
    const estimate = within(form).getByTestId('ndm-range-form-estimate');
    fireEvent.change(within(form).getByTestId('ndm-range-form-name'), {
      target: { value: 'branch-scan' },
    });
    fireEvent.change(within(form).getByTestId('ndm-range-form-cidrs'), {
      target: { value: '10.20.0.0/24\n10.20.1.0/24' },
    });
    fireEvent.change(within(form).getByTestId('ndm-range-form-excludes'), {
      target: { value: '10.20.0.0/30' },
    });
    expect(estimate).toHaveAttribute('data-addresses', '506');
    expect(estimate).toHaveTextContent('506 addresses, about 11.0s.');
    // Not IPv4: no count, and saving says why.
    fireEvent.change(within(form).getByTestId('ndm-range-form-cidrs'), {
      target: { value: 'fd00::/64' },
    });
    expect(estimate).toHaveTextContent(enNetwork.discovery.estimateUnknown);
    fireEvent.click(within(form).getByTestId('ndm-range-form-save'));
    expect(form).toHaveTextContent(enNetwork.discovery.error.cidr);
    // Larger than one range may be (a /8 has 16,777,214 hosts; the /30 still excludes 2).
    fireEvent.change(within(form).getByTestId('ndm-range-form-cidrs'), {
      target: { value: '10.0.0.0/8' },
    });
    expect(estimate).toHaveAttribute('data-addresses', '16777212');
    expect(form).toHaveTextContent('At most 65,536 addresses per range.');
    fireEvent.change(within(form).getByTestId('ndm-range-form-cidrs'), {
      target: { value: '10.20.0.0/24' },
    });
    fireEvent.change(within(form).getByTestId('ndm-range-form-excludes'), {
      target: { value: '' },
    });
    fireEvent.click(within(form).getByTestId('ndm-range-form-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/network/discovery/ranges')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/network/discovery/ranges')[0]?.body).toMatchObject({
      name: 'branch-scan',
      cidrs: ['10.20.0.0/24'],
      excludes: [],
      port: 161,
      pps: 50,
      public_ranges: false,
      auto_monitor: false,
    });
  });

  it('T-UI-ndm-34 running discovery asks first with the address count and the estimated time', async () => {
    stub.on('GET /api/v1/admin/network/discovery/ranges', () =>
      envelope([rangeRow('r-1', 'seoul-mgmt', { addresses: 1022, estimated_seconds: 41 })]),
    );
    stub.on('POST /api/v1/admin/network/discovery/ranges/r-1/run', () =>
      envelope(
        {
          id: 'run-1',
          range_id: 'r-1',
          status: 'running',
          trigger: 'manual',
          started_at: '2026-12-09T00:00:00.000Z',
          finished_at: null,
          addresses: 1022,
          probed: 0,
          found: 0,
          new_devices: 0,
          missing: 0,
          reason: null,
        },
        {},
        202,
      ),
    );
    stub.on('GET /api/v1/admin/network/discovery/ranges/r-1/runs', () => envelope([]));
    await openAdmin('?tab=discovery');
    fireEvent.click(await screen.findByTestId('ndm-range-run', {}, FIND));
    const impact = await screen.findByTestId('ndm-range-run-impact', {}, FIND);
    expect(impact).toHaveAttribute('data-addresses', '1022');
    expect(impact).toHaveAttribute('data-seconds', '41');
    expect(impact).toHaveTextContent(
      'seoul-mgmt probes 1,022 addresses at 50 packets per second with 2 credentials, for about 41.0s.',
    );
    // Cancel sends nothing.
    fireEvent.click(screen.getByTestId('admin-confirm-cancel'));
    expect(stub.calls('POST /api/v1/admin/network/discovery/ranges/r-1/run')).toHaveLength(0);
    fireEvent.click(screen.getByTestId('ndm-range-run'));
    fireEvent.click(await screen.findByTestId('admin-confirm-ok', {}, FIND));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/network/discovery/ranges/r-1/run')).toHaveLength(1);
    }, FIND);
    expect(await screen.findByTestId('ndm-range-runs-card', {}, FIND)).toBeInTheDocument();
  });

  it('T-UI-ndm-35 trap settings: listener state, engine ID to copy, rewritten share, definition errors as text', async () => {
    const writeText = vi.fn(() => Promise.resolve());
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
    const payload = XSS_PAYLOADS[0] ?? '<script>window.__xss=1</script>';
    stub.on('GET /api/v1/admin/network/traps/settings', () =>
      envelope(
        trapSettings({
          last_hour_total: 40,
          last_hour_rewritten: 10,
          definition_errors: [`custom/broken.yaml: ${payload}`],
        }),
      ),
    );
    stub.on('GET /api/v1/admin/network/traps/overrides', () => envelope([]));
    await openAdmin('?tab=traps');
    const listener = await screen.findByTestId('ndm-trap-listener', {}, FIND);
    expect(within(listener).getByTestId('ndm-trap-listener-state')).toHaveAttribute(
      'data-state',
      'listening',
    );
    expect(within(listener).getByTestId('ndm-trap-engine-id')).toHaveTextContent(
      '80003a8c04617267f5',
    );
    fireEvent.click(within(listener).getByTestId('ndm-trap-engine-id-copy'));
    await waitFor(() => {
      expect(writeText).toHaveBeenCalledWith('80003a8c04617267f5');
    });
    expect(within(listener).getByTestId('ndm-trap-rewritten')).toHaveAttribute(
      'data-share',
      '0.250',
    );
    const errors = within(listener).getByTestId('ndm-trap-definition-errors');
    expect(errors.textContent).toContain(payload);
    expect(findInjectedMarkup(listener)).toEqual([]);
    const results = within(listener).getByTestId('ndm-trap-results');
    expect(results.querySelector('tr[data-result="accepted"]')).toHaveTextContent('Accepted38');
    expect(results.querySelector('tr[data-result="deduplicated"]')).toHaveTextContent('2');
    expect(results.querySelector('tr[data-result="store_failed"]')).toHaveTextContent('0');
  });

  it('T-UI-ndm-35 trap settings: the retention range, saving, the retention not yet applied', async () => {
    stub.on('GET /api/v1/admin/network/traps/settings', () => envelope(trapSettings()));
    stub.on('GET /api/v1/admin/network/traps/overrides', () => envelope([]));
    stub.on('PUT /api/v1/admin/network/traps/settings', () =>
      envelope(trapSettings({ retention_days: 45, warnings: ['retention_not_applied'] })),
    );
    await openAdmin('?tab=traps');
    const card = await screen.findByTestId('ndm-trap-settings', {}, FIND);
    const save = within(card).getByTestId('ndm-trap-settings-save');
    expect(save).toBeDisabled();
    fireEvent.change(within(card).getByTestId('ndm-trap-settings-retention'), {
      target: { value: '5' },
    });
    expect(save).toBeDisabled();
    expect(card).toHaveTextContent('Enter 7 to 90 days.');
    fireEvent.change(within(card).getByTestId('ndm-trap-settings-retention'), {
      target: { value: '45' },
    });
    expect(save).toBeEnabled();
    fireEvent.click(save);
    await waitFor(() => {
      expect(stub.calls('PUT /api/v1/admin/network/traps/settings')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('PUT /api/v1/admin/network/traps/settings')[0]?.body).toEqual({
      enabled: true,
      retention_days: 45,
      privacy: {
        if_alias: 'plain',
        sys_contact: 'masked',
        sys_location: 'plain',
        trap_varbinds: 'masked',
      },
    });
    expect(
      await within(card).findByTestId('ndm-trap-retention-not-applied', {}, FIND),
    ).toHaveTextContent(enNetwork.trapAdmin.retentionNotApplied);
  });

  it('T-UI-ndm-35 trap overrides: numeric OIDs only, ignore one, the list saved as a whole', async () => {
    stub.on('GET /api/v1/admin/network/traps/settings', () => envelope(trapSettings()));
    stub.on('GET /api/v1/admin/network/traps/overrides', () =>
      envelope([
        {
          trap_oid: '1.3.6.1.6.3.1.1.5.3',
          severity: 'warning',
          ignored: false,
          definition: { name: 'linkDown', mib: 'IF-MIB', group: 'link', severity: 'critical' },
          updated_at: '2026-12-01T00:00:00.000Z',
          updated_by: 'admin',
        },
      ]),
    );
    stub.on('PUT /api/v1/admin/network/traps/overrides', (request) =>
      envelope(
        (request.body as { overrides: Record<string, unknown>[] }).overrides.map((o) => ({
          definition: null,
          severity: null,
          updated_at: '2026-12-09T00:00:00.000Z',
          updated_by: 'admin',
          ...o,
        })),
      ),
    );
    await openAdmin('?tab=traps');
    const card = await screen.findByTestId('ndm-trap-overrides', {}, FIND);
    await within(card).findByTestId('ndm-trap-overrides-table', {}, FIND);
    expect(within(card).getByTestId('ndm-trap-override-row')).toHaveTextContent('linkDown');
    const oid = within(card).getByTestId('ndm-trap-override-oid');
    fireEvent.change(oid, { target: { value: 'linkDown' } });
    fireEvent.click(within(card).getByTestId('ndm-trap-override-add'));
    expect(card).toHaveTextContent(enNetwork.trapAdmin.oidInvalid);
    expect(within(card).getAllByTestId('ndm-trap-override-row')).toHaveLength(1);
    fireEvent.change(oid, { target: { value: '1.3.6.1.4.1.9.0.1' } });
    fireEvent.click(within(card).getByTestId('ndm-trap-override-add'));
    const rows = within(card).getAllByTestId('ndm-trap-override-row');
    expect(rows).toHaveLength(2);
    fireEvent.click(within(rows[1] ?? card).getByTestId('ndm-trap-override-ignored'));
    fireEvent.click(within(card).getByTestId('ndm-trap-overrides-save'));
    await waitFor(() => {
      expect(stub.calls('PUT /api/v1/admin/network/traps/overrides')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('PUT /api/v1/admin/network/traps/overrides')[0]?.body).toEqual({
      overrides: [
        { trap_oid: '1.3.6.1.6.3.1.1.5.3', ignored: false, severity: 'warning' },
        { trap_oid: '1.3.6.1.4.1.9.0.1', ignored: true },
      ],
    });
    expect(
      await within(card).findByTestId('ndm-trap-overrides-saved', {}, FIND),
    ).toBeInTheDocument();
  });

  it('T-UI-ndm-36 the device form: connection test steps with reasons in words and the privacy suggestion', async () => {
    stub.on('GET /api/v1/admin/network/devices', () => envelope([]));
    stub.on('GET /api/v1/network/profiles', () => envelope(profilesBody()));
    stub.on('POST /api/v1/admin/network/devices/test', () =>
      envelope({
        ok: false,
        steps: [
          { step: 'address', ok: true, millis: 0, reason: null },
          { step: 'scope', ok: true, millis: 0, reason: null },
          { step: 'engine', ok: true, millis: 12, reason: null },
          { step: 'system', ok: false, millis: 3000, reason: 'usm_decryption_error' },
        ],
        suggestion: 'aes256-cisco',
        credential_id: 'c-1',
        profile: null,
        missing_oids: 0,
        sys_name: null,
        sys_descr: null,
        sys_object_id: null,
      }),
    );
    stub.on('POST /api/v1/admin/network/devices', () =>
      envelope(adminDevice('d-9', '509', '10.0.0.9'), {}, 201),
    );
    await openAdmin('?tab=devices');
    fireEvent.click(await screen.findByTestId('ndm-admin-add', {}, FIND));
    const form = await screen.findByTestId('ndm-device-form', {}, FIND);
    expect(within(form).getByTestId('ndm-device-test-run')).toBeDisabled();
    fireEvent.change(within(form).getByTestId('ndm-device-form-address'), {
      target: { value: '10.0.0.9' },
    });
    fireEvent.click(within(form).getByTestId('ndm-device-test-run'));
    const steps = await within(form).findAllByTestId('ndm-device-test-step', {}, FIND);
    expect(stub.calls('POST /api/v1/admin/network/devices/test')[0]?.body).toEqual({
      address: '10.0.0.9',
      port: 161,
    });
    expect(steps.map((s) => s.getAttribute('data-ok'))).toEqual(['true', 'true', 'true', 'false']);
    expect(steps[3]).toHaveTextContent(enNetwork.test.step.system);
    expect(steps[3]).toHaveTextContent(enNetwork.reason.usm_decryption_error.text);
    expect(within(form).getByTestId('ndm-device-test-result')).toHaveTextContent(
      enNetwork.test.failed,
    );
    expect(within(form).getByTestId('ndm-device-test-suggestion')).toHaveTextContent(
      'aes256-cisco',
    );
    fireEvent.click(within(form).getByTestId('ndm-device-form-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/network/devices')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/network/devices')[0]?.body).toMatchObject({
      address: '10.0.0.9',
      port: 161,
      namespace: 'default',
      enabled: true,
      ping: { method: 'auto' },
    });
    // No upstream devices for a device not saved yet.
    expect(stub.calls('PUT /api/v1/admin/network/devices/d-9/dependencies')).toHaveLength(0);
  });

  it('T-UI-ndm-36 dependencies: the device page link opens its form with the upstream devices; removing one saves the list', async () => {
    stub.on('GET /api/v1/admin/network/devices', () =>
      envelope([
        adminDevice(`d-${DEV_CORE}`, DEV_CORE, 'core-sw-1'),
        adminDevice(`d-${DEV_EDGE}`, DEV_EDGE, 'edge-fw-1'),
      ]),
    );
    stub.on('GET /api/v1/network/profiles', () => envelope(profilesBody()));
    stub.on(`GET /api/v1/admin/network/devices/d-${DEV_CORE}/dependencies`, () =>
      envelope({ parents: [deviceRef(DEV_EDGE, 'edge-fw-1')] }),
    );
    stub.on(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`, () =>
      envelope(adminDevice(`d-${DEV_CORE}`, DEV_CORE, 'core-sw-1')),
    );
    stub.on(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}/dependencies`, () =>
      envelope({ parents: [] }),
    );
    const { app } = await openAdmin(`?tab=devices&edit=d-${DEV_CORE}`);
    const form = await screen.findByTestId('ndm-device-form', {}, FIND);
    expect(within(form).getByTestId('ndm-device-form-address')).toHaveValue('10.0.0.1');
    const parent = await within(form).findByTestId('ndm-device-form-parent', {}, FIND);
    expect(parent).toHaveTextContent('edge-fw-1');
    fireEvent.click(
      within(parent).getByRole('button', { name: enNetwork.admin.form.removeParent }),
    );
    expect(within(form).queryByTestId('ndm-device-form-parent')).toBeNull();
    fireEvent.click(within(form).getByTestId('ndm-device-form-save'));
    await waitFor(() => {
      expect(
        stub.calls(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}/dependencies`),
      ).toHaveLength(1);
    }, FIND);
    expect(
      stub.calls(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}/dependencies`)[0]?.body,
    ).toEqual({ parents: [] });
    await waitFor(() => {
      expect(app.url()).not.toContain('edit=');
    }, FIND);
  });

  it('T-UI-ndm-36 recommended network alert rules: which exist, creating the missing ones', async () => {
    stub.on('GET /api/v1/admin/network/recommended-rules', () =>
      envelope({
        devices: 3,
        missing: 2,
        show_hint: true,
        templates: [
          { key: 'ndm_device_down', name: 'NDM device down', recommended: true, created: true },
          { key: 'ndm_link_down', name: 'NDM link down', recommended: true, created: false },
          { key: 'ndm_future', name: 'Future template', recommended: false, created: false },
        ],
      }),
    );
    stub.on('POST /api/v1/admin/network/recommended-rules/apply', () =>
      envelope({
        created: ['ndm_link_down'],
        skipped: [{ key: 'ndm_device_down', reason: 'exists' }],
      }),
    );
    await openAdmin('?tab=rules');
    const table = await screen.findByTestId('ndm-rules-table', {}, FIND);
    expect(table.querySelector('tr[data-key="ndm_device_down"]')).toHaveAttribute(
      'data-created',
      'true',
    );
    expect(table.querySelector('tr[data-key="ndm_link_down"]')).toHaveTextContent(
      enNetwork.rules.template.ndm_link_down,
    );
    // A template the UI does not know keeps the server's name.
    expect(table.querySelector('tr[data-key="ndm_future"]')).toHaveTextContent('Future template');
    const apply = screen.getByTestId('ndm-rules-apply');
    expect(apply).toHaveTextContent('Create 2 missing rule sets');
    fireEvent.click(apply);
    expect(await screen.findByTestId('ndm-rules-applied', {}, FIND)).toHaveTextContent(
      'Created 1 rules; 1 templates skipped because their rules exist.',
    );
    expect(stub.calls('POST /api/v1/admin/network/recommended-rules/apply')[0]?.body).toEqual({});
  });

  it('T-UI-ndm-30 deleting a credential in use says how many devices use it', async () => {
    stub.on('DELETE /api/v1/admin/network/credentials/c-1', () => noContent());
    await openAdmin('?tab=credentials');
    await waitFor(() => {
      expect(credentialRowEl('c-1')).toBeInTheDocument();
    }, FIND);
    fireEvent.click(within(credentialRowEl('c-1')).getByTestId('ndm-credential-delete'));
    const impact = await screen.findByTestId('admin-confirm-impact', {}, FIND);
    expect(impact).toHaveTextContent(
      'core-readonly2 devices use this credential; they fall back to automatic selection.',
    );
    fireEvent.click(screen.getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls('DELETE /api/v1/admin/network/credentials/c-1')).toHaveLength(1);
    }, FIND);
  });

  it('T-UI-ndm-37 the device form: the device’s teams checked, changed and sent as the complete list; a new device sends none', async () => {
    const teamA = 'a0000000-0000-4000-8000-00000000000a';
    const teamB = 'b0000000-0000-4000-8000-00000000000b';
    stub.on('GET /api/v1/admin/teams', () =>
      envelope([adminTeam(teamA, 'Network ops'), adminTeam(teamB, XSS_PAYLOADS[0] ?? '<b>x</b>')]),
    );
    stub.on('GET /api/v1/admin/network/devices', () =>
      envelope([
        adminDevice(`d-${DEV_CORE}`, DEV_CORE, 'core-sw-1', {
          teams: [{ id: teamA, name: 'Network ops' }],
        }),
      ]),
    );
    stub.on('GET /api/v1/network/profiles', () => envelope(profilesBody()));
    stub.on(`GET /api/v1/admin/network/devices/d-${DEV_CORE}/dependencies`, () =>
      envelope({ parents: [] }),
    );
    stub.on(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`, () =>
      envelope(adminDevice(`d-${DEV_CORE}`, DEV_CORE, 'core-sw-1')),
    );
    stub.on('POST /api/v1/admin/network/devices', () =>
      envelope(adminDevice('d-9', '509', '10.0.0.9'), {}, 201),
    );
    await openAdmin(`?tab=devices&edit=d-${DEV_CORE}`);
    const form = await screen.findByTestId('ndm-device-form', {}, FIND);
    const field = within(form).getByTestId('ndm-device-teams');
    expect(field).toHaveTextContent(enNetwork.admin.form.teamsHelp);
    const checkA = await within(field).findByTestId(`ndm-device-team-${teamA}`, {}, FIND);
    const checkB = within(field).getByTestId(`ndm-device-team-${teamB}`);
    expect(checkA).toBeChecked();
    expect(checkB).not.toBeChecked();
    expect(findInjectedMarkup(field)).toEqual([]);
    fireEvent.click(checkB);
    fireEvent.click(within(form).getByTestId('ndm-device-form-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`PUT /api/v1/admin/network/devices/d-${DEV_CORE}`)[0]?.body).toMatchObject({
      address: '10.0.0.1',
      teams: [teamA, teamB],
    });

    await waitFor(() => {
      expect(screen.queryByTestId('ndm-device-form')).toBeNull();
    }, FIND);
    fireEvent.click(await screen.findByTestId('ndm-admin-add', {}, FIND));
    const added = await screen.findByTestId('ndm-device-form', {}, FIND);
    expect(
      await within(added).findByTestId(`ndm-device-team-${teamA}`, {}, FIND),
    ).not.toBeChecked();
    fireEvent.change(within(added).getByTestId('ndm-device-form-address'), {
      target: { value: '10.0.0.9' },
    });
    fireEvent.click(within(added).getByTestId('ndm-device-form-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/network/devices')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/network/devices')[0]?.body).toMatchObject({
      address: '10.0.0.9',
      teams: [],
    });
  });

  it('T-UI-ndm-37 at most 16 teams per device: the rest are disabled and the limit is said; the CSV header names the teams column', async () => {
    const many = Array.from({ length: 18 }, (_, i) =>
      adminTeam(`c0000000-0000-4000-8000-0000000000${String(i + 10)}`, `team-${String(i + 10)}`),
    );
    stub.on('GET /api/v1/admin/teams', () => envelope(many));
    stub.on('GET /api/v1/admin/network/devices', () => envelope([]));
    stub.on('GET /api/v1/network/profiles', () => envelope(profilesBody()));
    await openAdmin('?tab=devices');
    fireEvent.click(await screen.findByTestId('ndm-admin-add', {}, FIND));
    const form = await screen.findByTestId('ndm-device-form', {}, FIND);
    const field = within(form).getByTestId('ndm-device-teams');
    // More than eight teams: a search box narrows the list.
    expect(
      await within(field).findByTestId('ndm-device-teams-search', {}, FIND),
    ).toBeInTheDocument();
    for (const team of many.slice(0, 16)) {
      fireEvent.click(within(field).getByTestId(`ndm-device-team-${team.id}`));
    }
    expect(within(field).getByTestId('ndm-device-teams-full')).toHaveTextContent(
      'At most 16 teams per device.',
    );
    const rest = many
      .slice(16)
      .map((team) => within(field).getByTestId(`ndm-device-team-${team.id}`));
    for (const box of rest) {
      expect(box).toBeDisabled();
    }
    expect(within(field).getByTestId(`ndm-device-team-${many[0]?.id ?? ''}`)).toBeEnabled();
    fireEvent.click(within(form).getByTestId('ndm-device-form-cancel'));

    fireEvent.click(await screen.findByTestId('ndm-admin-import', {}, FIND));
    const drawer = await screen.findByTestId('ndm-import', {}, FIND);
    expect(within(drawer).getByTestId('ndm-import-csv')).toHaveValue(
      'address,port,namespace,name,credential,profile,tags,teams\n',
    );
    expect(drawer).toHaveTextContent("teams is optional: team names separated by ';'");
  });
  it('T-UI-428 the topology map shortcut opens the registration form with the neighbour address', async () => {
    stub.on('GET /api/v1/admin/network/devices', () => envelope([]));
    stub.on('GET /api/v1/network/profiles', () => envelope(profilesBody()));
    const { app } = await openAdmin('?tab=devices&register=10.20.30.40');
    const form = await screen.findByTestId('ndm-device-form', {}, FIND);
    expect(within(form).getByTestId('ndm-device-form-address')).toHaveValue('10.20.30.40');
    fireEvent.click(within(form).getByTestId('ndm-device-form-cancel'));
    await waitFor(() => {
      expect(screen.queryByTestId('ndm-device-form')).toBeNull();
    }, FIND);
    // Closing drops the shortcut from the address (a reload does not open the form again).
    await waitFor(() => {
      expect(new URL(app.url(), 'http://x').searchParams.get('register')).toBeNull();
    }, FIND);
  });

  it('T-UI-428 register=1 opens an empty registration form; a value that is not an address is ignored', async () => {
    stub.on('GET /api/v1/admin/network/devices', () => envelope([]));
    stub.on('GET /api/v1/network/profiles', () => envelope(profilesBody()));
    const first = await openAdmin('?tab=devices&register=1');
    const form = await screen.findByTestId('ndm-device-form', {}, FIND);
    expect(within(form).getByTestId('ndm-device-form-address')).toHaveValue('');
    first.app.unmount();
    await openAdmin('?tab=devices&register=%3Cimg%3E');
    await screen.findByTestId('ndm-admin-panel-devices', {}, FIND);
    expect(screen.queryByTestId('ndm-device-form')).toBeNull();
  });
});
