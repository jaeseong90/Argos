// SPDX-License-Identifier: Apache-2.0
//
// T-UI-677~697: Administration > Integrations > Host agents, remote settings (docs/27 §3.3.11,
// §3.3.13, ADR-0011 C-342, C-345 (1)): the option builder (fields → option lines in the server's
// order, stored lines → fields, the server's problems and warnings placed at the field of their
// line), the collection profiles (list with version, use and who changed it; the editor's preview
// of the option lines and the rendered configuration; problems block the save, warnings do not and
// come back after the save; a concurrent change is a conflict with a reload; a refused save puts
// the 400 details at the fields; delete refused while in use), bulk assignment to hosts, a token's
// default profile at issue and later, the reporting hosts' settings and outdated version, and the
// install guide's remote mode (`--api-url`, the local policy flags, `--telemetry-port`, the
// firewall note, the upgrade one-liner and the supported systems with Amazon Linux 2's limits).
// Collected and operator strings are text; no token reaches storage.
// Requirements (test/README.md §5): { type: 'req', description: 'C-342' }, { type: 'req', description: 'C-345' }, { type: 'req', description: 'SEC-60' }, { type: 'req', description: 'SEC-142' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
  type StubRequest,
} from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import {
  isApiUrl,
  isLogPattern,
  isLogRoot,
  isTelemetryPort,
  telemetryPortOf,
} from '../../../api/admin/hostAgents';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import enInfra from '../../../locales/en/infra.json';
import {
  defaultProfile,
  HOST_DOWN,
  HOST_ROCKY,
  hostAgentConfig,
  hostAgentProfile,
  hostAgentRow,
  hostSettings,
  hostToken,
  PROFILE_DEFAULT,
  PROFILE_WEB,
  profilePreview,
  TOKEN_ID,
} from '../../infra/testing/fixtures';

import {
  buildOptions,
  detailNotes,
  EMPTY_PROFILE_FIELDS,
  fieldsFromLines,
  notesByField,
} from './profileOptions';

let stub: ApiStub;
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const ISSUED_TOKEN = 'argos_h_ab12_9f8e7d6c5b4a39281706f5e4d3c2b1a0'; // gitleaks:allow (fake test token)
const PROFILES = '/api/v1/admin/host-agents/profiles';
const PREVIEW = 'POST /api/v1/admin/host-agents/profiles/preview';
const CONFIG = 'GET /api/v1/admin/host-agents/config';
const PROCESS_MESSAGE = 'a process name is 1 to 64 letters, digits, ".", "_" or "-"';
const ROOT_MESSAGE = 'hosts refuse this path unless their local policy allows its directory';

/** The preview of an option text: its lines; a `--process` with a space is a problem. */
function previewOf(request: StubRequest): Response {
  const text = (request.body as { options?: string }).options ?? '';
  const lines = text.split('\n').filter((line) => line !== '');
  const problems = lines.flatMap((line, i) =>
    line.startsWith('--process ') && line.slice('--process '.length).includes(' ')
      ? [{ line: i + 1, option: '--process', code: 'process_invalid', message: PROCESS_MESSAGE }]
      : [],
  );
  const warnings = lines.flatMap((line, i) =>
    line.startsWith('--log /srv2/')
      ? [{ line: i + 1, option: '--log', code: 'log_root_not_default', message: ROOT_MESSAGE }]
      : [],
  );
  return envelope(
    profilePreview({
      valid: problems.length === 0,
      lines: problems.length === 0 ? lines : [],
      problems,
      warnings,
      config: problems.length === 0 ? `receivers:\n  # ${String(lines.length)} options\n` : null,
    }),
  );
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('GET /api/v1/admin/host-agents/tokens', () =>
    envelope([hostToken({ default_profile_id: PROFILE_WEB })]),
  );
  stub.on('GET /api/v1/admin/host-agents', () =>
    envelope([
      hostAgentRow(HOST_ROCKY, 'rocky-web-1', { settings: hostSettings() }),
      hostAgentRow(HOST_DOWN, 'rocky-db-1', {
        up: false,
        agent_version: '0.150.0',
        agent_outdated: true,
        settings: hostSettings({
          profile_id: PROFILE_DEFAULT,
          profile_name: 'Default',
          profile_source: 'default',
          desired_version: 4,
          applied_version: 3,
          sync_state: 'rejected',
          reason: 'log path /srv2/x.log is outside the local policy',
        }),
      }),
    ]),
  );
  stub.on(`GET ${PROFILES}`, () => envelope([defaultProfile(), hostAgentProfile()]));
  stub.on(PREVIEW, previewOf);
  stub.on(CONFIG, () => envelope(hostAgentConfig()));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

async function openHosts(): Promise<void> {
  signedIn(stub, { roles: ['admin'] });
  renderApp('/admin/integrations?tab=hosts');
  await screen.findByTestId('infra-host-profiles', {}, FIND);
}

function type(testId: string, value: string): void {
  fireEvent.change(screen.getByTestId(testId), { target: { value } });
}

function lastBody(route: string): Record<string, unknown> {
  const last = stub.calls(route).at(-1);
  if (last === undefined) throw new Error(`no ${route}`);
  return last.body as Record<string, unknown>;
}

async function rowMenu(row: HTMLElement): Promise<HTMLElement> {
  fireEvent.click(within(row).getByTestId('row-actions-more'));
  return screen.findByTestId('row-actions-menu', {}, FIND);
}

async function profileRow(profileId: string): Promise<HTMLElement> {
  const card = screen.getByTestId('infra-host-profiles');
  return waitFor(() => {
    const row = card.querySelector<HTMLElement>(`[data-profile-id="${profileId}"]`);
    if (row === null) throw new Error(`no row ${profileId}`);
    return row;
  }, FIND);
}

async function pick(selectTestId: string, optionTestId: string): Promise<void> {
  fireEvent.mouseDown(within(screen.getByTestId(selectTestId)).getByRole('combobox'));
  fireEvent.click(await screen.findByTestId(optionTestId, {}, FIND));
}

/** Every value a storage holds, joined. */
function storedValues(storage: Storage): string {
  const out: string[] = [];
  for (let i = 0; i < storage.length; i += 1) {
    const key = storage.key(i);
    if (key !== null) out.push(key, storage.getItem(key) ?? '');
  }
  return out.join('\n');
}

describe('T-UI-677~679 option builder', () => {
  it('T-UI-677 fields become option lines in the server order, each line remembering its field', () => {
    const built = buildOptions({
      ...EMPTY_PROFILE_FIELDS,
      customStatsd: '8126',
      httpChecks: 'health=http://127.0.0.1:8080/health\n\n',
      journald: true,
      journaldUnits: 'sshd.service, crond.service',
      nginxErrorLogs: '/var/log/nginx/error.log',
      logs: '/var/log/app/*.log=app\n/opt/x/out.log',
      nginxStatusUrls: 'http://127.0.0.1/nginx_status',
      processes: ' java \nnginx=^nginx$',
      topProcesses: '10',
      env: ' prod ',
      customOtlp: true,
    });
    expect(built.text).toBe(
      [
        '--env prod',
        '--top-processes 10',
        '--process java',
        '--process nginx=^nginx$',
        '--nginx-status-url http://127.0.0.1/nginx_status',
        '--log /var/log/app/*.log=app',
        '--log /opt/x/out.log',
        '--nginx-error-log /var/log/nginx/error.log',
        '--journald=sshd.service,crond.service',
        '--http-check health=http://127.0.0.1:8080/health',
        '--custom-metrics-otlp',
        '--custom-metrics-statsd 8126',
        '',
      ].join('\n'),
    );
    expect(built.lineFields).toEqual([
      'env',
      'topProcesses',
      'processes',
      'processes',
      'nginxStatusUrls',
      'logs',
      'logs',
      'nginxErrorLogs',
      'journald',
      'httpChecks',
      'customOtlp',
      'customStatsd',
    ]);
    // Journal of every unit; nothing at all is an empty text.
    expect(buildOptions({ ...EMPTY_PROFILE_FIELDS, journald: true }).text).toBe('--journald\n');
    expect(buildOptions(EMPTY_PROFILE_FIELDS)).toEqual({ text: '', lineFields: [] });
  });

  it('T-UI-678 stored lines read back into the fields; a line without a field is kept as it is', () => {
    const fields = fieldsFromLines([
      '--env prod',
      '--top-processes 5',
      '--process java=^java$',
      '--process app.server=^app\\.server$',
      '--process web=^nginx|httpd$',
      '--log /var/log/app/*.log=file',
      '--log /var/log/b.log=bee',
      '--nginx-access-log /var/log/nginx/access.log',
      '--journald=sshd.service,crond.service',
      '--http-check health=http://127.0.0.1/h',
      '--custom-metrics-otlp',
      '--custom-metrics-statsd 8125',
      '--unknown-option x',
    ]);
    expect(fields).toEqual({
      env: 'prod',
      topProcesses: '5',
      processes: 'java\napp.server\nweb=^nginx|httpd$',
      nginxStatusUrls: '',
      logs: '/var/log/app/*.log\n/var/log/b.log=bee',
      nginxAccessLogs: '/var/log/nginx/access.log',
      nginxErrorLogs: '',
      journald: true,
      journaldUnits: 'sshd.service,crond.service',
      httpChecks: 'health=http://127.0.0.1/h',
      customOtlp: true,
      customStatsd: '8125',
      other: '--unknown-option x',
    });
    // Read back and built again, the lines are the same options.
    expect(buildOptions(fields).text).toContain('--process java\n');
    expect(buildOptions(fields).text).toContain('--unknown-option x\n');
    expect(fieldsFromLines(['--journald'])).toMatchObject({ journald: true, journaldUnits: '' });
  });

  it('T-UI-679 problems and warnings go to the field of their line; save details use the preview texts', () => {
    const built = buildOptions({
      ...EMPTY_PROFILE_FIELDS,
      env: 'prod',
      processes: 'bad name',
      logs: '/srv2/x.log',
    });
    const notes = notesByField(
      [
        { line: 2, option: '--process', code: 'process_invalid', message: 'bad process' },
        { line: 3, option: '--log', code: 'log_root_not_default', message: 'refused root' },
        { line: 0, option: '', code: 'too_large', message: 'too large' },
        { line: 9, option: '', code: 'line_invalid', message: 'past the end' },
      ],
      built.lineFields,
    );
    expect(notes.processes).toEqual([{ line: 2, code: 'process_invalid', message: 'bad process' }]);
    expect(notes.logs?.[0]?.code).toBe('log_root_not_default');
    expect(notes.general?.map((n) => n.code)).toEqual(['too_large', 'line_invalid']);
    // A save's 400 details: options[<line>] with the code; the preview's text when it knows it.
    expect(
      detailNotes(
        [
          { field: 'options[2]', reason: 'process_invalid' },
          { field: 'options[3]', reason: 'duplicate' },
          { field: 'name', reason: 'invalid' },
        ],
        [{ line: 2, option: '--process', code: 'process_invalid', message: 'bad process' }],
      ),
    ).toEqual([
      { line: 2, option: '--process', code: 'process_invalid', message: 'bad process' },
      { line: 3, option: '', code: 'duplicate', message: 'duplicate' },
    ]);
  });
});

describe('T-UI-680~687 collection profiles', () => {
  it('T-UI-680 lists the profiles: Default first and built in, version, use and who changed it; Default cannot be deleted', async () => {
    await openHosts();
    const card = screen.getByTestId('infra-host-profiles');
    const rows = await within(card).findAllByTestId('data-table-row', {}, FIND);
    expect(rows[0]).toHaveAttribute('data-profile-id', PROFILE_DEFAULT);
    expect(rows[0]).toHaveAttribute('data-built-in', 'true');
    expect(rows[0]).toHaveTextContent(enInfra.hostAdmin.profile.builtIn);
    expect(rows[0]).toHaveTextContent(enInfra.hostAdmin.profile.bySystem);
    const web = await profileRow(PROFILE_WEB);
    expect(within(web).getByTestId('infra-host-profile-version')).toHaveTextContent('v3');
    expect(web).toHaveTextContent('nginx front ends');
    expect(within(web).getByTestId('infra-host-profile-updated')).toHaveTextContent('by admin');
    const menu = await rowMenu(rows[0] as HTMLElement);
    expect(within(menu).getByTestId('infra-host-profile-edit')).toBeInTheDocument();
    expect(within(menu).queryByTestId('infra-host-profile-delete')).toBeNull();
  });

  it('T-UI-681 the editor builds the option lines and previews them with the configuration a host renders', async () => {
    stub.on(`POST ${PROFILES}`, () => envelope(hostAgentProfile({ id: PROFILE_WEB, version: 1 })));
    await openHosts();
    fireEvent.click(screen.getByTestId('infra-host-profile-new'));
    const form = await screen.findByTestId('infra-host-profile-form', {}, FIND);
    expect(
      await within(form).findByTestId('infra-host-profile-preview-empty', {}, FIND),
    ).toHaveTextContent(enInfra.hostAdmin.profile.previewEmpty);
    type('infra-host-profile-name', 'web');
    type('infra-host-profile-env', 'prod');
    type('infra-host-profile-processes', 'java');
    type('infra-host-profile-top', '10');
    fireEvent.click(within(form).getByTestId('infra-host-profile-journald'));
    type('infra-host-profile-journald-units', 'sshd.service');
    type('infra-host-profile-checks', 'health=http://127.0.0.1:8080/health');
    fireEvent.click(within(form).getByTestId('infra-host-profile-otlp'));
    type('infra-host-profile-statsd', '8126');
    const expected = [
      '--env prod',
      '--top-processes 10',
      '--process java',
      '--journald=sshd.service',
      '--http-check health=http://127.0.0.1:8080/health',
      '--custom-metrics-otlp',
      '--custom-metrics-statsd 8126',
      '',
    ].join('\n');
    // One request for the settled text, not one per keystroke.
    await waitFor(() => {
      expect(lastBody(PREVIEW)).toEqual({ options: expected });
    }, FIND);
    expect(stub.calls(PREVIEW).length).toBeLessThanOrEqual(3);
    const lines = await within(form).findByTestId('infra-host-profile-preview-lines', {}, FIND);
    expect(lines).toHaveTextContent('--custom-metrics-statsd 8126');
    expect(within(form).getByTestId('infra-host-profile-preview-config')).toHaveTextContent(
      '7 options',
    );
    fireEvent.click(within(form).getByTestId('infra-host-profile-save'));
    await waitFor(() => {
      expect(lastBody(`POST ${PROFILES}`)).toEqual({
        name: 'web',
        description: '',
        options: expected,
      });
    }, FIND);
    expect(await screen.findByTestId('infra-host-profile-saved', {}, FIND)).toHaveTextContent(
      'Saved as version 1',
    );
  });

  it('T-UI-682 a problem the server finds is shown at the field of its line and blocks the save', async () => {
    await openHosts();
    fireEvent.click(screen.getByTestId('infra-host-profile-new'));
    const form = await screen.findByTestId('infra-host-profile-form', {}, FIND);
    type('infra-host-profile-name', 'web');
    type('infra-host-profile-env', 'prod');
    type('infra-host-profile-processes', 'java\nbad name');
    const problem = await within(form).findByTestId(
      'infra-host-profile-processes-problem',
      {},
      FIND,
    );
    expect(problem).toHaveAttribute('data-line', '3');
    expect(problem).toHaveAttribute('data-code', 'process_invalid');
    expect(problem).toHaveTextContent(`Line 3: ${PROCESS_MESSAGE}`);
    expect(within(form).queryByTestId('infra-host-profile-env-problem')).toBeNull();
    expect(within(form).getByTestId('infra-host-profile-invalid')).toHaveTextContent(
      '1 problem: fix it before saving.',
    );
    expect(within(form).getByTestId('infra-host-profile-save')).toBeDisabled();
    // Fixed: the problem goes and the save is possible again.
    type('infra-host-profile-processes', 'java');
    await waitFor(() => {
      expect(within(form).queryByTestId('infra-host-profile-processes-problem')).toBeNull();
    }, FIND);
    expect(within(form).getByTestId('infra-host-profile-save')).toBeEnabled();
  });

  it('T-UI-683 a warning is shown at its field without blocking; the saved profile lists the save-time warnings', async () => {
    const warning = {
      line: 1,
      option: '--log',
      code: 'log_root_not_default',
      message: ROOT_MESSAGE,
    };
    stub.on(`POST ${PROFILES}`, () =>
      envelope(hostAgentProfile({ name: 'odd', version: 1, warnings: [warning] })),
    );
    await openHosts();
    fireEvent.click(screen.getByTestId('infra-host-profile-new'));
    const form = await screen.findByTestId('infra-host-profile-form', {}, FIND);
    type('infra-host-profile-name', 'odd');
    type('infra-host-profile-logs', '/srv2/app/x.log');
    const note = await within(form).findByTestId('infra-host-profile-logs-warning', {}, FIND);
    expect(note).toHaveAttribute('data-code', 'log_root_not_default');
    expect(note).toHaveTextContent(ROOT_MESSAGE);
    expect(within(form).getByTestId('infra-host-profile-save')).toBeEnabled();
    fireEvent.click(within(form).getByTestId('infra-host-profile-save'));
    const saved = await screen.findByTestId('infra-host-profile-saved', {}, FIND);
    expect(saved).toHaveTextContent('Saved as version 1');
    expect(saved).toHaveTextContent(enInfra.hostAdmin.profile.savedWarnings);
    expect(within(saved).getByTestId('infra-host-profile-saved-warning')).toHaveTextContent(
      `Line 1: ${ROOT_MESSAGE}`,
    );
    expect(screen.queryByTestId('infra-host-profile-form')).toBeNull();
  });

  it('T-UI-684 editing reads the stored lines into the fields and saves with the version it was made on', async () => {
    stub.on(`PUT ${PROFILES}/${PROFILE_WEB}`, () => envelope(hostAgentProfile({ version: 4 })));
    await openHosts();
    const menu = await rowMenu(await profileRow(PROFILE_WEB));
    fireEvent.click(within(menu).getByTestId('infra-host-profile-edit'));
    const form = await screen.findByTestId('infra-host-profile-form', {}, FIND);
    expect(within(form).getByTestId('infra-host-profile-meta')).toHaveTextContent('v3');
    expect(within(form).getByTestId('infra-host-profile-meta')).toHaveTextContent('by admin');
    expect(within(form).getByTestId('infra-host-profile-meta')).toHaveTextContent(
      'used by 2 hosts and 1 tokens',
    );
    expect(within(form).getByTestId('infra-host-profile-env')).toHaveValue('prod');
    expect(within(form).getByTestId('infra-host-profile-processes')).toHaveValue('java');
    expect(within(form).getByTestId('infra-host-profile-logs')).toHaveValue('/var/log/app/*.log');
    expect(within(form).getByTestId('infra-host-profile-journald')).toBeChecked();
    expect(within(form).getByTestId('infra-host-profile-journald-units')).toHaveValue(
      'sshd.service',
    );
    type('infra-host-profile-env', 'staging');
    fireEvent.click(within(form).getByTestId('infra-host-profile-save'));
    await waitFor(() => {
      expect(lastBody(`PUT ${PROFILES}/${PROFILE_WEB}`)).toEqual({
        name: 'web',
        description: 'nginx front ends',
        options:
          '--env staging\n--process java\n--log /var/log/app/*.log\n--journald=sshd.service\n',
        version: 3,
      });
    }, FIND);
    expect(await screen.findByTestId('infra-host-profile-saved', {}, FIND)).toHaveTextContent(
      'Saved as version 4',
    );
  });

  it('T-UI-685 a change someone made meanwhile is a conflict: reload shows it and the save is made on the new version', async () => {
    let version = 3;
    stub.on(`PUT ${PROFILES}/${PROFILE_WEB}`, (request) =>
      (request.body as { version: number }).version === version
        ? envelope(hostAgentProfile({ version: version + 1 }))
        : errorBody(409, 'version_conflict', { details: [{ field: 'version', reason: 'stale' }] }),
    );
    stub.on(`GET ${PROFILES}/${PROFILE_WEB}`, () =>
      envelope(hostAgentProfile({ version, lines: ['--env qa'], updated_by: 'other-admin' })),
    );
    await openHosts();
    const menu = await rowMenu(await profileRow(PROFILE_WEB));
    fireEvent.click(within(menu).getByTestId('infra-host-profile-edit'));
    const form = await screen.findByTestId('infra-host-profile-form', {}, FIND);
    version = 4;
    fireEvent.click(within(form).getByTestId('infra-host-profile-save'));
    const conflict = await within(form).findByTestId('infra-host-profile-conflict', {}, FIND);
    expect(conflict).toHaveTextContent(enInfra.hostAdmin.profile.conflict);
    expect(within(form).getByTestId('infra-host-profile-save')).toBeDisabled();
    fireEvent.click(within(conflict).getByTestId('infra-host-profile-reload'));
    await waitFor(() => {
      expect(within(form).getByTestId('infra-host-profile-env')).toHaveValue('qa');
    }, FIND);
    expect(within(form).getByTestId('infra-host-profile-meta')).toHaveTextContent('v4');
    expect(within(form).getByTestId('infra-host-profile-meta')).toHaveTextContent('other-admin');
    expect(within(form).queryByTestId('infra-host-profile-conflict')).toBeNull();
    fireEvent.click(within(form).getByTestId('infra-host-profile-save'));
    await waitFor(() => {
      expect(lastBody(`PUT ${PROFILES}/${PROFILE_WEB}`)).toMatchObject({ version: 4 });
    }, FIND);
    expect(await screen.findByTestId('infra-host-profile-saved', {}, FIND)).toHaveTextContent(
      'Saved as version 5',
    );
  });

  it('T-UI-686 a refused save puts the 400 details at their fields; a name in use is named at the name', async () => {
    let refuse: 'options' | 'name' = 'options';
    stub.on(PREVIEW, (request) =>
      envelope(
        profilePreview({
          lines: (request.body as { options: string }).options.split('\n').filter((l) => l !== ''),
        }),
      ),
    );
    stub.on(`POST ${PROFILES}`, () =>
      refuse === 'options'
        ? errorBody(400, 'invalid_request', {
            details: [{ field: 'options[2]', reason: 'duplicate' }],
          })
        : errorBody(409, 'already_exists', {
            details: [{ field: 'name', reason: 'already_exists' }],
          }),
    );
    await openHosts();
    fireEvent.click(screen.getByTestId('infra-host-profile-new'));
    const form = await screen.findByTestId('infra-host-profile-form', {}, FIND);
    type('infra-host-profile-name', 'web');
    type('infra-host-profile-nginx-access', '/var/log/nginx/a.log\n/var/log/nginx/a.log');
    await within(form).findByTestId('infra-host-profile-preview-lines', {}, FIND);
    fireEvent.click(within(form).getByTestId('infra-host-profile-save'));
    const problem = await within(form).findByTestId(
      'infra-host-profile-nginx-access-problem',
      {},
      FIND,
    );
    expect(problem).toHaveAttribute('data-line', '2');
    expect(problem).toHaveAttribute('data-code', 'duplicate');
    refuse = 'name';
    type('infra-host-profile-nginx-access', '/var/log/nginx/a.log');
    await waitFor(() => {
      expect(within(form).queryByTestId('infra-host-profile-nginx-access-problem')).toBeNull();
    }, FIND);
    fireEvent.click(within(form).getByTestId('infra-host-profile-save'));
    expect(
      await within(form).findByTestId('infra-host-profile-name-error', {}, FIND),
    ).toHaveTextContent(enInfra.hostAdmin.profile.nameTaken);
  });

  it('T-UI-687 delete asks first; a profile still in use is refused with the reason', async () => {
    let inUse = true;
    stub.on(`DELETE ${PROFILES}/${PROFILE_WEB}`, () =>
      inUse
        ? errorBody(409, 'invalid_state', { details: [{ field: 'profile', reason: 'in_use' }] })
        : noContent(),
    );
    await openHosts();
    const menu = await rowMenu(await profileRow(PROFILE_WEB));
    fireEvent.click(within(menu).getByTestId('infra-host-profile-delete'));
    const dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    expect(stub.calls(`DELETE ${PROFILES}/${PROFILE_WEB}`)).toHaveLength(0);
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    expect(
      await within(dialog).findByTestId('infra-host-profile-delete-refused', {}, FIND),
    ).toHaveTextContent(enInfra.hostAdmin.profile.inUse);
    inUse = false;
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(screen.queryByTestId('admin-confirm')).toBeNull();
    }, FIND);
    expect(stub.calls(`DELETE ${PROFILES}/${PROFILE_WEB}`)).toHaveLength(2);
  });
});

describe('T-UI-688~692 assignment, token default and reporting hosts', () => {
  it('T-UI-688 assigns a profile to the chosen hosts in one request and says how many changed', async () => {
    stub.on('PUT /api/v1/admin/host-agents/profile-assignments', () =>
      envelope({ changed: 1, hosts: 2 }),
    );
    await openHosts();
    const menu = await rowMenu(await profileRow(PROFILE_WEB));
    fireEvent.click(within(menu).getByTestId('infra-host-profile-assign'));
    const drawer = await screen.findByTestId('infra-host-assign', {}, FIND);
    const hosts = await within(drawer).findAllByTestId('infra-host-assign-host', {}, FIND);
    expect(hosts).toHaveLength(2);
    // Each host shows its profile, where it comes from and its state.
    expect(drawer).toHaveTextContent('web (assigned)');
    expect(drawer).toHaveTextContent('Default (built-in Default)');
    expect(within(drawer).getByTestId('infra-host-assign-submit')).toBeDisabled();
    type('infra-host-assign-filter', 'db');
    expect(within(drawer).getAllByTestId('infra-host-assign-host')).toHaveLength(1);
    fireEvent.click(within(drawer).getByTestId('infra-host-assign-select-shown'));
    type('infra-host-assign-filter', '');
    expect(within(drawer).getByTestId('infra-host-assign-count')).toHaveTextContent(
      '1 host selected',
    );
    fireEvent.click(within(drawer).getByTestId('infra-host-assign-submit'));
    await waitFor(() => {
      expect(lastBody('PUT /api/v1/admin/host-agents/profile-assignments')).toEqual({
        entity_ids: [HOST_DOWN],
        profile_id: PROFILE_WEB,
      });
    }, FIND);
    expect(await within(drawer).findByTestId('infra-host-assign-done', {}, FIND)).toHaveTextContent(
      '1 host changed of 2.',
    );
  });

  it('T-UI-689 from the reporting hosts, "no profile of its own" removes the assignment of every selected host', async () => {
    stub.on('PUT /api/v1/admin/host-agents/profile-assignments', () =>
      envelope({ changed: 2, hosts: 2 }),
    );
    await openHosts();
    fireEvent.click(await screen.findByTestId('infra-host-agents-assign', {}, FIND));
    const drawer = await screen.findByTestId('infra-host-assign', {}, FIND);
    await within(drawer).findAllByTestId('infra-host-assign-host', {}, FIND);
    fireEvent.click(within(drawer).getByTestId('infra-host-assign-select-shown'));
    fireEvent.click(within(drawer).getByTestId('infra-host-assign-clear'));
    expect(within(drawer).getByTestId('infra-host-assign-submit')).toBeDisabled();
    fireEvent.click(within(drawer).getByTestId('infra-host-assign-select-shown'));
    fireEvent.click(within(drawer).getByTestId('infra-host-assign-submit'));
    await waitFor(() => {
      expect(lastBody('PUT /api/v1/admin/host-agents/profile-assignments')).toEqual({
        entity_ids: [HOST_DOWN, HOST_ROCKY],
      });
    }, FIND);
  });

  it('T-UI-690 a token is issued with a default profile; the built-in Default sends none', async () => {
    stub.on('POST /api/v1/admin/host-agents/tokens', () =>
      envelope({
        token_id: '44444444-4444-4555-8666-777777777777',
        name: 'web-prod',
        prefix: 'argos_h_ab12',
        token: ISSUED_TOKEN,
        expires_at: '2027-12-13T00:00:00.000Z',
        collector_address: 'argos.internal:9100',
        default_profile_id: PROFILE_WEB,
      }),
    );
    await openHosts();
    fireEvent.click(await screen.findByTestId('infra-host-token-issue', {}, FIND));
    await screen.findByTestId('infra-host-token-form', {}, FIND);
    type('infra-host-token-name', 'web-prod');
    await pick('infra-host-token-default-profile', `infra-host-profile-choice-${PROFILE_WEB}`);
    fireEvent.click(screen.getByTestId('infra-host-token-submit'));
    const issued = await screen.findByTestId('infra-host-token-issued', {}, FIND);
    expect(lastBody('POST /api/v1/admin/host-agents/tokens')).toEqual({
      name: 'web-prod',
      expires_in_days: 365,
      default_profile_id: PROFILE_WEB,
    });
    expect(storedValues(window.localStorage)).not.toContain(ISSUED_TOKEN);
    expect(storedValues(window.sessionStorage)).not.toContain(ISSUED_TOKEN);
    fireEvent.click(within(issued).getByTestId('infra-host-token-done'));
    fireEvent.click(await screen.findByTestId('infra-host-token-issue', {}, FIND));
    await screen.findByTestId('infra-host-token-form', {}, FIND);
    type('infra-host-token-name', 'plain');
    await pick('infra-host-token-default-profile', 'infra-host-profile-choice-default');
    fireEvent.click(screen.getByTestId('infra-host-token-submit'));
    await waitFor(() => {
      expect(lastBody('POST /api/v1/admin/host-agents/tokens')).toEqual({
        name: 'plain',
        expires_in_days: 365,
      });
    }, FIND);
  });

  it("T-UI-691 a token's default profile is in the list and is changed later; Default sends no profile", async () => {
    stub.on(`PUT /api/v1/admin/host-agents/tokens/${TOKEN_ID}/default-profile`, (request) =>
      envelope({
        token_id: TOKEN_ID,
        default_profile_id: (request.body as { profile_id?: string }).profile_id ?? null,
      }),
    );
    await openHosts();
    const tokens = screen.getByTestId('infra-host-tokens');
    await waitFor(() => {
      expect(within(tokens).getByTestId('infra-host-token-default')).toHaveTextContent('web');
    }, FIND);
    const row = within(tokens).getAllByTestId('data-table-row')[0] as HTMLElement;
    const menu = await rowMenu(row);
    fireEvent.click(within(menu).getByTestId('infra-host-token-default-action'));
    const dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    expect(within(dialog).getByTestId('admin-confirm-impact')).toHaveTextContent(
      enInfra.hostAdmin.token.defaultProfileImpact,
    );
    await pick('infra-host-token-default-choice', 'infra-host-profile-choice-default');
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(lastBody(`PUT /api/v1/admin/host-agents/tokens/${TOKEN_ID}/default-profile`)).toEqual(
        {},
      );
    }, FIND);
    await waitFor(() => {
      expect(screen.queryByTestId('admin-confirm')).toBeNull();
    }, FIND);
  });

  it('T-UI-692 reporting hosts show the profile and its sync state, and an outdated agent version', async () => {
    await openHosts();
    const agents = await screen.findByTestId('infra-host-agents', {}, FIND);
    await waitFor(() => {
      expect(within(agents).getAllByTestId('infra-host-agent-settings')).toHaveLength(2);
    }, FIND);
    const states = within(agents).getAllByTestId('infra-host-settings-state');
    const byState = new Map(states.map((s) => [s.getAttribute('data-state'), s]));
    expect(byState.get('applied')).toHaveTextContent('v3 applied');
    expect(byState.get('rejected')).toHaveTextContent('v4 rejected');
    expect(within(agents).getByTestId('infra-host-settings-rejected')).toBeInTheDocument();
    expect(within(agents).getAllByTestId('infra-host-agent-outdated')).toHaveLength(1);
    expect(within(agents).getByTestId('infra-host-agent-outdated')).toHaveTextContent(
      enInfra.host.agentOutdated,
    );
  });
});

describe('T-UI-693~696 install guide', () => {
  async function remote(): Promise<HTMLElement> {
    await openHosts();
    const install = await screen.findByTestId('infra-host-install', {}, FIND);
    fireEvent.click(within(install).getByTestId('infra-host-install-mode-remote'));
    return within(install).findByTestId('infra-host-install-remote', {}, FIND);
  }

  it('T-UI-693 remote mode asks for the Argos address, then the command holds the policy flags and the profile configuration', async () => {
    stub.on(CONFIG, (request) =>
      request.query.get('api_url') === null
        ? envelope(hostAgentConfig())
        : envelope(
            hostAgentConfig({
              mode: 'remote',
              config: 'receivers:\n  # profile web\n',
              install_command:
                'sudo sh install.sh --server argos.internal:9100 --token-file /root/argos-host-token --ec2 auto --api-url https://argos.internal --allow-log-root /var/app --deny-remote journald --package <otelcol-contrib rpm>',
            }),
          ),
    );
    const panel = await remote();
    const before = stub.calls(CONFIG).filter((c) => c.query.get('api_url') !== null).length;
    expect(before).toBe(0);
    expect(within(panel).getByTestId('infra-host-install-api-url-required')).toHaveTextContent(
      enInfra.hostAdmin.install.apiUrlRequired,
    );
    type('infra-host-install-api-url', 'https://argos.internal');
    type('infra-host-install-log-roots', '/var/app');
    type('infra-host-install-log-patterns', '*.json');
    fireEvent.click(within(panel).getByTestId('infra-host-install-deny-journald'));
    await pick('infra-host-install-profile', `infra-host-profile-choice-${PROFILE_WEB}`);
    await waitFor(() => {
      const query = stub.calls(CONFIG).at(-1)?.query;
      expect(query?.get('api_url')).toBe('https://argos.internal');
      expect(query?.getAll('allow_log_root')).toEqual(['/var/app']);
      expect(query?.getAll('allow_log_pattern')).toEqual(['*.json']);
      expect(query?.getAll('deny_remote')).toEqual(['journald']);
      expect(query?.get('profile_id')).toBe(PROFILE_WEB);
      // No collection option in remote mode: install.sh refuses them.
      expect(query?.getAll('process')).toEqual([]);
      expect(query?.get('env')).toBeNull();
    }, FIND);
    const command = await within(panel).findByTestId('infra-host-install-remote-command', {}, FIND);
    expect(command).toHaveTextContent('--api-url https://argos.internal');
    expect(command).toHaveTextContent('--deny-remote journald');
    expect(within(panel).getByTestId('infra-host-install-remote-config')).toHaveTextContent(
      'profile web',
    );
    // Back to local: the local form as before.
    fireEvent.click(screen.getByTestId('infra-host-install-mode-local'));
    expect(await screen.findByTestId('infra-host-install-local', {}, FIND)).toBeInTheDocument();
    expect(screen.getByTestId('infra-host-install-processes')).toHaveValue('java');
  });

  it('T-UI-694 remote values the server refuses are named before a request; a value it refuses anyway is named at its field', async () => {
    stub.on(CONFIG, (request) =>
      request.query.get('api_url') === null
        ? envelope(hostAgentConfig())
        : errorBody(400, 'invalid_request', {
            details: [{ field: 'allow_log_pattern', reason: 'invalid' }],
          }),
    );
    const panel = await remote();
    type('infra-host-install-api-url', 'ftp://argos.internal');
    expect(within(panel).getByTestId('infra-host-install-remote-apiUrl-error')).toHaveTextContent(
      enInfra.hostAdmin.install.apiUrlError,
    );
    type('infra-host-install-api-url', 'http://argos.internal');
    expect(within(panel).getByTestId('infra-host-install-remote-apiUrl-error')).toBeInTheDocument();
    type('infra-host-install-api-url', 'https://argos.internal');
    type('infra-host-install-log-roots', '/proc/self');
    expect(
      within(panel).getByTestId('infra-host-install-remote-logRoot-error'),
    ).toBeInTheDocument();
    type('infra-host-install-log-roots', '');
    type('infra-host-install-log-patterns', '*');
    expect(
      within(panel).getByTestId('infra-host-install-remote-logPattern-error'),
    ).toBeInTheDocument();
    await new Promise((resolve) => setTimeout(resolve, 600));
    expect(stub.calls(CONFIG).filter((c) => c.query.get('api_url') !== null)).toHaveLength(0);
    type('infra-host-install-log-patterns', 'app.[0-9]');
    expect(
      await within(panel).findByTestId('infra-host-install-remote-logPattern-error', {}, FIND),
    ).toHaveTextContent(enInfra.hostAdmin.install.remoteServerError);
    // The client rules are the server's (HostAgentsController API_URL, LOG_ROOT, LOG_PATTERN).
    expect(isApiUrl('https://argos.example.com:8443/argos', false)).toBe(true);
    expect(isApiUrl('http://argos.example.com', true)).toBe(true);
    expect(isApiUrl('https://user@argos.example.com', false)).toBe(false);
    expect(isApiUrl('https://argos.example.com/?x=1', false)).toBe(false);
    for (const ok of ['/var/app', '/srv/app-logs', '/opt/x.y'])
      expect(isLogRoot(ok), ok).toBe(true);
    for (const bad of ['/', '/root', '/root/x', '/home/u/.ssh', '/proc', '/var//x', '/x/', 'rel'])
      expect(isLogRoot(bad), bad).toBe(false);
    for (const ok of ['*.json', 'app.[0-9]', 'trace_*']) expect(isLogPattern(ok), ok).toBe(true);
    for (const bad of ['*', '*?', '[]', 'a/b', 'x y']) expect(isLogPattern(bad), bad).toBe(false);
  });

  it('T-UI-695 the telemetry port is the telemetry_port parameter in both modes: the command and configuration come from the server as they are; a bad port is named and not sent', async () => {
    expect(isTelemetryPort(18888)).toBe(true);
    for (const bad of [80, 1023, 4317, 4318, 65536])
      expect(isTelemetryPort(bad), String(bad)).toBe(false);
    expect(telemetryPortOf('')).toBeNull();
    expect(telemetryPortOf(' 08888 ')).toBe(8888);
    for (const bad of ['4317', '1023', '65536', 'x', '1e4'])
      expect(telemetryPortOf(bad), bad).toBeNaN();
    // The stub answers like the server (HostAgentsController): with telemetry_port the command has
    // --telemetry-port before --package and the configuration uses the port; 19999 stands for a
    // port the server refuses (a field-level 400).
    stub.on(CONFIG, (request) => {
      const port = request.query.get('telemetry_port');
      if (port === '19999')
        return errorBody(400, 'invalid_request', {
          details: [{ field: 'telemetry_port', reason: 'invalid' }],
        });
      const remote = request.query.get('api_url') !== null;
      return envelope(
        hostAgentConfig({
          mode: remote ? 'remote' : 'local',
          config: `service:\n  telemetry:\n    port: ${port ?? '8888'}\n`,
          install_command:
            'sudo sh install.sh --server argos.internal:9100 --token-file /root/argos-host-token --ec2 auto' +
            (remote ? ' --api-url https://argos.internal' : " --process 'java=java'") +
            (port === null ? '' : ` --telemetry-port ${port}`) +
            ' --package <otelcol-contrib rpm>',
        }),
      );
    });
    await openHosts();
    const install = await screen.findByTestId('infra-host-install', {}, FIND);
    const command = await within(install).findByTestId('infra-host-install-command', {}, FIND);
    expect(command).not.toHaveTextContent('--telemetry-port');
    expect(within(install).getByTestId('infra-host-install-config')).toHaveTextContent(
      'port: 8888',
    );
    expect(stub.calls(CONFIG).every((c) => c.query.get('telemetry_port') === null)).toBe(true);
    type('infra-host-install-telemetry', '4317');
    expect(within(install).getByTestId('infra-host-install-telemetry-error')).toHaveTextContent(
      enInfra.hostAdmin.install.telemetryPortError,
    );
    // A port install.sh refuses is not sent, and no command without it is offered.
    expect(within(install).queryByTestId('infra-host-install-command')).toBeNull();
    await new Promise((resolve) => setTimeout(resolve, 600));
    expect(stub.calls(CONFIG).some((c) => c.query.get('telemetry_port') !== null)).toBe(false);
    type('infra-host-install-telemetry', '18888');
    await waitFor(() => {
      expect(stub.calls(CONFIG).at(-1)?.query.get('telemetry_port')).toBe('18888');
    }, FIND);
    await waitFor(() => {
      expect(within(install).getByTestId('infra-host-install-command')).toHaveTextContent(
        "--process 'java=java' --telemetry-port 18888 --package <otelcol-contrib rpm>",
      );
    }, FIND);
    // The server's command as it is: the flag once, never added again in the browser.
    expect(
      within(install)
        .getByTestId('infra-host-install-command')
        .textContent.split('--telemetry-port'),
    ).toHaveLength(2);
    expect(within(install).getByTestId('infra-host-install-config')).toHaveTextContent(
      'port: 18888',
    );
    // A port the server refuses is named at the field, not as an error of the page.
    type('infra-host-install-telemetry', '19999');
    await waitFor(() => {
      expect(within(install).getByTestId('infra-host-install-telemetry-error')).toHaveTextContent(
        enInfra.hostAdmin.install.telemetryPortError,
      );
    }, FIND);
    expect(within(install).queryByTestId('infra-host-install-error')).toBeNull();
    expect(within(install).queryByTestId('infra-host-install-command')).toBeNull();
    type('infra-host-install-telemetry', '18888');
    fireEvent.click(within(install).getByTestId('infra-host-install-mode-remote'));
    type('infra-host-install-api-url', 'https://argos.internal');
    await waitFor(() => {
      const query = stub.calls(CONFIG).at(-1)?.query;
      expect(query?.get('api_url')).toBe('https://argos.internal');
      expect(query?.get('telemetry_port')).toBe('18888');
    }, FIND);
    const remote = await within(install).findByTestId(
      'infra-host-install-remote-command',
      {},
      FIND,
    );
    expect(remote).toHaveTextContent(
      '--api-url https://argos.internal --telemetry-port 18888 --package <otelcol-contrib rpm>',
    );
    expect(remote.textContent.split('--telemetry-port')).toHaveLength(2);
    expect(within(install).getByTestId('infra-host-install-remote-config')).toHaveTextContent(
      'port: 18888',
    );
  });

  it('T-UI-696 both modes show the firewall note (the API port in remote mode), the upgrade one-liner and the supported systems', async () => {
    await openHosts();
    const install = await screen.findByTestId('infra-host-install', {}, FIND);
    const firewall = within(install).getByTestId('infra-host-install-firewall');
    expect(firewall).toHaveTextContent(enInfra.hostAdmin.install.firewallCollector);
    expect(within(firewall).queryByTestId('infra-host-install-firewall-api')).toBeNull();
    expect(within(install).getByTestId('infra-host-install-upgrade')).toHaveTextContent(
      'sudo sh install.sh --upgrade --package <otelcol-contrib rpm>',
    );
    const os = within(install).getByTestId('infra-host-install-os');
    expect(os).toHaveTextContent(enInfra.hostAdmin.install.os.rhel);
    expect(os).toHaveTextContent(enInfra.hostAdmin.install.os.al2023);
    expect(os).toHaveTextContent(enInfra.hostAdmin.install.os.debianNote);
    expect(within(os).getByTestId('infra-host-install-os-al2')).toHaveTextContent('caps=none');
    expect(within(install).getByTestId('infra-host-install-mode-help')).toHaveTextContent(
      enInfra.hostAdmin.install.modeLocalHelp,
    );
    fireEvent.click(within(install).getByTestId('infra-host-install-mode-remote'));
    expect(
      await within(install).findByTestId('infra-host-install-firewall-api', {}, FIND),
    ).toHaveTextContent(enInfra.hostAdmin.install.firewallApi);
  });
});

describe('T-UI-697 text only', () => {
  it('T-UI-697 profile names, descriptions, who changed them, preview lines and host reasons render as text', async () => {
    stub.on(`GET ${PROFILES}`, () =>
      envelope([
        defaultProfile(),
        hostAgentProfile({ name: XSS, description: XSS, updated_by: XSS }),
      ]),
    );
    stub.on(PREVIEW, () =>
      envelope(profilePreview({ lines: [`--env ${XSS}`], config: `# ${XSS}\n` })),
    );
    stub.on('GET /api/v1/admin/host-agents', () =>
      envelope([
        hostAgentRow(HOST_ROCKY, XSS, {
          agent_version: XSS,
          settings: hostSettings({ profile_name: XSS, sync_state: 'rejected', reason: XSS }),
        }),
      ]),
    );
    await openHosts();
    const card = screen.getByTestId('infra-host-profiles');
    const row = await profileRow(PROFILE_WEB);
    expect(row).toHaveTextContent(XSS);
    expect(findInjectedMarkup(card)).toEqual([]);
    const menu = await rowMenu(row);
    fireEvent.click(within(menu).getByTestId('infra-host-profile-edit'));
    const form = await screen.findByTestId('infra-host-profile-form', {}, FIND);
    expect(
      await within(form).findByTestId('infra-host-profile-preview-lines', {}, FIND),
    ).toHaveTextContent(XSS);
    expect(within(form).getByTestId('infra-host-profile-meta')).toHaveTextContent(XSS);
    expect(findInjectedMarkup(form)).toEqual([]);
    fireEvent.click(screen.getByTestId('integrations-drawer-close'));
    const agents = screen.getByTestId('infra-host-agents');
    await waitFor(() => {
      expect(within(agents).getByTestId('infra-host-agent-settings')).toHaveTextContent(XSS);
    }, FIND);
    expect(findInjectedMarkup(agents)).toEqual([]);
    fireEvent.click(screen.getByTestId('infra-host-agents-assign'));
    const drawer = await screen.findByTestId('infra-host-assign', {}, FIND);
    expect(
      await within(drawer).findByTestId('infra-host-assign-host', {}, FIND),
    ).toBeInTheDocument();
    expect(drawer).toHaveTextContent(XSS);
    expect(findInjectedMarkup(drawer)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
