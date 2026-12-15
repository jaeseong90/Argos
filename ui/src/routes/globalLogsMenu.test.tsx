// SPDX-License-Identifier: Apache-2.0
//
// T-UI-667 (docs/15 §3.3, §9.18, ADR-0011 C-340): the Logs menu item opens the logs of every
// application and host `/logs` when no application can be chosen (it was unavailable before), and
// stays the current item there; with a recent application it keeps opening that application's
// logs (T-UI-156). `/logs` is a route of its own: it loads the global screen.
// Requirements (test/README.md §5): { type: 'req', description: 'C-340' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../test/renderApp';

import { screenById } from './screens';
import { menuTarget } from './SideMenu';

const FIND = { timeout: 5000 };
let stub: ApiStub;

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('POST /api/v1/logs/search', () => envelope([], { total: 0 }));
  stub.on('POST /api/v1/logs/histogram', () => envelope({ step_seconds: 60, buckets: [] }));
  stub.on('GET /api/v1/logs/facets', () =>
    envelope({ sources: [], hosts: [], files: [], truncated: false }),
  );
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-667 the Logs item without an application', () => {
  it('T-UI-667 without a usable recent application it opens the logs of every application and host', async () => {
    signedIn(stub);
    localStorage.setItem('argos.ui.recentApps', JSON.stringify([99]));
    const app = renderApp('/overview?from=now-1h');
    const menu = await screen.findByTestId('side-menu', {}, FIND);
    const logs = await within(menu).findByTestId('side-menu-logs', {}, FIND);
    expect(logs).toHaveAttribute('href', '/logs?from=now-1h');
    expect(within(menu).queryByTestId('side-menu-logs-unavailable')).toBeNull();
    fireEvent.click(logs);
    await waitFor(() => {
      expect(app.url()).toBe('/logs?from=now-1h');
    }, FIND);
    const page = await screen.findByTestId('logs-page', {}, FIND);
    expect(page).toHaveAttribute('data-scope', 'global');
    await waitFor(() => {
      expect(within(menu).getByTestId('side-menu-logs')).toHaveAttribute('aria-current', 'page');
    }, FIND);
    expect(stub.calls('POST /api/v1/logs/search').length).toBeGreaterThan(0);
  });

  it('T-UI-667 on `/logs` with a recent application the item stays on the global screen', async () => {
    signedIn(stub);
    localStorage.setItem('argos.ui.recentApps', JSON.stringify([3]));
    renderApp('/logs?from=now-1h');
    await screen.findByTestId('logs-page', {}, FIND);
    const menu = screen.getByTestId('side-menu');
    await waitFor(() => {
      expect(within(menu).getByTestId('side-menu-logs')).toHaveAttribute(
        'href',
        '/logs?from=now-1h',
      );
    }, FIND);
    expect(within(menu).getByTestId('side-menu-logs')).toHaveAttribute('aria-current', 'page');
  });

  it('T-UI-667 menuTarget: the global screen only without an application or while it is current', () => {
    const logs = screenById('logs');
    expect(menuTarget(logs, null, 'overview')?.id).toBe('global-logs');
    expect(menuTarget(logs, 3, 'global-logs')?.id).toBe('global-logs');
    expect(menuTarget(logs, 3, 'alerts')).toBeUndefined();
    // Screens without a global screen never change their target.
    expect(menuTarget(screenById('xlog'), null, 'overview')).toBeUndefined();
    expect(screenById('global-logs')).toMatchObject({ scope: 'global', path: 'logs', menu: false });
  });
});
