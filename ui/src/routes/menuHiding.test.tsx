// SPDX-License-Identifier: Apache-2.0
//
// The side menu with the administrator's menu setting in the whole app (docs/15 §3.3, ADR-0011
// C-332): `GET /ui/menu` is read once per session; listed areas and screens leave the menu while
// their routes still open with a one-line note; the Beta badge shows before the setting arrives and
// for the screens the server lists; a failed read hides nothing (T-UI-563, T-UI-566). The live
// console is the overview area's first item (T-UI-567).
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../test/renderApp';
import { installDomStubs } from '../components/testing/dom';
import enShell from '../locales/en/shell.json';
import { resetWrittenUrls } from '../state/useUrlState';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-332' };

const FIND = { timeout: 5000 };
const MENU = 'GET /api/v1/ui/menu';

let stub: ApiStub;

function menu(hidden_areas: string[], hidden_screens: string[], beta_screens: string[] = []) {
  stub.on(MENU, () => envelope({ hidden_areas, hidden_screens, beta_screens }));
}

async function shellAt(path: string, roles: string[] = ['viewer']) {
  signedIn(stub, { roles });
  const app = renderApp(path);
  await screen.findByTestId('app-shell', {}, FIND);
  return app;
}

beforeAll(async () => {
  // The live console is a lazy route with many modules: load it once so that a loaded machine
  // does not spend the find timeout on module transformation (uPlot reads matchMedia on import).
  installDomStubs();
  await Promise.all([preloadRoutes(), import('../features/live/LivePage')]);
}, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  resetWrittenUrls();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
});

describe('menu visibility in the side menu (T-UI-563)', () => {
  it('T-UI-563 leaves out a hidden area and a hidden screen, keeps the fixed ones, and reads the setting once', async () => {
    const user = userEvent.setup();
    menu(['logs', 'overview'], ['alert-rules', 'live']);
    await shellAt('/alerts', ['admin']);
    const side = screen.getByTestId('side-menu');
    await waitFor(() => {
      expect(within(side).queryByTestId('side-menu-alert-rules')).not.toBeInTheDocument();
    }, FIND);
    expect(within(side).getByTestId('side-menu-alerts')).toBeInTheDocument();
    expect(side.querySelector('[data-area="logs"]')).toBeNull();
    // The overview area and the live console cannot be hidden: still there.
    await user.click(within(side).getByTestId('side-menu-fold-overview'));
    expect(within(side).getByTestId('side-menu-live')).toBeVisible();
    expect(within(side).getByTestId('side-menu-overview')).toBeVisible();
    // Moving to another screen does not ask again (one read per session, short stale time).
    await user.click(within(side).getByTestId('side-menu-live'));
    await screen.findByTestId('live-page', {}, FIND);
    expect(stub.calls(MENU)).toHaveLength(1);
  });

  it('T-UI-563 shows Beta on the Network screens without the setting, and a failed read hides nothing', async () => {
    const user = userEvent.setup();
    stub.on(MENU, () => errorBody(503, 'unavailable'));
    await shellAt('/live', ['admin']);
    const side = screen.getByTestId('side-menu');
    await user.click(within(side).getByTestId('side-menu-fold-infrastructure'));
    const network = side.querySelector('[data-area="infrastructure"]');
    expect(network).not.toBeNull();
    const badges = network?.querySelectorAll('.side-menu__beta') ?? [];
    expect(badges.length).toBeGreaterThan(0);
    expect(badges[0]).toHaveTextContent(enShell.menu.beta);
    // A failed read hides nothing (the one-screen logs area is still there).
    expect(side.querySelector('[data-area="logs"]')).not.toBeNull();
  });

  it('T-UI-563 shows Beta for a screen the server lists as beta', async () => {
    menu([], [], ['alerts']);
    await shellAt('/alerts');
    const side = screen.getByTestId('side-menu');
    expect(await within(side).findByTestId('side-menu-alerts-beta', {}, FIND)).toHaveTextContent(
      enShell.menu.beta,
    );
  });
});

describe('a hidden screen still opens (T-UI-566)', () => {
  it('T-UI-566 opens a screen hidden from the menu with a note, and no note on a shown screen', async () => {
    menu([], ['alerts']);
    const app = await shellAt('/alerts');
    expect(await screen.findByTestId('route-hidden-note', {}, FIND)).toHaveTextContent(
      enShell.menu.hiddenNote,
    );
    expect(app.url()).toMatch(/^\/alerts/);
    expect(screen.queryByTestId('route-forbidden')).not.toBeInTheDocument();
    await app.router.navigate('/live');
    await screen.findByTestId('live-page', {}, FIND);
    expect(screen.queryByTestId('route-hidden-note')).not.toBeInTheDocument();
  });
});

describe('overview area order (T-UI-567)', () => {
  it('T-UI-567 lists the live console before the overview in the overview area', async () => {
    menu([], []);
    await shellAt('/live');
    const group = screen.getByTestId('side-menu').querySelector('[data-area="overview"]');
    const ids = [...(group?.querySelectorAll('[data-testid^="side-menu-"]') ?? [])]
      .map((el) => el.getAttribute('data-testid'))
      .filter((id) => id === 'side-menu-live' || id === 'side-menu-overview');
    expect(ids).toEqual(['side-menu-live', 'side-menu-overview']);
    expect(screen.getByTestId('side-menu-live')).toHaveTextContent(enShell.screen.live);
  });
});
