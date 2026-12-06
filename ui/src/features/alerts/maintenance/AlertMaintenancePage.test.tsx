// SPDX-License-Identifier: Apache-2.0
//
// The maintenance screen `/alerts/maintenance` (ADR-0010 C-285 (2)): the windows by section,
// names and reasons as text, an operator creates a one-off window for every application, ends an
// active window now and deletes one after confirming; a viewer reads only.
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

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
import type { MaintenanceWindow } from '../../../api/alertMaintenance';
import { untrusted } from '../../../api/untrusted';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { resetWrittenUrls } from '../../../state/useUrlState';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S26' };

const FIND = { timeout: 5000 };
const W_ACTIVE = '5a1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a01';
const W_WEEKLY = '5a1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a02';
const W_PAST = '5a1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a03';

let stub: ApiStub;
let windows: MaintenanceWindow[] = [];

function windowOf(id: string, overrides: Partial<MaintenanceWindow> = {}): MaintenanceWindow {
  return {
    id,
    name: untrusted('DB upgrade'),
    reason: null,
    origin: 'maintenance',
    status: 'active',
    scope: {
      all_apps: false,
      app_ids: [1],
      app_groups: [],
      team_ids: [],
      envs: [untrusted('prod')],
      instance_ids: [],
      rule_ids: [],
    },
    schedule: {
      kind: 'once',
      starts_at: '2026-12-01T10:00:00.000Z',
      ends_at: '2026-12-01T12:00:00.000Z',
      days: [],
      start_time: null,
      duration_minutes: null,
      until: null,
      time_zone: 'UTC',
    },
    current: { start: '2026-12-01T10:00:00.000Z', end: '2026-12-01T12:00:00.000Z' },
    next: null,
    last: null,
    ended_early_at: null,
    created_by: 'ops',
    created_at: '2026-12-01T09:00:00.000Z',
    updated_at: '2026-12-01T09:00:00.000Z',
    version: 1,
    ...overrides,
  };
}

async function open(roles: string[] = ['operator']) {
  signedIn(stub, { roles });
  stub.on('GET /api/v1/alerts/maintenance', () => envelope(windows));
  stub.on('GET /api/v1/alerts/rules', () => envelope([]));
  stub.on('GET /api/v1/teams', () => envelope([]));
  const app = renderApp('/alerts/maintenance');
  const page = await screen.findByTestId('alert-maintenance', {}, FIND);
  await waitFor(() => {
    expect(
      screen.queryByTestId('maintenance-section-active') ??
        screen.queryByTestId('maintenance-empty'),
    ).not.toBeNull();
  }, FIND);
  return { app, page };
}

function rowOf(id: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(`[data-window-id="${id}"]`);
  if (element === null) {
    throw new Error(`no window row ${id}`);
  }
  return element;
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  resetWrittenUrls();
  stub = installApiStub();
  windows = [];
});

afterEach(() => {
  uninstallApiStub();
});

describe('maintenance windows screen (ADR-0010 C-285 (2))', () => {
  it('T-UI-104b lists active, recurring and past windows in their sections with names as text', async () => {
    windows = [
      windowOf(W_ACTIVE, { name: untrusted(XSS_PAYLOADS[0] ?? '<b>x</b>') }),
      windowOf(W_WEEKLY, {
        status: 'recurring',
        origin: 'mute',
        current: null,
        reason: untrusted(XSS_PAYLOADS[1] ?? '<i>y</i>'),
        schedule: {
          kind: 'weekly',
          starts_at: null,
          ends_at: null,
          days: ['sat', 'sun'],
          start_time: '02:00',
          duration_minutes: 120,
          until: null,
          time_zone: 'UTC',
        },
        next: { start: '2026-12-05T02:00:00.000Z', end: '2026-12-05T04:00:00.000Z' },
      }),
      windowOf(W_PAST, {
        status: 'past',
        current: null,
        last: { start: '2026-11-20T10:00:00.000Z', end: '2026-11-20T12:00:00.000Z' },
      }),
    ];
    const { page } = await open();
    const inSection = (key: string, id: string): boolean =>
      screen.getByTestId(`maintenance-section-${key}`).querySelector(`[data-window-id="${id}"]`) !==
      null;
    await waitFor(() => {
      expect(inSection('active', W_ACTIVE)).toBe(true);
    }, FIND);
    expect(rowOf(W_ACTIVE).dataset.status).toBe('active');
    expect(inSection('recurring', W_WEEKLY)).toBe(true);
    expect(inSection('past', W_PAST)).toBe(true);
    expect(screen.queryByTestId('maintenance-section-upcoming')).toBeNull();
    expect(findInjectedMarkup(page)).toEqual([]);
  });

  it('T-UI-104b an operator creates a one-off window for every application', async () => {
    stub.on('POST /api/v1/alerts/maintenance', () => envelope(windowOf(W_ACTIVE), {}, 201));
    await open();
    fireEvent.click(await screen.findByTestId('maintenance-new', {}, FIND));
    const editor = await screen.findByTestId('maintenance-editor', {}, FIND);
    fireEvent.change(within(editor).getByTestId('maintenance-name'), {
      target: { value: 'Network maintenance' },
    });
    fireEvent.click(within(editor).getByTestId('maintenance-all-apps'));
    fireEvent.click(within(editor).getByTestId('maintenance-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/alerts/maintenance')).toHaveLength(1);
    }, FIND);
    const body = stub.calls('POST /api/v1/alerts/maintenance')[0]?.body as {
      name: string;
      scope: { all_apps: boolean; app_ids: number[] };
      schedule: { kind: string; starts_at: string; ends_at: string };
    };
    expect(body.name).toBe('Network maintenance');
    expect(body.scope.all_apps).toBe(true);
    expect(body.scope.app_ids).toEqual([]);
    expect(body.schedule.kind).toBe('once');
    expect(Date.parse(body.schedule.ends_at) - Date.parse(body.schedule.starts_at)).toBe(
      2 * 3_600_000,
    );
    await waitFor(() => {
      expect(screen.queryByTestId('maintenance-editor')).toBeNull();
    }, FIND);
  });

  it('T-UI-104b a window without a scope is not sent', async () => {
    await open();
    fireEvent.click(await screen.findByTestId('maintenance-new', {}, FIND));
    const editor = await screen.findByTestId('maintenance-editor', {}, FIND);
    fireEvent.change(within(editor).getByTestId('maintenance-name'), { target: { value: 'x' } });
    fireEvent.click(within(editor).getByTestId('maintenance-save'));
    await new Promise((r) => setTimeout(r, 100));
    expect(stub.calls('POST /api/v1/alerts/maintenance')).toHaveLength(0);
    expect(within(editor).getByTestId('maintenance-save')).toBeDisabled();
  });

  it('T-UI-104b an operator ends an active window now and deletes one after confirming', async () => {
    windows = [windowOf(W_ACTIVE)];
    stub.on(`POST /api/v1/alerts/maintenance/${W_ACTIVE}/end`, () =>
      envelope(windowOf(W_ACTIVE, { status: 'past', current: null })),
    );
    stub.on(`DELETE /api/v1/alerts/maintenance/${W_ACTIVE}`, () => noContent());
    await open();
    await waitFor(() => {
      expect(rowOf(W_ACTIVE)).toBeTruthy();
    }, FIND);
    fireEvent.click(within(rowOf(W_ACTIVE)).getByTestId('row-actions-more'));
    fireEvent.click(await screen.findByTestId('maintenance-action-end', {}, FIND));
    await waitFor(() => {
      expect(stub.calls(`POST /api/v1/alerts/maintenance/${W_ACTIVE}/end`)).toHaveLength(1);
    }, FIND);
    fireEvent.click(within(rowOf(W_ACTIVE)).getByTestId('row-actions-more'));
    fireEvent.click(await screen.findByTestId('maintenance-action-delete', {}, FIND));
    const dialog = await screen.findByTestId('maintenance-delete-modal', {}, FIND);
    expect(stub.calls(`DELETE /api/v1/alerts/maintenance/${W_ACTIVE}`)).toHaveLength(0);
    fireEvent.click(within(dialog).getByTestId('maintenance-delete-confirm'));
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/alerts/maintenance/${W_ACTIVE}`)).toHaveLength(1);
    }, FIND);
  });

  it('T-UI-104b a viewer reads the windows without the new button or row actions', async () => {
    windows = [windowOf(W_ACTIVE)];
    await open(['viewer']);
    await waitFor(() => {
      expect(rowOf(W_ACTIVE)).toBeTruthy();
    }, FIND);
    expect(screen.queryByTestId('maintenance-new')).toBeNull();
    expect(within(rowOf(W_ACTIVE)).queryByTestId('row-actions-more')).toBeNull();
  });
});
