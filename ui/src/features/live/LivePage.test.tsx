// SPDX-License-Identifier: Apache-2.0
//
// The live console in the whole app (router, URL state, transport; only the HTTP boundary is
// stubbed and the WebSocket is a fake socket), docs/15 §9.24, ADR-0011 C-329: the REST fill and the
// `pulse` subscription of the chosen applications, the equalizer bars and lines from real windows,
// the per-application / total switch in the URL (T-UI-557), the dark wall theme while the preference
// is "system" and a fixed choice winning (T-UI-558), the kiosk layout (T-UI-559), the empty states
// with next steps (T-UI-560), the instance drawer from a bar (T-UI-561) and collected names as text
// (T-UI-564).
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import type { FakeSocket, FakeSockets } from '../../../test/fakeWebSocket';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import { setThemePreference } from '../../state/theme';
import { resetWrittenUrls } from '../../state/useUrlState';
import { activeInstance, activeItem, activeSnapshot } from '../active/testing/fixtures';
import { overviewApp, overviewBody } from '../overview/testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-329' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };

let stub: ApiStub;
let sockets: FakeSockets;

/** A window ending `secondsAgo` seconds before now (whole seconds). */
function window(secondsAgo: number, apps: unknown[]): Record<string, unknown> {
  const end = (Math.floor(Date.now() / 1000) - secondsAgo) * 1000;
  return { window_end: new Date(end).toISOString(), apps };
}

function pulseApp(appId: number, instances: unknown[], overrides: Record<string, unknown> = {}) {
  return {
    app_id: appId,
    count: 20,
    tps: 20,
    avg_ms: 120,
    error_count: 1,
    active: 3,
    instances,
    ...overrides,
  };
}

function pulseInstance(id: number, elapsed: number[], overrides: Record<string, unknown> = {}) {
  return {
    instance_id: id,
    count: 10,
    avg_ms: 120,
    error_count: 0,
    active: elapsed.length,
    active_elapsed_ms: elapsed,
    active_truncated: false,
    active_at: new Date().toISOString(),
    state: 'UP',
    ...overrides,
  };
}

function instanceRow(id: number, name: string) {
  return { instance_id: id, name, state: 'UP' };
}

function answer(
  apps = [overviewApp(1, 'order-api', { tps: 9 }), overviewApp(3, 'billing', { tps: 30 })],
): void {
  stub.on('GET /api/v1/overview', () => envelope(overviewBody(apps)));
  stub.on('GET /api/v1/live/pulse', () =>
    envelope(
      [
        window(3, [
          pulseApp(3, [pulseInstance(31, [9500, 200])]),
          pulseApp(1, [pulseInstance(11, [4000]), pulseInstance(12, [])]),
        ]),
        window(2, [
          pulseApp(3, [pulseInstance(31, [9600, 300])]),
          pulseApp(1, [pulseInstance(11, [4100])]),
        ]),
      ],
      { since: '2026-12-11T09:00:00.000Z' },
    ),
  );
  stub.on('GET /api/v1/apps/1/instances', () =>
    envelope([instanceRow(11, 'web-1'), instanceRow(12, 'web-2')]),
  );
  stub.on('GET /api/v1/apps/3/instances', () => envelope([instanceRow(31, 'billing-1')]));
}

async function openLive(query = '', roles = ['viewer']) {
  signedIn(stub, { roles });
  const app = renderApp(`/live${query === '' ? '' : `?${query}`}`);
  const page = await screen.findByTestId('live-page', {}, FIND);
  return { app, page };
}

/** Opens the socket and returns the `pulse` subscription frame. */
async function pulseSubscription(): Promise<{ socket: FakeSocket; id: string; params: unknown }> {
  const socket = sockets.last();
  act(() => {
    socket.serverOpen();
  });
  await waitFor(() => {
    expect(socket.framesOf('subscribe').some((f) => f.topic === 'pulse')).toBe(true);
  }, FIND);
  act(() => {
    socket.ackAll();
  });
  const frame = socket
    .framesOf('subscribe')
    .filter((f) => f.topic === 'pulse')
    .at(-1);
  return { socket, id: String(frame?.id), params: frame?.params };
}

/**
 * jsdom has no 2D canvas: every canvas (uPlot lines, the XLog panel) gets a context that accepts
 * any drawing call, so the console's one-second redraws run without a real canvas.
 */
/** uPlot draws its lines as Path2D (jsdom has none): a recorder that ignores the calls. */
class InertPath2D {
  moveTo(): void {
    // inert
  }
  lineTo(): void {
    // inert
  }
  bezierCurveTo(): void {
    // inert
  }
  quadraticCurveTo(): void {
    // inert
  }
  arc(): void {
    // inert
  }
  rect(): void {
    // inert
  }
  closePath(): void {
    // inert
  }
  addPath(): void {
    // inert
  }
}

function installPermissiveCanvas(): void {
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation(function (
    this: HTMLCanvasElement,
  ) {
    const store: Record<string | symbol, unknown> = { canvas: this };
    return new Proxy(store, {
      get(target, property) {
        if (property in target) {
          return target[property];
        }
        if (property === 'measureText') {
          return () => ({ width: 8, actualBoundingBoxAscent: 8, actualBoundingBoxDescent: 2 });
        }
        if (property === 'createLinearGradient' || property === 'createPattern') {
          return () => ({ addColorStop: () => undefined });
        }
        if (property === 'getLineDash') {
          return () => [];
        }
        return () => undefined;
      },
      set(target, property, value) {
        target[property] = value;
        return true;
      },
    }) as unknown as CanvasRenderingContext2D;
  } as never);
}

beforeAll(async () => {
  // Kept for the whole file: a chart may still draw while the last test's tree unmounts.
  vi.stubGlobal('Path2D', InertPath2D);
  // uPlot reads matchMedia when its module loads.
  installDomStubs();
  await Promise.all([preloadRoutes(), import('./LivePage')]);
}, PRELOAD_TIMEOUT_MS);

afterAll(() => {
  vi.unstubAllGlobals();
});

beforeEach(() => {
  sockets = resetShellState();
  resetWrittenUrls();
  installPermissiveCanvas();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
  setThemePreference('system');
  document.documentElement.removeAttribute('data-theme');
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe('live console: data (T-UI-557)', () => {
  it('T-UI-557 fills from GET /live/pulse, subscribes `pulse` with the default choice by TPS and draws one bar per instance', async () => {
    answer();
    await openLive();
    const eq = await screen.findByTestId('live-equalizer', {}, FIND);
    // Default choice: billing (30 TPS) before order-api (9 TPS).
    const pulseCall = stub.calls('GET /api/v1/live/pulse')[0];
    expect(pulseCall?.query.getAll('app')).toEqual(['3', '1']);
    expect(pulseCall?.query.get('seconds')).toBe('600');
    // Bars of the newest window: billing-1, then web-1 (web-2 is not in the newest window).
    await waitFor(() => {
      expect(within(eq).getByTestId('live-eq-bar-31')).toHaveAttribute('data-buckets', '1,0,0,1');
    }, FIND);
    // 4.1 s with the default thresholds 1/3/8 s: the third band.
    expect(within(eq).getByTestId('live-eq-bar-11')).toHaveAttribute('data-buckets', '0,0,1,0');
    expect(within(eq).queryByTestId('live-eq-bar-12')).not.toBeInTheDocument();
    // The 30-second average line: (1 + 1) / 2 windows for web-1.
    expect(within(eq).getByTestId('live-eq-avg-11')).toBeInTheDocument();
    // The live XLog shows every chosen application (C-331 multi-application panel).
    expect(screen.getByTestId('live-xlog')).toHaveAttribute('data-apps', '3,1');
    // Lines: one per application, 600 seconds.
    expect(screen.getByTestId('live-line-tps')).toHaveAttribute('data-points', '600');

    const { socket, id, params } = await pulseSubscription();
    expect(params).toEqual({ apps: [3, 1] });
    // A push adds the next second: web-1 now runs 3 transactions (8.5 s, 3.5 s, 10 ms).
    act(() => {
      socket.serverSend({
        op: 'push',
        id,
        topic: 'pulse',
        t: new Date().toISOString(),
        data: window(1, [
          pulseApp(3, [pulseInstance(31, [])]),
          pulseApp(1, [pulseInstance(11, [8500, 3500, 10])]),
        ]),
      });
    });
    await waitFor(() => {
      expect(within(eq).getByTestId('live-eq-bar-11')).toHaveAttribute('data-buckets', '1,0,1,1');
    }, FIND);
    expect(within(eq).getByTestId('live-eq-count-11')).toHaveTextContent('3');
    // An invalid push is ignored as a whole.
    act(() => {
      socket.serverSend({
        op: 'push',
        id,
        topic: 'pulse',
        t: new Date().toISOString(),
        data: { apps: 'x' },
      });
    });
    expect(within(eq).getByTestId('live-eq-bar-11')).toHaveAttribute('data-buckets', '1,0,1,1');
  });

  it('T-UI-557 switches the lines between per application and total through the URL key', async () => {
    answer();
    const { app } = await openLive();
    await screen.findByTestId('live-equalizer', {}, FIND);
    const legendSeries = () =>
      [
        ...screen
          .getByTestId('live-chart-tps')
          .querySelectorAll('[data-testid="chart-legend-item"]'),
      ].map((item) => item.getAttribute('data-series'));
    expect(legendSeries()).toEqual(['3', '1']);
    fireEvent.click(screen.getByTestId('live-lines-total'));
    await waitFor(() => {
      expect(app.url()).toContain('lines=total');
    });
    await waitFor(() => {
      expect(legendSeries()).toEqual(['total']);
    });
    // Point colours by application are URL state too.
    fireEvent.click(screen.getByTestId('live-xlog-color-app'));
    await waitFor(() => {
      expect(app.url()).toContain('color=app');
    });
    // The total shows its newest value next to the title (20 + 20 TPS).
    expect(screen.getByTestId('live-line-tps-value')).toHaveTextContent('40');
  });

  it('T-UI-557 keeps the chosen applications of the `apps` key and says which ones the viewer cannot see', async () => {
    answer();
    await openLive('apps=1,77');
    expect(await screen.findByTestId('live-unknown-apps', {}, FIND)).toBeInTheDocument();
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/live/pulse')[0]?.query.getAll('app')).toEqual(['1']);
    });
    const strip = await screen.findByTestId('live-strip', {}, FIND);
    expect(within(strip).getByTestId('live-strip-1')).toBeInTheDocument();
    expect(within(strip).queryByTestId('live-strip-3')).not.toBeInTheDocument();
  });
});

describe('live console: theme and kiosk (T-UI-558, T-UI-559)', () => {
  it('T-UI-558 opens dark while the theme preference is "system" and goes back when it closes', async () => {
    answer();
    const { app } = await openLive();
    await waitFor(() => {
      expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    });
    await act(async () => {
      await app.router.navigate('/overview');
    });
    await screen.findByTestId('overview-page', {}, FIND);
    await waitFor(() => {
      expect(document.documentElement.getAttribute('data-theme')).toBe('light');
    });
  });

  it('T-UI-558 keeps a theme the viewer fixed', async () => {
    setThemePreference('light');
    answer();
    await openLive();
    await screen.findByTestId('live-grid', {}, FIND);
    expect(document.documentElement.getAttribute('data-theme')).toBe('light');
  });

  it('T-UI-559 shows the console without the shell in kiosk mode', async () => {
    answer();
    await openLive('kiosk=1');
    const shell = await screen.findByTestId('app-shell', {}, FIND);
    expect(shell).toHaveAttribute('data-kiosk', '1');
    expect(screen.queryByTestId('side-menu')).not.toBeInTheDocument();
    expect(await screen.findByTestId('live-grid', {}, FIND)).toBeInTheDocument();
  });
});

describe('live console: empty states (T-UI-560)', () => {
  it('T-UI-560 without applications tells an administrator to register one (button to the applications)', async () => {
    stub.on('GET /api/v1/overview', () => envelope(overviewBody([])));
    const { app } = await openLive('', ['admin']);
    const empty = await screen.findByTestId('live-no-apps', {}, FIND);
    expect(empty).toHaveTextContent('No application yet');
    fireEvent.click(within(empty).getByTestId('live-register-app'));
    await waitFor(() => {
      expect(app.url()).toMatch(/^\/admin\/apps/);
    });
  });

  it('T-UI-560 without applications tells a viewer whom to ask (no admin button)', async () => {
    stub.on('GET /api/v1/overview', () => envelope(overviewBody([])));
    await openLive();
    const empty = await screen.findByTestId('live-no-apps', {}, FIND);
    expect(empty).toHaveTextContent('Ask an administrator');
    expect(within(empty).queryByTestId('live-register-app')).not.toBeInTheDocument();
  });

  it('T-UI-560 with applications but no agent says to install the agent', async () => {
    stub.on('GET /api/v1/overview', () =>
      envelope(overviewBody([overviewApp(1, 'order-api', { instances: { up: 0, total: 0 } })])),
    );
    stub.on('GET /api/v1/live/pulse', () => envelope([window(1, [pulseApp(1, [])])]));
    await openLive('', ['admin']);
    const empty = await screen.findByTestId('live-no-agents', {}, FIND);
    expect(within(empty).getByTestId('live-install-agent')).toBeInTheDocument();
  });
});

describe('live console: instance drawer (T-UI-561)', () => {
  it('T-UI-561 opens the running transactions of the clicked instance and gives the focus back on Esc', async () => {
    answer();
    stub.on('GET /api/v1/apps/1/active', () =>
      envelope(
        activeSnapshot(
          [activeInstance(11, 'web-1'), activeInstance(12, 'web-2')],
          [activeItem(11, '501', 4000), activeItem(12, '502', 9000), activeItem(11, '503', 200)],
        ),
        { generated_at: new Date().toISOString() },
      ),
    );
    await openLive();
    const button = await screen.findByTestId('live-eq-open-11', {}, FIND);
    button.focus();
    fireEvent.click(button);
    const drawer = await screen.findByTestId('live-drawer', {}, FIND);
    expect(drawer).toHaveAttribute('role', 'dialog');
    expect(drawer).toHaveAttribute('data-instance', '11');
    // Only this instance's rows, longest first.
    await waitFor(() => {
      expect(
        within(drawer)
          .getAllByTestId(/^active-cell-elapsed-/)
          .map((c) => c.getAttribute('data-testid')),
      ).toEqual(['active-cell-elapsed-501', 'active-cell-elapsed-503']);
    }, FIND);
    expect(stub.calls('GET /api/v1/apps/1/active')[0]?.query.get('kind')).toBe('ALL');
    fireEvent.keyDown(document, { key: 'Escape' });
    await waitFor(() => {
      expect(screen.queryByTestId('live-drawer')).not.toBeInTheDocument();
    });
    expect(document.activeElement).toBe(screen.getByTestId('live-eq-open-11'));
  });
});

describe('live console: collected names (T-UI-564)', () => {
  it('T-UI-564 shows application and instance names as text, never as markup', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror="window.__xss=1">';
    stub.on('GET /api/v1/overview', () =>
      envelope(overviewBody([overviewApp(1, payload, { tps: 5 })])),
    );
    stub.on('GET /api/v1/live/pulse', () =>
      envelope([window(1, [pulseApp(1, [pulseInstance(11, [100])])])]),
    );
    stub.on('GET /api/v1/apps/1/instances', () => envelope([instanceRow(11, payload)]));
    await openLive();
    const strip = await screen.findByTestId('live-strip', {}, FIND);
    await waitFor(() => {
      expect(within(strip).getByTestId('live-strip-link-1')).toHaveTextContent(payload);
    });
    const page = screen.getByTestId('live-page');
    await waitFor(() => {
      expect(within(page).getByTestId('live-eq-bar-11')).toBeInTheDocument();
    });
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
