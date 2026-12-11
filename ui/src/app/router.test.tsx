// SPDX-License-Identifier: Apache-2.0
//
// Top-level routes (docs/15 §3.1): "/" opens the overview (through sign-in when there is no
// session), the WO-04 XLog PoC stays lazy-loaded at /xlog-poc outside the shell, unknown paths
// say so inside the shell (after sign-in) and link to the start page.
// Requirements (test/README.md §5): { type: 'req', description: 'F-U14' }
import { screen, waitFor } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { installApiStub, uninstallApiStub } from '../../test/apiStub';
import { installCanvasMock, mockLayout } from '../../test/canvasMock';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
  signedOut,
} from '../../test/renderApp';
import { installDomStubs } from '../components/testing/dom';
import common from '../locales/en/common.json';

beforeAll(async () => {
  // `/` opens the live console (C-329 (1)), a lazy route with many modules: load it once so that a
  // loaded machine does not spend the first test's find timeout on module transformation (uPlot
  // reads matchMedia on import).
  installDomStubs();
  await Promise.all([preloadRoutes(), import('../features/live/LivePage')]);
}, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  installCanvasMock();
  mockLayout(1000, 420);
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
});

describe('routes', () => {
  // T-UI-568: `/` opened the overview until ADR-0011 C-329 (1) made the live console the first
  // screen; the redirect still keeps the global keys and drops the screen keys.
  it('T-UI-568 opens the live console at / and keeps the global keys of the query', async () => {
    signedIn(installApiStub());
    const app = renderApp('/?from=now-1h&kind=batch&tab=sql');
    expect(await screen.findByTestId('live-page', {}, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.queryByTestId('route-pending')).not.toBeInTheDocument();
    expect(app.url()).toBe('/live?from=now-1h&kind=BATCH');
  });

  it('sends a visitor without a session from / to the sign-in page', async () => {
    signedOut(installApiStub());
    const app = renderApp('/');
    expect(await screen.findByTestId('login-form')).toBeInTheDocument();
    // The first screen is the live console (C-329 (1)); it was /overview before.
    expect(app.url()).toBe(`/login?next=${encodeURIComponent('/live')}`);
  });

  it('lazy-loads the XLog PoC at /xlog-poc without the shell or a session', async () => {
    const stub = installApiStub();
    renderApp('/xlog-poc?n=100');
    expect(await screen.findByTestId('xlog-poc-page')).toBeInTheDocument();
    expect(await screen.findByTestId('xlog-canvas')).toBeInTheDocument();
    expect(screen.queryByTestId('app-shell')).not.toBeInTheDocument();
    expect(stub.requests).toEqual([]);
  });

  it('says inside the shell that an unknown path does not exist and links to the start page (C-271)', async () => {
    signedIn(installApiStub());
    renderApp('/no/such/page');
    const page = await screen.findByTestId('route-not-found', {}, { timeout: 5000 });
    expect(page).toHaveTextContent(common.route.notFound.title);
    // The shell stays: top bar and menu, so the way on is in view.
    expect(screen.getByTestId('app-shell')).toBeInTheDocument();
    expect(screen.getByTestId('side-menu')).toBeInTheDocument();
    // The asked address is shown as text.
    expect(screen.getByTestId('route-not-found-path')).toHaveTextContent('/no/such/page');
    expect(screen.getByRole('link', { name: common.route.notFound.home })).toHaveAttribute(
      'href',
      '/',
    );
    await waitFor(() => {
      expect(document.title).toBe('Page not found · Argos APM');
    });
  });

  it('keeps the application context for an unknown address under /apps/:appId', async () => {
    signedIn(installApiStub());
    renderApp('/apps/1/services');
    expect(await screen.findByTestId('route-not-found', {}, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.getByTestId('side-menu-dashboard')).toBeInTheDocument();
  });

  it('sends a visitor without a session at an unknown address to the sign-in page first', async () => {
    signedOut(installApiStub());
    renderApp('/no/such/page');
    expect(await screen.findByTestId('login-form')).toBeInTheDocument();
    expect(screen.queryByTestId('route-not-found')).not.toBeInTheDocument();
  });

  it('redirects /apps/:appId to its dashboard', async () => {
    signedIn(installApiStub());
    const app = renderApp('/apps/3?from=now-6h');
    await waitFor(() => {
      expect(app.url()).toBe('/apps/3/dashboard?from=now-6h');
    });
  });
});
