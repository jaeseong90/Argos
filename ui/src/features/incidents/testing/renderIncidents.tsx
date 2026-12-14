// SPDX-License-Identifier: Apache-2.0
//
// Test harness of the incident screens: the list and one incident under a memory data router with
// their URL schemas (as screens.ts declares them), the real query client, i18n and the generated
// client over the API stub (test/apiStub.ts), plus response fixtures. Test-only module: nothing in
// the application imports it.
import { QueryClientProvider } from '@tanstack/react-query';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';

import { createQueryClient } from '../../../api/queryClient';
import { installDomStubs } from '../../../components/testing/dom';
import { createI18n, type SupportedLanguage } from '../../../i18n';
import { useAuthStore } from '../../../state/authStore';
import { CommonQ } from '../../../state/urlState';
import { IncidentPage } from '../IncidentPage';
import { IncidentsPage } from '../IncidentsPage';

export const INCIDENT_ID = '5e0a0000-0000-4000-8000-000000000001';
export const USER_ID = '6f1f0c3e-0000-4000-8000-0000000000aa';
export const OTHER_ID = '6f1f0c3e-0000-4000-8000-0000000000bb';
export const CHANNEL_ID = '5d0a0000-0000-4000-8000-000000000001';
export const EVENT_ID = '7a0a0000-0000-4000-8000-000000000001';

/** Signs in as `role` (alice, USER_ID). */
export function signIn(role: 'viewer' | 'operator' | 'admin'): void {
  useAuthStore.getState().setSession({
    user: { id: USER_ID, username: 'alice' },
    roles: [role],
    must_change_password: false,
    session_expires_at: '2099-01-01T00:00:00.000Z',
  });
}

/** The incident screens at `path` (plus `extra` routes); the test renders `element`. */
export function incidentsApp(
  path: string,
  options: { language?: SupportedLanguage; extra?: { path: string; element: ReactNode }[] } = {},
) {
  installDomStubs();
  const router = createMemoryRouter(
    [
      {
        path: '/incidents',
        element: <IncidentsPage />,
        handle: { urlSchema: CommonQ, screen: { live: false } },
      },
      {
        path: '/incidents/:incidentId',
        element: <IncidentPage />,
        handle: { urlSchema: CommonQ, screen: { live: false } },
      },
      ...(options.extra ?? []).map((r) => ({
        ...r,
        handle: { urlSchema: CommonQ, screen: { live: false } },
      })),
    ],
    { initialEntries: [path] },
  );
  const element = (
    <I18nextProvider i18n={createI18n(options.language ?? 'en')}>
      <QueryClientProvider client={createQueryClient()}>
        <RouterProvider router={router} />
      </QueryClientProvider>
    </I18nextProvider>
  );
  return {
    element,
    router,
    url: () => `${router.state.location.pathname}${router.state.location.search}`,
  };
}

/** One list row; `patch` replaces fields. */
export function summaryBody(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    incident_id: INCIDENT_ID,
    number: 12,
    name: 'INC-12',
    title: 'Checkout <b>fails</b>',
    severity: 'SEV2',
    status: 'active',
    commander_id: USER_ID,
    commander_name: 'alice',
    source: 'manual',
    started_at: '2026-12-06T01:00:00Z',
    stable_at: null,
    resolved_at: null,
    updated_at: '2026-12-06T01:05:00Z',
    apps: [{ app_id: 3, name: 'shop', env: 'prod', deleted: false }],
    restricted_apps: 1,
    alert_count: 2,
    note_count: 1,
    ...patch,
  };
}

/** One incident with its texts; `patch` replaces fields. */
export function incidentBody(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    ...summaryBody(),
    declared_by: USER_ID,
    declared_by_name: 'alice',
    source_event_id: null,
    reopen_until: null,
    impact: 'Payments fail\nfor some users',
    customer_impact_start: null,
    customer_impact_end: null,
    summary: null,
    root_cause: null,
    postmortem: null,
    channels: [{ channel_id: CHANNEL_ID, name: 'ops-slack' }],
    teams: [],
    affected_entities: [],
    created_at: '2026-12-06T01:00:00Z',
    updated_by_name: 'alice',
    ...patch,
  };
}

/** The list header numbers. */
export function statsBody(): Record<string, unknown> {
  return {
    severities: [
      { severity: 'SEV1', last_30d: 1, last_90d: 2 },
      { severity: 'SEV2', last_30d: 3, last_90d: 7 },
      { severity: 'SEV3', last_30d: 0, last_90d: 4 },
      { severity: 'SEV4', last_30d: 0, last_90d: 0 },
    ],
    resolved_30d: 4,
    mttr_30d_s: 5400,
    resolved_90d: 12,
    mttr_90d_s: 7200,
    active: 1,
    stable: 1,
  };
}

/** A timeline entry; `patch` replaces fields. */
export function entryBody(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    entry_id: 'e1',
    ts: '2026-12-06T01:00:00Z',
    type: 'incident',
    kind: 'declared',
    text: null,
    author_id: USER_ID,
    actor: 'alice',
    app_id: null,
    app_name: null,
    instance_id: null,
    instance_name: null,
    rule_id: null,
    rule_name: null,
    severity: null,
    from_state: null,
    to_state: null,
    event_id: null,
    command_id: null,
    status: null,
    title: null,
    version: null,
    detail: { severity: 'SEV2' },
    ...patch,
  };
}
