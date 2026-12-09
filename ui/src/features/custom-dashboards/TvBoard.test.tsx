// SPDX-License-Identifier: Apache-2.0
//
// T-UI-414 (docs/25 §4.2, ADR-0011 C-322): the wall display (TV) mode over the API stub. One
// dashboard with `?tv=1` (read-only widgets, the title as text, a clock, the last refresh, the exit
// link to the same dashboard), the disconnection band after two refreshes in a row failed and gone
// after the next good one, the idle cursor after 3 seconds, the rotation of `/dashboards/tv` with
// its position and the empty rotation; the dashboard page's "TV mode" link keeps the address.
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});
const { appDashboardBody, appsBody, DASHBOARD_ID, dashboardBody, dashboardsApp, serviceStatsBody } =
  await import('./testing/renderDashboards');

export const REQ = { type: 'req', description: 'docs/25 §4.2' };

const FIND = { timeout: 5000 };
const GET = `GET /api/v1/dashboards/${DASHBOARD_ID}`;
const SECOND = '9c4d0000-0000-4000-8000-000000000002';

let stub: ApiStub;

function renderAt(path: string) {
  const app = dashboardsApp(path);
  return { ...render(app.element), url: app.url };
}

async function board(): Promise<HTMLElement> {
  // The dashboard is there when its widgets are (before, the title is the fallback).
  await waitFor(() => {
    expect(document.querySelectorAll('[data-widget-id]').length).toBeGreaterThan(0);
  }, FIND);
  return screen.getByTestId('tv-board');
}

beforeEach(() => {
  stub = installApiStub();
  stub.on(GET, () => envelope(dashboardBody()));
  stub.on(`GET /api/v1/dashboards/${SECOND}`, () =>
    envelope(dashboardBody({ dashboard_id: SECOND, title: 'Network operations' })),
  );
  stub.on('GET /api/v1/apps', () => envelope(appsBody()));
  stub.on('GET /api/v1/apps/3/dashboard', () => envelope(appDashboardBody(0.12)));
  stub.on('GET /api/v1/apps/3/services/stats', () => envelope(serviceStatsBody()));
  stub.on('GET /api/v1/apps/3/instances', () => envelope([]));
});

afterEach(() => {
  vi.useRealTimers();
  uninstallApiStub();
});

describe('T-UI-414 wall display mode (docs/25 §4.2)', () => {
  it('T-UI-414 shows one dashboard read-only with a clock, the last refresh and the way back', async () => {
    renderAt(`/dashboards/${DASHBOARD_ID}?tv=1&from=now-1h`);
    const tv = await board();
    expect(screen.getByTestId('tv-title')).toHaveTextContent('Payments');
    expect(screen.queryByTestId('cdash-view')).toBeNull();
    expect(screen.queryByTestId('cdash-edit')).toBeNull();
    expect(tv.querySelectorAll('[data-widget-id]').length).toBeGreaterThan(0);
    expect(screen.getByTestId('tv-clock')).toHaveAttribute('dateTime');
    await waitFor(() => {
      expect(screen.getByTestId('tv-updated')).toHaveTextContent(/^Updated /);
    }, FIND);
    expect(screen.getByTestId('tv-exit')).toHaveAttribute('href', `/dashboards/${DASHBOARD_ID}`);
    expect(screen.queryByTestId('tv-disconnected')).toBeNull();
    expect(screen.queryByTestId('tv-rotation')).toBeNull();
  });

  it('T-UI-414 renders a collected title as text (SEC-61)', async () => {
    const payload = XSS_PAYLOADS[0] ?? '';
    stub.on(GET, () => envelope(dashboardBody({ title: payload })));
    renderAt(`/dashboards/${DASHBOARD_ID}?tv=1`);
    await board();
    expect(screen.getByTestId('tv-title')).toHaveTextContent(payload);
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-414 shows the disconnection band after two failed refreshes and hides it after a good one', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    let failing = false;
    stub.on(GET, () => (failing ? errorBody(503, 'unavailable') : envelope(dashboardBody())));
    renderAt(`/dashboards/${DASHBOARD_ID}?tv=1`);
    await board();
    failing = true;
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15_000);
    });
    expect(screen.queryByTestId('tv-disconnected')).toBeNull();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15_000);
    });
    await waitFor(() => {
      expect(screen.getByTestId('tv-disconnected')).toHaveAttribute('role', 'alert');
    }, FIND);
    expect(screen.getByTestId('tv-disconnected')).toHaveTextContent(/Disconnected/);
    expect(screen.getByTestId('tv-board')).toHaveAttribute('data-disconnected', 'true');
    // The dashboard stays on the wall with its last good data.
    expect(screen.getByTestId('tv-title')).toHaveTextContent('Payments');
    failing = false;
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15_000);
    });
    await waitFor(() => {
      expect(screen.queryByTestId('tv-disconnected')).toBeNull();
    }, FIND);
  });

  it('T-UI-414 hides the cursor after 3 seconds without a move and shows it on a move', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    renderAt(`/dashboards/${DASHBOARD_ID}?tv=1`);
    const tv = await board();
    fireEvent.pointerMove(tv);
    expect(tv).not.toHaveClass('tv-board--idle');
    await act(async () => {
      await vi.advanceTimersByTimeAsync(4_000);
    });
    expect(screen.getByTestId('tv-board')).toHaveClass('tv-board--idle');
    fireEvent.pointerMove(screen.getByTestId('tv-board'));
    expect(screen.getByTestId('tv-board')).not.toHaveClass('tv-board--idle');
  });

  it('T-UI-414 rotates the dashboards of ids= at the interval and says which one is shown', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    renderAt(`/dashboards/tv?ids=${DASHBOARD_ID},${SECOND}&interval=30`);
    await board();
    expect(screen.getByTestId('tv-board')).toHaveAttribute('data-dashboard', DASHBOARD_ID);
    expect(screen.getByTestId('tv-rotation')).toHaveTextContent(/^1 of 2, next in \d+ s$/);
    await act(async () => {
      await vi.advanceTimersByTimeAsync(31_000);
    });
    await waitFor(() => {
      expect(screen.getByTestId('tv-board')).toHaveAttribute('data-dashboard', SECOND);
    }, FIND);
    await waitFor(() => {
      expect(screen.getByTestId('tv-title')).toHaveTextContent('Network operations');
    }, FIND);
    expect(screen.getByTestId('tv-rotation')).toHaveTextContent(/^2 of 2/);
  });

  it('T-UI-414 says what to add when the rotation has no valid id', async () => {
    renderAt('/dashboards/tv?ids=,,%3Cscript%3E');
    expect(await screen.findByTestId('tv-no-ids', {}, FIND)).toBeInTheDocument();
    expect(stub.calls(GET)).toHaveLength(0);
  });

  it('T-UI-414 the dashboard page opens TV mode on the same dashboard and range', async () => {
    renderAt(`/dashboards/${DASHBOARD_ID}?from=now-6h`);
    const link = await screen.findByTestId('cdash-tv', {}, FIND);
    expect(link).toHaveAttribute('href', `/dashboards/${DASHBOARD_ID}?tv=1&from=now-6h`);
  });
});
