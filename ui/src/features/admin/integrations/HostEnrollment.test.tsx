// SPDX-License-Identifier: Apache-2.0
//
// T-UI-711~721: Administration > Integrations > Host agents, "Add hosts" (docs/27 §3.3.14 (8),
// ADR-0011 C-346, SEC-147): the card first with its primary action and the manual install kept
// below; the form with the server's limits and this page's address; the command shown once with
// its copy button (focus stays, the result read out) and the private CA variant behind a
// disclosure; the command gone from the DOM when the drawer closes and never in storage or the URL;
// the live counter and the uses with links to the hosts and whether they report; the codes table
// (both kinds, state, a disclosure for the uses), revoke after a confirmation that says the issued
// tokens stay and leads to the host tokens; the server's refusals in words; collected strings as
// text.
// Requirements (test/README.md §5): { type: 'req', description: 'C-346' }, { type: 'req', description: 'SEC-147' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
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
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import {
  HOST_DOWN,
  HOST_ROCKY,
  hostAgentConfig,
  hostAgentRow,
  hostToken,
} from '../../infra/testing/fixtures';
import {
  ENROLL_CODE,
  ENROLL_PREFIX,
  enrollmentCode,
  enrollmentCreated,
  enrollmentUse,
  HOST_CODE_ID,
  JAVA_CODE_ID,
  javaEnrollmentCode,
  storedValues,
  USE_ID_2,
} from '../testing/enrollment';
import { domContains } from '../testing/fixtures';

let stub: ApiStub;
const FIND = { timeout: 5000 };
/** Past one live poll (3 s) with room. */
const POLL = { timeout: 9000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const TEAM_ID = 'aaaaaaaa-0000-4000-8000-000000000001';
const CODES = 'GET /api/v1/admin/enrollment-codes';
const CREATE = 'POST /api/v1/admin/enrollment-codes';
const USES = `GET /api/v1/admin/enrollment-codes/${HOST_CODE_ID}/uses`;

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () =>
    envelope([
      {
        id: TEAM_ID,
        name: 'Payments',
        description: null,
        member_count: 3,
        mine: false,
        app_ids: [],
      },
    ]),
  );
  stub.on('GET /api/v1/admin/host-agents/tokens', () => envelope([hostToken()]));
  stub.on('GET /api/v1/admin/host-agents', () =>
    envelope([hostAgentRow(HOST_ROCKY, 'web-1'), hostAgentRow(HOST_DOWN, 'web-2', { up: false })]),
  );
  stub.on('GET /api/v1/admin/host-agents/config', () => envelope(hostAgentConfig()));
  stub.on('GET /api/v1/admin/host-agents/profiles', () => envelope([]));
  stub.on(CODES, () => envelope([]));
  stub.on(USES, () => envelope([]));
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(navigator, 'clipboard');
  Reflect.deleteProperty(window, '__xss');
  localStorage.clear();
  sessionStorage.clear();
});

async function openHosts() {
  signedIn(stub, { roles: ['admin'] });
  const app = renderApp('/admin/integrations?tab=hosts');
  const card = await screen.findByTestId('enroll-card', {}, FIND);
  return { app, card };
}

function type(testId: string, value: string): void {
  fireEvent.change(screen.getByTestId(testId), { target: { value } });
}

function lastBody(route: string): Record<string, unknown> {
  const calls = stub.calls(route);
  const last = calls[calls.length - 1];
  if (last === undefined) throw new Error(`no ${route}`);
  return last.body as Record<string, unknown>;
}

/** Answers the create call with a new host code and lists it afterwards. */
function answerCreate(code = enrollmentCode()): void {
  stub.on(CREATE, () => envelope(enrollmentCreated(code, window.location.origin), {}, 201));
  stub.on(CODES, () => envelope([code]));
}

async function createHostCode(): Promise<HTMLElement> {
  fireEvent.click(screen.getByTestId('enroll-add-hosts'));
  const drawer = await screen.findByTestId('enroll-host-drawer', {}, FIND);
  type('enroll-form-name', 'web-servers-dc1');
  fireEvent.click(within(drawer).getByTestId('enroll-form-submit'));
  await within(drawer).findByTestId('enroll-created', {}, FIND);
  return drawer;
}

function mockClipboard() {
  const writeText = vi.fn(() => Promise.resolve());
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
  return writeText;
}

describe('Add hosts', () => {
  it('T-UI-711 comes first in the host agents tab as the primary action, the manual install below', async () => {
    const { card } = await openHosts();
    const add = within(card).getByTestId('enroll-add-hosts');
    expect(add).toHaveTextContent('Add hosts');
    expect(add).toHaveClass('control-button--primary');
    expect(add).toBeEnabled();
    const tokens = await screen.findByTestId('infra-host-tokens', {}, FIND);
    // "Add hosts" first, then the host tokens, and the guide renamed "Manual install".
    expect(card.compareDocumentPosition(tokens) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(tokens).toHaveAttribute('id', 'infra-host-tokens-card');
    expect(screen.getByText('Manual install')).toBeInTheDocument();
    expect(within(card).getByTestId('enroll-codes-empty')).toHaveTextContent(
      'No enrollment code yet',
    );
  });

  it('T-UI-712 checks the form against the server limits and sends nothing until it is right', async () => {
    await openHosts();
    fireEvent.click(screen.getByTestId('enroll-add-hosts'));
    const drawer = await screen.findByTestId('enroll-host-drawer', {}, FIND);
    // Defaults: 50 hosts, 24 hours, this page's address.
    expect(within(drawer).getByTestId('enroll-form-max-uses')).toHaveValue('50');
    expect(within(drawer).getByTestId('enroll-form-expiry')).toHaveValue('24');
    expect(within(drawer).getByTestId('enroll-form-api-url')).toHaveValue(window.location.origin);
    type('enroll-form-max-uses', '1001');
    type('enroll-form-expiry', '169');
    type('enroll-form-api-url', 'https://argos example');
    fireEvent.click(within(drawer).getByTestId('enroll-form-submit'));
    expect(await within(drawer).findByTestId('enroll-form-name-error')).toHaveTextContent(
      'at most 64 characters',
    );
    expect(within(drawer).getByTestId('enroll-form-max_uses-error')).toHaveTextContent(
      'from 1 to 1000',
    );
    expect(within(drawer).getByTestId('enroll-form-expires_in_hours-error')).toHaveTextContent(
      '1 to 168 hours',
    );
    expect(within(drawer).getByTestId('enroll-form-api_url-error')).toHaveTextContent(
      'scheme://host[:port]',
    );
    expect(within(drawer).getByTestId('enroll-form-name')).toHaveAttribute('aria-invalid', 'true');
    // Letters cannot be typed into the numbers.
    type('enroll-form-max-uses', '0x');
    expect(within(drawer).getByTestId('enroll-form-max-uses')).toHaveValue('0');
    expect(stub.calls(CREATE)).toHaveLength(0);
  });

  it('T-UI-713 creates with the chosen values and this page address, then shows the command once', async () => {
    answerCreate();
    await openHosts();
    fireEvent.click(screen.getByTestId('enroll-add-hosts'));
    const drawer = await screen.findByTestId('enroll-host-drawer', {}, FIND);
    type('enroll-form-name', '  web-servers-dc1 ');
    type('enroll-form-max-uses', '20');
    type('enroll-form-expiry', '48');
    const team = await within(drawer).findByTestId('enroll-form-team', {}, FIND);
    fireEvent.click(team);
    fireEvent.click(within(drawer).getByTestId('enroll-form-submit'));
    const created = await within(drawer).findByTestId('enroll-created', {}, FIND);
    expect(lastBody(CREATE)).toEqual({
      kind: 'host',
      name: 'web-servers-dc1',
      teams: [TEAM_ID],
      max_uses: 20,
      expires_in_hours: 48,
      api_url: window.location.origin,
    });
    expect(within(created).getByTestId('enroll-once')).toHaveTextContent('shown only once');
    expect(within(created).getByTestId('enroll-command')).toHaveTextContent(
      `--url ${window.location.origin} --code ${ENROLL_CODE}`,
    );
    // The private CA variant waits behind a disclosure.
    const ca = within(created).getByTestId('enroll-private-ca');
    expect(ca.tagName).toBe('DETAILS');
    expect(ca).not.toHaveAttribute('open');
    expect(within(ca).getByTestId('enroll-command-ca')).toHaveTextContent(
      '--ca-file /path/to/argos-ca.pem',
    );
    expect(within(created).getByTestId('enroll-command-help')).toHaveTextContent('SHA-256');
  });

  it('T-UI-714 copies the command, keeps the focus on the button and reads the result out', async () => {
    const writeText = mockClipboard();
    answerCreate();
    await openHosts();
    const drawer = await createHostCode();
    const copy = within(drawer).getByTestId('enroll-command-copy');
    // The copy button takes the focus when the command replaces the form.
    await waitFor(() => {
      expect(document.activeElement).toBe(copy);
    });
    fireEvent.click(copy);
    await waitFor(() => {
      expect(within(drawer).getByTestId('enroll-command-copy-status')).toHaveTextContent(
        'Command copied',
      );
    });
    expect(writeText).toHaveBeenCalledWith(
      enrollmentCreated(enrollmentCode(), window.location.origin).install_command,
    );
    expect(within(drawer).getByTestId('enroll-command-copy-status')).toHaveAttribute(
      'role',
      'status',
    );
    expect(document.activeElement).toBe(copy);
    fireEvent.click(within(drawer).getByTestId('enroll-command-ca-copy'));
    await waitFor(() => {
      expect(writeText).toHaveBeenLastCalledWith(
        enrollmentCreated(enrollmentCode(), window.location.origin).install_command_private_ca,
      );
    });
  });

  it('T-UI-715 drops the command when the drawer closes: not in the DOM, storage or URL', async () => {
    answerCreate();
    const { app } = await openHosts();
    let drawer = await createHostCode();
    expect(domContains(ENROLL_CODE)).toBe(true);
    expect(storedValues(localStorage)).not.toContain(ENROLL_CODE);
    expect(storedValues(sessionStorage)).not.toContain(ENROLL_CODE);
    expect(app.url()).not.toContain(ENROLL_CODE);
    fireEvent.click(within(drawer).getByTestId('enroll-done'));
    await waitFor(() => {
      expect(screen.queryByTestId('enroll-host-drawer')).toBeNull();
    });
    expect(domContains(ENROLL_CODE)).toBe(false);
    // The prefix is what stays to recognise the code.
    expect((await screen.findAllByText(ENROLL_PREFIX, {}, FIND)).length).toBeGreaterThan(0);
    // Reopened, the drawer starts from the form again.
    fireEvent.click(screen.getByTestId('enroll-add-hosts'));
    drawer = await screen.findByTestId('enroll-host-drawer', {}, FIND);
    expect(within(drawer).getByTestId('enroll-host-form')).toBeInTheDocument();
    expect(domContains(ENROLL_CODE)).toBe(false);
    // Esc closes as well, and the focus returns to "Add hosts".
    fireEvent.keyDown(document, { key: 'Escape' });
    await waitFor(() => {
      expect(screen.queryByTestId('enroll-host-drawer')).toBeNull();
    });
    expect(document.activeElement).toBe(screen.getByTestId('enroll-add-hosts'));
    expect(storedValues(localStorage)).not.toContain(ENROLL_CODE);
    expect(storedValues(sessionStorage)).not.toContain(ENROLL_CODE);
    expect(app.url()).not.toContain(ENROLL_CODE);
  });

  it('T-UI-716 counts the hosts that use the code, live, with links to them and whether they report', async () => {
    answerCreate();
    await openHosts();
    const drawer = await createHostCode();
    const counter = within(drawer).getByTestId('enroll-counter-used');
    expect(counter).toHaveTextContent('0 of 50 hosts installed with this code');
    expect(counter).toHaveAttribute('aria-live', 'polite');
    expect(within(drawer).getByTestId('enroll-counter-waiting')).toBeInTheDocument();
    // Two hosts install: the server counts them and lists them, newest first.
    stub.on(CODES, () => envelope([enrollmentCode({ uses: 2 })]));
    stub.on(USES, () =>
      envelope([
        enrollmentUse({ id: USE_ID_2, host_name: 'web-2', entity_id: HOST_DOWN }),
        enrollmentUse({ host_name: 'web-1', entity_id: HOST_ROCKY }),
      ]),
    );
    await waitFor(() => {
      expect(within(drawer).getByTestId('enroll-counter-used')).toHaveTextContent(
        '2 of 50 hosts installed with this code',
      );
    }, POLL);
    const rows = within(drawer).getAllByTestId('enroll-use');
    expect(rows).toHaveLength(2);
    expect(within(rows[0] as HTMLElement).getByTestId('enroll-use-host-link')).toHaveAttribute(
      'href',
      `/hosts/${HOST_DOWN}`,
    );
    expect(within(rows[1] as HTMLElement).getByTestId('enroll-use-host-link')).toHaveAttribute(
      'href',
      `/hosts/${HOST_ROCKY}`,
    );
    expect(within(rows[0] as HTMLElement).getByTestId('enroll-use-status')).toHaveTextContent(
      'No report yet',
    );
    expect(within(rows[1] as HTMLElement).getByTestId('enroll-use-status')).toHaveTextContent(
      'Reporting',
    );
    expect(rows[1]).toHaveTextContent('10.0.0.11');
    expect(rows[1]).toHaveTextContent('rocky9.5 · amd64');
    expect(within(drawer).getByTestId('enroll-counter-reporting')).toHaveTextContent(
      '1 host reporting',
    );
    expect(within(drawer).queryByTestId('enroll-counter-waiting')).toBeNull();
  }, 20_000);

  it('T-UI-717 shows host names, systems, code names and creators as text', async () => {
    stub.on(CODES, () => envelope([enrollmentCode({ name: XSS, created_by_name: XSS, uses: 1 })]));
    stub.on(USES, () => envelope([enrollmentUse({ host_name: XSS, os: XSS, address: XSS })]));
    const { card } = await openHosts();
    const name = await within(card).findByTestId('enroll-code-name', {}, FIND);
    expect(name).toHaveTextContent(XSS);
    fireEvent.click(within(card).getByTestId('enroll-code-uses-toggle'));
    const expanded = await within(card).findByTestId('enroll-code-expanded', {}, FIND);
    const row = await within(expanded).findByTestId('enroll-use', {}, FIND);
    expect(within(row).getByTestId('enroll-use-host-link')).toHaveTextContent(XSS);
    expect(row).toHaveTextContent(XSS);
    expect(findInjectedMarkup(card)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('enrollment codes', () => {
  it('T-UI-718 lists both kinds with prefix, used of max, expiry, state and creator; revoke only on active codes', async () => {
    stub.on(CODES, () =>
      envelope([
        enrollmentCode({ uses: 3 }),
        javaEnrollmentCode({ state: 'exhausted', uses: 50 }),
        enrollmentCode({ id: 'c0de0000-0000-4000-8000-000000000003', state: 'revoked' }),
      ]),
    );
    const { card } = await openHosts();
    const rows = await within(card).findAllByTestId('enroll-code-state', {}, FIND);
    expect(rows.map((r) => r.textContent)).toEqual(['Active', 'Used up', 'Revoked']);
    const table = card.querySelector<HTMLElement>('[data-table-id="enroll-codes"]');
    if (table === null) throw new Error('no table');
    const host = table.querySelector<HTMLElement>(`[data-row-key="${HOST_CODE_ID}"]`);
    const java = table.querySelector<HTMLElement>(`[data-row-key="${JAVA_CODE_ID}"]`);
    if (host === null || java === null) throw new Error('no rows');
    expect(host).toHaveTextContent(ENROLL_PREFIX);
    expect(host).toHaveTextContent('Host agent');
    expect(within(host).getByTestId('enroll-code-used')).toHaveTextContent('3 / 50');
    expect(host).toHaveTextContent('me-admin');
    expect(within(java).getByTestId('enroll-code-kind')).toHaveTextContent(
      'Java agent · order-api · prod',
    );
    expect(within(java).getByTestId('enroll-code-used')).toHaveTextContent('50 / 50');
    expect(within(host).getByTestId('row-actions-more')).toBeInTheDocument();
    expect(within(java).queryByTestId('row-actions-more')).toBeNull();
  });

  it('T-UI-719 shows a code uses under the table from its used count, with the last use', async () => {
    stub.on(CODES, () => envelope([enrollmentCode({ uses: 1 })]));
    stub.on(USES, () => envelope([enrollmentUse()]));
    const { card } = await openHosts();
    const toggle = await within(card).findByTestId('enroll-code-uses-toggle', {}, FIND);
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(toggle).toHaveAccessibleName('1 of 50 uses: show the uses');
    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'true');
    const expanded = await within(card).findByTestId('enroll-code-expanded', {}, FIND);
    expect(toggle).toHaveAttribute('aria-controls', expanded.id);
    expect(
      await within(expanded).findByTestId('enroll-code-last-used', {}, FIND),
    ).toHaveTextContent('Last used:');
    expect(within(expanded).getByTestId('enroll-use-result')).toHaveTextContent('Token issued');
    fireEvent.click(within(expanded).getByTestId('enroll-code-expanded-hide'));
    expect(within(card).queryByTestId('enroll-code-expanded')).toBeNull();
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
  });

  it('T-UI-720 revokes after a confirmation that keeps issued tokens and leads to the host tokens', async () => {
    const scroll = vi.fn();
    Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', {
      configurable: true,
      value: scroll,
    });
    stub.on(CODES, () => envelope([enrollmentCode({ uses: 2 })]));
    stub.on(`DELETE /api/v1/admin/enrollment-codes/${HOST_CODE_ID}`, () =>
      envelope(enrollmentCode({ uses: 2, state: 'revoked' })),
    );
    const { card } = await openHosts();
    const more = await within(card).findByTestId('row-actions-more', {}, FIND);
    fireEvent.click(more);
    fireEvent.click(screen.getByTestId('enroll-code-revoke'));
    const dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    expect(dialog).toHaveTextContent('tokens it already issued stay valid');
    expect(within(dialog).getByTestId('enroll-revoke-tokens')).toHaveTextContent('Host tokens');
    // Cancel sends nothing.
    fireEvent.click(within(dialog).getByTestId('admin-confirm-cancel'));
    expect(stub.requests.filter((r) => r.method === 'DELETE')).toHaveLength(0);
    // "Show host tokens" closes the dialog and brings the token list into view.
    fireEvent.click(within(card).getByTestId('row-actions-more'));
    fireEvent.click(screen.getByTestId('enroll-code-revoke'));
    fireEvent.click(await screen.findByTestId('enroll-revoke-host-tokens', {}, FIND));
    expect(screen.queryByTestId('admin-confirm')).toBeNull();
    expect(scroll).toHaveBeenCalled();
    expect(stub.requests.filter((r) => r.method === 'DELETE')).toHaveLength(0);
    // Confirmed: one DELETE, and the list asked again.
    fireEvent.click(within(card).getByTestId('row-actions-more'));
    fireEvent.click(screen.getByTestId('enroll-code-revoke'));
    const before = stub.calls(CODES).length;
    fireEvent.click(await screen.findByTestId('admin-confirm-ok', {}, FIND));
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/admin/enrollment-codes/${HOST_CODE_ID}`)).toHaveLength(1);
    });
    await waitFor(() => {
      expect(screen.queryByTestId('admin-confirm')).toBeNull();
    });
    await waitFor(() => {
      expect(stub.calls(CODES).length).toBeGreaterThan(before);
    });
    Reflect.deleteProperty(HTMLElement.prototype, 'scrollIntoView');
  });

  it('T-UI-721 explains the server refusals in words: 100 active codes, master key, a field, 403', async () => {
    await openHosts();
    fireEvent.click(screen.getByTestId('enroll-add-hosts'));
    const drawer = await screen.findByTestId('enroll-host-drawer', {}, FIND);
    type('enroll-form-name', 'web');
    const refuse = async (response: () => Response, text: string, testId: string) => {
      stub.on(CREATE, response);
      fireEvent.click(within(drawer).getByTestId('enroll-form-submit'));
      expect(await within(drawer).findByTestId(testId, {}, FIND)).toHaveTextContent(text);
    };
    await refuse(
      () =>
        errorBody(409, 'invalid_state', {
          details: [{ field: 'enrollment_codes', reason: 'active_limit' }],
        }),
      '100 enrollment codes are active',
      'enroll-form-error',
    );
    await refuse(
      () => errorBody(409, 'secret_unavailable'),
      'master key is not usable',
      'enroll-form-error',
    );
    await refuse(
      () => errorBody(403, 'forbidden'),
      'Only administrators can do this',
      'enroll-form-error',
    );
    await refuse(
      () =>
        errorBody(400, 'invalid_request', {
          details: [{ field: 'teams', reason: 'not_found' }],
        }),
      'A chosen team does not exist any more',
      'enroll-form-teams-error',
    );
    await refuse(
      () =>
        errorBody(400, 'invalid_request', {
          details: [{ field: 'api_url', reason: 'invalid' }],
        }),
      'http only when the collector runs without TLS',
      'enroll-form-api_url-error',
    );
    expect(within(drawer).queryByTestId('enroll-created')).toBeNull();
  });
});
