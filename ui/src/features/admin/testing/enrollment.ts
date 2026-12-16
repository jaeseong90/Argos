// SPDX-License-Identifier: Apache-2.0
//
// API bodies of the one-command installation for component tests (ADR-0011 C-346, docs/14
// EnrollmentCodeView, EnrollmentUseView, EnrollmentCodeCreated). Test-only module.

/** A code of the server's shape (argos_e_ + 32 base32 characters); a test value. */
export const ENROLL_CODE = 'argos_e_TESTCODEABCDEFGHIJKLMNOPQRSTUVWX'; // gitleaks:allow (fake test enrollment code)
/** The prefix the server keeps and shows (12 characters). */
export const ENROLL_PREFIX = ENROLL_CODE.slice(0, 12);
export const HOST_CODE_ID = 'c0de0000-0000-4000-8000-000000000001';
export const JAVA_CODE_ID = 'c0de0000-0000-4000-8000-000000000002';
export const USE_ID_1 = 'a5e00000-0000-4000-8000-000000000001';
export const USE_ID_2 = 'a5e00000-0000-4000-8000-000000000002';

type Body = Record<string, unknown>;

/** Future and past times relative to now, ISO. */
export function inHours(hours: number): string {
  return new Date(Date.now() + hours * 3_600_000).toISOString();
}

export function enrollmentCode(patch: Body = {}): Body {
  return {
    id: HOST_CODE_ID,
    kind: 'host',
    name: 'web-servers-dc1',
    code_prefix: ENROLL_PREFIX,
    app: null,
    app_id: null,
    app_token_id: null,
    env: null,
    teams: [],
    profile_id: null,
    max_uses: 50,
    uses: 0,
    state: 'active',
    expires_at: inHours(24),
    created_at: inHours(-1),
    created_by_name: 'me-admin',
    revoked_at: null,
    ...patch,
  };
}

export function javaEnrollmentCode(patch: Body = {}): Body {
  return enrollmentCode({
    id: JAVA_CODE_ID,
    kind: 'java',
    name: 'order-api prod',
    app: 'order-api',
    app_id: 1,
    app_token_id: 'tok00000-0000-4000-8000-000000000001',
    env: 'prod',
    ...patch,
  });
}

export function enrollmentUse(patch: Body = {}): Body {
  return {
    id: USE_ID_1,
    used_at: inHours(-0.01),
    host_name: 'web-1',
    address: '10.0.0.11',
    os: 'rocky9.5',
    arch: 'amd64',
    entity_id: '7001',
    host_token_id: 'tok00000-0000-4000-8000-0000000000a1',
    result: 'issued',
    ...patch,
  };
}

/** The create answer: the code once, with both commands as the server builds them. */
export function enrollmentCreated(code: Body, origin: string): Body {
  const kind = code.kind === 'java' ? 'java' : 'host';
  const user = kind === 'java' ? ' --user tomcat' : '';
  return {
    code: ENROLL_CODE,
    enrollment: code,
    install_command: `curl -fsSL ${origin}/install/${kind}.sh | sudo sh -s -- --url ${origin} --code ${ENROLL_CODE}${user}`,
    install_command_private_ca: `curl -fsSL --cacert /path/to/argos-ca.pem ${origin}/install/${kind}.sh | sudo sh -s -- --url ${origin} --code ${ENROLL_CODE}${user} --ca-file /path/to/argos-ca.pem`,
  };
}

/** Every value a storage holds, joined. */
export function storedValues(storage: Storage): string {
  const out: string[] = [];
  for (let i = 0; i < storage.length; i += 1) {
    const key = storage.key(i);
    if (key !== null) out.push(key, storage.getItem(key) ?? '');
  }
  return out.join('\n');
}
