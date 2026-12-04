// SPDX-License-Identifier: Apache-2.0
//
// Auth store and permission keys (docs/15 §11, docs/14 §7.1 role matrix): the store keeps who is
// logged in and nothing else (SEC-40), useCan mirrors the role matrix, pii.view needs the grant
// and the administrator role.
// The application scope (ADR-0010 C-276): `listed` users do not see the screens of global objects.
// Requirements (test/README.md §5): { type: 'req', description: 'SEC-40' }, { type: 'req', description: 'SEC-49' }, { type: 'req', description: 'SEC-50' }
import { act, renderHook } from '@testing-library/react';
import { beforeEach, describe, expect, it } from 'vitest';

import { ALL_APPS, highestRole, roleAtLeast, useAuthStore } from './authStore';
import { can, seesAllApps, useCan, type Permission } from './permissions';

const SESSION = {
  user: { id: 'u-1', username: 'alice' },
  roles: ['VIEWER', 'OPERATOR'],
  permissions: ['pii.view'],
  must_change_password: false,
  session_expires_at: '2026-11-14T10:00:00.000Z',
};

beforeEach(() => {
  useAuthStore.setState({
    status: 'unknown',
    user: null,
    role: null,
    permissions: [],
    appAccess: ALL_APPS,
    sessionExpiresAt: null,
    mustChangePassword: false,
  });
});

describe('T-SEC-40 auth store (docs/15 §11)', () => {
  it('T-SEC-40 keeps user, role, permissions and the session expiry only', () => {
    useAuthStore.getState().setSession(SESSION);
    const state = useAuthStore.getState();
    expect(state.status).toBe('authenticated');
    expect(state.user).toEqual({ id: 'u-1', username: 'alice' });
    expect(state.role).toBe('operator');
    expect(state.permissions).toEqual(['pii.view']);
    expect(state.sessionExpiresAt).toBe(Date.parse(SESSION.session_expires_at));
    const dataKeys = Object.entries(state)
      .filter(([, value]) => typeof value !== 'function')
      .map(([key]) => key)
      .sort();
    expect(dataKeys).toEqual(
      [
        'appAccess',
        'mustChangePassword',
        'permissions',
        'role',
        'sessionExpiresAt',
        'status',
        'user',
      ].sort(),
    );
    expect(JSON.stringify(state)).not.toMatch(/token|argos_at|argos_rt/i);
  });

  it('T-SEC-40 expire() ends an existing session; an anonymous visitor stays anonymous', () => {
    useAuthStore.getState().setSession(SESSION);
    useAuthStore.getState().expire();
    expect(useAuthStore.getState()).toMatchObject({ status: 'expired', user: null, role: null });
    useAuthStore.getState().setAnonymous();
    useAuthStore.getState().expire();
    expect(useAuthStore.getState().status).toBe('anonymous');
  });

  it('T-SEC-40 a refresh updates the expiry; an unreadable value is ignored', () => {
    useAuthStore.getState().setSession(SESSION);
    useAuthStore.getState().setSessionExpiresAt('2026-11-14T11:00:00.000Z');
    expect(useAuthStore.getState().sessionExpiresAt).toBe(Date.parse('2026-11-14T11:00:00.000Z'));
    useAuthStore.getState().setSessionExpiresAt('soon');
    useAuthStore.getState().setSessionExpiresAt(null);
    expect(useAuthStore.getState().sessionExpiresAt).toBe(Date.parse('2026-11-14T11:00:00.000Z'));
  });

  it('T-SEC-40 takes the highest role of any case and ignores unknown roles', () => {
    expect(highestRole(['viewer'])).toBe('viewer');
    expect(highestRole(['ADMIN', 'viewer'])).toBe('admin');
    expect(highestRole(['root', 'guest'])).toBeNull();
    expect(roleAtLeast('operator', 'viewer')).toBe(true);
    expect(roleAtLeast('viewer', 'operator')).toBe(false);
    expect(roleAtLeast(null, 'viewer')).toBe(false);
  });
});

describe('T-SEC-49 useCan (docs/14 §7.1)', () => {
  const MATRIX: readonly (readonly [Permission, boolean, boolean, boolean])[] = [
    // permission, viewer, operator, admin
    ['view', true, true, true],
    ['csv.export', true, true, true],
    ['commands.thread-dump', false, true, true],
    ['alerts.rules.edit', false, true, true],
    ['admin.view', false, true, true],
    ['commands.env-dump', false, false, true],
    // ADR-0010 C-279 (5)(6): diagnostic commands and profiling sessions.
    ['commands.loaded-classes', false, true, true],
    ['commands.heap-histogram', false, false, true],
    ['commands.gc-run', false, false, true],
    ['commands.heap-dump', false, false, true],
    ['profiling.view', false, true, true],
    ['crashes.view-body', false, true, true],
    ['profiling.manage', false, false, true],
    ['channels.edit-url', false, false, true],
    ['tokens.manage', false, false, true],
    ['config.push', false, false, true],
    ['kill-switch', false, false, true],
    ['users.manage', false, false, true],
    ['audit.read', false, false, true],
    ['privacy.delete', false, false, true],
  ];

  it.each(MATRIX)(
    'T-SEC-49 %s: viewer %s, operator %s, admin %s',
    (key, viewer, operator, admin) => {
      expect(can(key, 'viewer', [])).toBe(viewer);
      expect(can(key, 'operator', [])).toBe(operator);
      expect(can(key, 'admin', [])).toBe(admin);
      expect(can(key, null, [])).toBe(false);
    },
  );

  it('T-SEC-49 pii.view needs the administrator role and the grant (docs/14 §7.1)', () => {
    expect(can('pii.view', 'admin', ['pii.view'])).toBe(true);
    expect(can('pii.view', 'admin', [])).toBe(false);
    expect(can('pii.view', 'operator', ['pii.view'])).toBe(false);
  });

  it('T-SEC-49 the hook follows the logged-in user', () => {
    const { result } = renderHook(() => useCan('users.manage'));
    expect(result.current).toBe(false);
    act(() => {
      useAuthStore.getState().setSession({ ...SESSION, roles: ['ADMIN'] });
    });
    expect(result.current).toBe(true);
    act(() => {
      useAuthStore.getState().setAnonymous();
    });
    expect(result.current).toBe(false);
  });
});

describe('T-UI-085 application scope (ADR-0010 C-276)', () => {
  const LISTED = { scope: 'listed', apps: [3], groups: ['payments'] };

  it('T-UI-085 keeps the scope of /auth/me; a missing or unknown one is all', () => {
    useAuthStore.getState().setSession({ ...SESSION, app_access: LISTED });
    expect(useAuthStore.getState().appAccess).toEqual({
      scope: 'listed',
      apps: [3],
      groups: ['payments'],
    });
    useAuthStore.getState().setSession(SESSION);
    expect(useAuthStore.getState().appAccess).toEqual(ALL_APPS);
    useAuthStore.getState().setSession({ ...SESSION, app_access: { scope: 'other' } });
    expect(useAuthStore.getState().appAccess).toEqual(ALL_APPS);
    useAuthStore.getState().setSession({ ...SESSION, app_access: LISTED });
    useAuthStore.getState().expire();
    expect(useAuthStore.getState().appAccess).toEqual(ALL_APPS);
  });

  it('T-UI-085 routing, all-application reports and server rules need the all scope', () => {
    const listed = { scope: 'listed' as const, apps: [3], groups: [] };
    for (const key of ['alerts.routing.view', 'reports.all-apps'] as const) {
      expect(can(key, 'viewer', [], ALL_APPS)).toBe(true);
      expect(can(key, 'viewer', [], listed)).toBe(false);
      expect(can(key, 'admin', [], ALL_APPS)).toBe(true);
      expect(can(key, null, [], ALL_APPS)).toBe(false);
    }
    expect(can('alerts.rules.server', 'viewer', [], ALL_APPS)).toBe(false);
    expect(can('alerts.rules.server', 'operator', [], ALL_APPS)).toBe(true);
    expect(can('alerts.rules.server', 'operator', [], listed)).toBe(false);
    // Role keys do not depend on the scope.
    expect(can('alerts.rules.edit', 'operator', [], listed)).toBe(true);
    expect(seesAllApps(undefined)).toBe(true);
    expect(seesAllApps(listed)).toBe(false);
  });

  it('T-UI-085 the hook follows the scope of the logged-in user', () => {
    const { result } = renderHook(() => useCan('alerts.routing.view'));
    act(() => {
      useAuthStore.getState().setSession(SESSION);
    });
    expect(result.current).toBe(true);
    act(() => {
      useAuthStore.getState().setSession({ ...SESSION, app_access: LISTED });
    });
    expect(result.current).toBe(false);
  });
});
