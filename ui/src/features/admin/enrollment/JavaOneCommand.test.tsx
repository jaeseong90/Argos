// SPDX-License-Identifier: Apache-2.0
//
// T-UI-722~732: "Install with one command" in an application's agent install guide (docs/27
// §3.3.14 (8), ADR-0011 C-346, SEC-147), and the translated refusals and address checks shared with
// "Add hosts": first in the guide with the manual steps kept below; the environment, the required
// run-as user (explained, never root) and the limits; the create request with this page's address;
// the command once with the note that a new agent token of the application was issued (counting
// towards its 5) and the way to it; 409 token_limit in words with the link to the application's
// tokens and no command; the command gone when done and never in storage or the URL; the hosts that
// install, live, as text; the application's active codes with revoke; an application name the
// installer refuses; disabled for operators; the Korean catalog.
// Requirements (test/README.md §5): { type: 'req', description: 'C-346' }, { type: 'req', description: 'SEC-147' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import {
  isEnrollApiUrl,
  isEnrollEnv,
  isInstallableAppName,
  isRunAsUser,
} from '../../../api/admin/enrollment';
import { ApiError, type ErrorDetail } from '../../../api/errors';
import { untrusted } from '../../../api/untrusted';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import type { Role } from '../../../state/authStore';
import {
  ENROLL_CODE,
  enrollmentCreated,
  enrollmentUse,
  JAVA_CODE_ID,
  javaEnrollmentCode,
  storedValues,
} from '../testing/enrollment';
import { appBody, domContains } from '../testing/fixtures';
import { adminApp } from '../testing/renderAdmin';

import { enrollRefusal } from './EnrollmentParts';

const FIND = { timeout: 5000 };
const POLL = { timeout: 9000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const CODES = 'GET /api/v1/admin/enrollment-codes';
const CREATE = 'POST /api/v1/admin/enrollment-codes';
const USES = `GET /api/v1/admin/enrollment-codes/${JAVA_CODE_ID}/uses`;

let stub: ApiStub;

function renderGuide(role: Role = 'admin', language: 'en' | 'ko' = 'en', appId = 1) {
  const app = adminApp(`/admin/apps?app=${String(appId)}`, { role, language });
  return { ...render(app.element), ...app };
}

async function openSection(role: Role = 'admin', language: 'en' | 'ko' = 'en', appId = 1) {
  const view = renderGuide(role, language, appId);
  const guide = await screen.findByTestId('admin-install', {}, FIND);
  const section = await within(guide).findByTestId('enroll-java', {}, FIND);
  return { view, guide, section };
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

function answerCreate(): void {
  const code = javaEnrollmentCode();
  stub.on(CREATE, () => envelope(enrollmentCreated(code, window.location.origin), {}, 201));
  stub.on(CODES, () => envelope([code]));
}

async function createJavaCode(section: HTMLElement): Promise<HTMLElement> {
  type('enroll-java-user', 'tomcat');
  fireEvent.click(within(section).getByTestId('enroll-java-submit'));
  return within(section).findByTestId('enroll-java-created', {}, FIND);
}

beforeEach(() => {
  stub = installApiStub();
  stub.on('GET /api/v1/apps', () =>
    envelope([
      appBody(1, { name: untrusted('order-api'), group: untrusted('shop') }),
      appBody(2, { name: untrusted('order api'), env: untrusted('stage') }),
    ]),
  );
  stub.on(CODES, () => envelope([]));
  stub.on(USES, () => envelope([]));
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
  localStorage.clear();
  sessionStorage.clear();
});

describe('Install with one command', () => {
  it('T-UI-722 comes first in the install guide, the manual steps kept below', async () => {
    const { guide, section } = await openSection();
    expect(section).toHaveTextContent('Install with one command');
    expect(section).toHaveTextContent('Recommended');
    const manual = within(guide).getByTestId('admin-install-install');
    expect(section.compareDocumentPosition(manual) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(within(guide).getByTestId('admin-install-manual-steps')).toHaveTextContent(
      'Manual install, step by step',
    );
    // Defaults: the application's environment, 50 hosts, 24 hours, this page's address.
    expect(within(section).getByTestId('enroll-java-env')).toHaveValue('prod');
    expect(within(section).getByTestId('enroll-java-max-uses')).toHaveValue('50');
    expect(within(section).getByTestId('enroll-java-expiry')).toHaveValue('24');
    expect(within(section).getByTestId('enroll-java-api-url')).toHaveValue(window.location.origin);
    // The run-as user is explained, and the new token is said before anything is created.
    expect(section).toHaveTextContent('The account that runs the application');
    expect(within(section).getByTestId('enroll-java-token-note')).toHaveTextContent(
      "counts towards the application's 5 active agent tokens",
    );
  });

  it('T-UI-723 requires the run-as user, never root, and a valid environment', async () => {
    const { section } = await openSection();
    fireEvent.click(within(section).getByTestId('enroll-java-submit'));
    expect(
      await within(section).findByTestId('enroll-java-run_as_user-error', {}, FIND),
    ).toHaveTextContent('not root');
    expect(within(section).getByTestId('enroll-java-user')).toHaveAttribute('aria-invalid', 'true');
    type('enroll-java-user', 'root');
    type('enroll-java-env', 'prod env');
    fireEvent.click(within(section).getByTestId('enroll-java-submit'));
    expect(within(section).getByTestId('enroll-java-run_as_user-error')).toBeInTheDocument();
    expect(within(section).getByTestId('enroll-java-env-error')).toHaveTextContent('1 to 32');
    expect(stub.calls(CREATE)).toHaveLength(0);
  });

  it('T-UI-724 creates a java code for the application and shows the command with the issued-token note', async () => {
    answerCreate();
    const { section } = await openSection();
    const created = await createJavaCode(section);
    expect(lastBody(CREATE)).toEqual({
      kind: 'java',
      name: 'order-api prod',
      app_id: 1,
      env: 'prod',
      run_as_user: 'tomcat',
      max_uses: 50,
      expires_in_hours: 24,
      api_url: window.location.origin,
    });
    expect(within(created).getByTestId('enroll-once')).toHaveTextContent('shown only once');
    expect(within(created).getByTestId('enroll-command')).toHaveTextContent(
      `--code ${ENROLL_CODE} --user tomcat`,
    );
    expect(within(created).getByTestId('enroll-command-help')).toHaveTextContent('-javaagent');
    expect(within(created).getByTestId('enroll-java-token-issued')).toHaveTextContent(
      'A new agent token was issued for this application',
    );
    expect(within(created).getByTestId('enroll-java-tokens-link')).toHaveAttribute(
      'href',
      '/admin/tokens?app=1',
    );
    expect(within(created).getByTestId('enroll-counter-used')).toHaveTextContent(
      '0 of 50 hosts installed the agent with this code',
    );
    expect(within(created).getByTestId('enroll-private-ca')).not.toHaveAttribute('open');
  });

  it('T-UI-725 says the application has 5 tokens on 409 token_limit, links to them and shows no command', async () => {
    stub.on(CREATE, () =>
      errorBody(409, 'token_limit', { details: [{ field: 'app_id', reason: 'token_limit' }] }),
    );
    const { section } = await openSection();
    type('enroll-java-user', 'tomcat');
    fireEvent.click(within(section).getByTestId('enroll-java-submit'));
    const error = await within(section).findByTestId('enroll-java-error', {}, FIND);
    expect(error).toHaveTextContent('This application has 5 active agent tokens already');
    expect(within(error).getByTestId('enroll-tokens-link')).toHaveAttribute(
      'href',
      '/admin/tokens?app=1',
    );
    expect(within(section).queryByTestId('enroll-java-created')).toBeNull();
    expect(domContains('argos_e_')).toBe(false);
  });

  it('T-UI-726 drops the command when done: not in the DOM, storage or URL', async () => {
    answerCreate();
    const { section, view } = await openSection();
    const created = await createJavaCode(section);
    expect(domContains(ENROLL_CODE)).toBe(true);
    expect(view.url()).not.toContain(ENROLL_CODE);
    fireEvent.click(within(created).getByTestId('enroll-java-done'));
    await waitFor(() => {
      expect(within(section).queryByTestId('enroll-java-created')).toBeNull();
    });
    expect(domContains(ENROLL_CODE)).toBe(false);
    expect(within(section).getByTestId('enroll-java-form')).toBeInTheDocument();
    expect(storedValues(localStorage)).not.toContain(ENROLL_CODE);
    expect(storedValues(sessionStorage)).not.toContain(ENROLL_CODE);
    expect(view.url()).not.toContain(ENROLL_CODE);
    // Closing the guide drops a command still shown as well.
    const again = await createJavaCode(section);
    expect(within(again).getByTestId('enroll-command')).toBeInTheDocument();
    fireEvent.keyDown(document, { key: 'Escape' });
    await waitFor(() => {
      expect(screen.queryByTestId('admin-install')).toBeNull();
    });
    expect(domContains(ENROLL_CODE)).toBe(false);
  });

  it('T-UI-727 counts the hosts that install, live, and shows their names as text', async () => {
    answerCreate();
    const { section } = await openSection();
    const created = await createJavaCode(section);
    stub.on(CODES, () => envelope([javaEnrollmentCode({ uses: 1 })]));
    stub.on(USES, () =>
      envelope([enrollmentUse({ host_name: XSS, os: XSS, entity_id: null, host_token_id: null })]),
    );
    await waitFor(() => {
      expect(within(created).getByTestId('enroll-counter-used')).toHaveTextContent(
        '1 of 50 hosts installed the agent with this code',
      );
    }, POLL);
    const row = await within(created).findByTestId('enroll-use', {}, FIND);
    expect(within(row).getByTestId('enroll-use-host')).toHaveTextContent(XSS);
    // Java codes have no host page and no reporting column.
    expect(within(row).queryByTestId('enroll-use-host-link')).toBeNull();
    expect(within(row).queryByTestId('enroll-use-status')).toBeNull();
    expect(findInjectedMarkup(section)).toEqual([]);
    expect(xssFired()).toBe(false);
  }, 20_000);

  it('T-UI-728 lists the application active codes and revokes one after a confirmation', async () => {
    stub.on(CODES, () =>
      envelope([
        javaEnrollmentCode({ uses: 2 }),
        javaEnrollmentCode({ id: 'c0de0000-0000-4000-8000-000000000009', app_id: 2 }),
        javaEnrollmentCode({ id: 'c0de0000-0000-4000-8000-00000000000a', state: 'revoked' }),
      ]),
    );
    stub.on(`DELETE /api/v1/admin/enrollment-codes/${JAVA_CODE_ID}`, () =>
      envelope(javaEnrollmentCode({ uses: 2, state: 'revoked' })),
    );
    const { section } = await openSection();
    const active = await within(section).findByTestId('enroll-java-active', {}, FIND);
    const codes = within(active).getAllByTestId('enroll-java-active-code');
    expect(codes).toHaveLength(1);
    expect(codes[0]).toHaveTextContent('2 of 50 uses');
    fireEvent.click(within(active).getByTestId('enroll-java-revoke'));
    const dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    expect(dialog).toHaveTextContent('tokens it already issued stay valid');
    expect(within(dialog).getByTestId('enroll-revoke-app-tokens')).toHaveAttribute(
      'href',
      '/admin/tokens?app=1',
    );
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/admin/enrollment-codes/${JAVA_CODE_ID}`)).toHaveLength(1);
    });
    await waitFor(() => {
      expect(screen.queryByTestId('admin-confirm')).toBeNull();
    });
  });

  it('T-UI-729 points to the manual install when the installer refuses the application name', async () => {
    const { section } = await openSection('admin', 'en', 2);
    expect(within(section).getByTestId('enroll-java-not-installable')).toHaveTextContent(
      'Use the manual install below',
    );
    expect(within(section).getByTestId('enroll-java-submit')).toBeDisabled();
    expect(stub.calls(CREATE)).toHaveLength(0);
  });

  it('T-UI-730 is disabled for operators, who cannot create or revoke codes', async () => {
    const { section } = await openSection('operator');
    expect(section).toHaveAttribute('data-allowed', 'false');
    expect(within(section).getByTestId('enroll-not-allowed')).toHaveTextContent(
      'Only administrators',
    );
    expect(within(section).getByTestId('enroll-java-submit')).toBeDisabled();
    expect(within(section).getByTestId('enroll-java-user')).toBeDisabled();
    expect(within(section).queryByTestId('enroll-java-active')).toBeNull();
    expect(stub.calls(CODES)).toHaveLength(0);
  });

  it('T-UI-731 speaks Korean with the ko catalog', async () => {
    const { section } = await openSection('admin', 'ko');
    expect(section).toHaveTextContent('명령 한 줄로 설치');
    expect(section).toHaveTextContent('실행 사용자');
    expect(within(section).getByTestId('enroll-java-submit')).toHaveTextContent('명령 만들기');
  });
});

describe('refusals and checks shared with "Add hosts"', () => {
  const error = (status: number, code: string, details: ErrorDetail[] = []) =>
    new ApiError({ kind: 'http', status, code, message: code, details });

  it('T-UI-732 maps 401, 403, 404, 409 and 400 to sentences and mirrors the server address and user rules', () => {
    expect(enrollRefusal(error(401, 'unauthenticated'))?.key).toBe('admin:enroll.error.signedOut');
    expect(enrollRefusal(error(403, 'forbidden'))?.key).toBe('admin:enroll.error.forbidden');
    expect(enrollRefusal(error(404, 'not_found'))?.key).toBe('admin:enroll.error.notFound');
    expect(enrollRefusal(error(409, 'token_limit'))).toEqual({
      key: 'admin:enroll.error.tokenLimit',
      field: null,
      tokensLink: true,
    });
    expect(enrollRefusal(error(409, 'secret_unavailable'))?.key).toBe(
      'admin:enroll.error.secretUnavailable',
    );
    expect(
      enrollRefusal(
        error(409, 'invalid_state', [{ field: 'enrollment_codes', reason: 'active_limit' }]),
      )?.key,
    ).toBe('admin:enroll.error.activeLimit');
    expect(
      enrollRefusal(error(400, 'invalid_request', [{ field: 'run_as_user', reason: 'invalid' }])),
    ).toEqual({
      key: 'admin:enroll.error.field.run_as_user',
      field: 'run_as_user',
      tokensLink: false,
    });
    expect(
      enrollRefusal(
        error(422, 'invalid_request', [{ field: 'app_id', reason: 'name_not_installable' }]),
      )?.key,
    ).toBe('admin:enroll.error.appNameNotInstallable');
    expect(enrollRefusal(error(400, 'invalid_request'))?.key).toBe('admin:enroll.error.invalid');
    // 429 and 5xx: the shared error state says it (with the wait).
    expect(enrollRefusal(error(429, 'rate_limited'))).toBeNull();
    expect(enrollRefusal(error(503, 'unavailable'))).toBeNull();
    expect(enrollRefusal(new Error('network'))).toBeNull();
    // The server's rules (EnrollmentService).
    expect(isRunAsUser('tomcat')).toBe(true);
    expect(isRunAsUser('svc_app-1.x')).toBe(true);
    expect(isRunAsUser('root')).toBe(false);
    expect(isRunAsUser('Tomcat')).toBe(false);
    expect(isRunAsUser('a'.repeat(33))).toBe(false);
    expect(isEnrollEnv('prod')).toBe(true);
    expect(isEnrollEnv('prod env')).toBe(false);
    expect(isInstallableAppName('order-api')).toBe(true);
    expect(isInstallableAppName('order api')).toBe(false);
    expect(isEnrollApiUrl('https://argos.example.com')).toBe(true);
    expect(isEnrollApiUrl('https://argos.example.com:8443/')).toBe(true);
    expect(isEnrollApiUrl('http://[::1]:8080')).toBe(true);
    expect(isEnrollApiUrl('https://argos example')).toBe(false);
    expect(isEnrollApiUrl('ftp://argos')).toBe(false);
    expect(isEnrollApiUrl("https://argos'; rm -rf /")).toBe(false);
  });
});
