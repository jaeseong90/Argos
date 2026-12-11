// SPDX-License-Identifier: Apache-2.0
//
// The administrator's "Menu visibility" card on /admin/config (docs/15 §3.3, §9.10, ADR-0011 C-332
// (1)): every area and menu screen as a checkbox from the current setting, the fixed ones disabled
// with the reason, Save sends the hidden names (sorted, hideable only) and the menu re-reads the
// setting (T-UI-565); refused names are reported next to their box, other failures under the
// buttons (T-UI-569).
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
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
import enAdmin from '../../../locales/en/admin.json';
import { resetWrittenUrls } from '../../../state/useUrlState';

import { refusalsByName } from './MenuVisibilityCard';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-332' };

const FIND = { timeout: 5000 };
const GET = 'GET /api/v1/ui/menu';
const PUT = 'PUT /api/v1/admin/ui/menu';

let stub: ApiStub;
let stored: { hidden_areas: string[]; hidden_screens: string[]; beta_screens: string[] };

async function openCard(): Promise<HTMLElement> {
  signedIn(stub, { roles: ['admin'] });
  renderApp('/admin/config');
  const card = await screen.findByTestId('menu-visibility', {}, FIND);
  await within(card).findByTestId('menu-visibility-form', {}, FIND);
  return card;
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  resetWrittenUrls();
  stub = installApiStub();
  stored = { hidden_areas: ['logs'], hidden_screens: ['xlog'], beta_screens: [] };
  stub.on(GET, () => envelope(stored));
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
});

describe('menu visibility card (T-UI-565)', () => {
  it('T-UI-565 shows the current setting, disables the fixed areas and screens with the reason', async () => {
    const card = await openCard();
    // Hidden area and screen: unchecked.
    expect(within(card).getByTestId('menu-visibility-area-toggle-logs')).not.toBeChecked();
    expect(within(card).getByTestId('menu-visibility-screen-xlog')).not.toBeChecked();
    expect(within(card).getByTestId('menu-visibility-screen-dashboard')).toBeChecked();
    // A hidden area's screens are unchecked and disabled, with the note.
    expect(within(card).getByTestId('menu-visibility-area-hidden-logs')).toBeInTheDocument();
    // Fixed: overview and administration areas, live, overview and administration screens.
    for (const area of ['overview', 'admin']) {
      const box = within(card).getByTestId(`menu-visibility-area-toggle-${area}`);
      expect(box).toBeDisabled();
      expect(box).toBeChecked();
    }
    for (const id of ['live', 'overview', 'admin-apps', 'admin-config']) {
      expect(within(card).getByTestId(`menu-visibility-screen-${id}`)).toBeDisabled();
    }
    expect(
      within(within(card).getByTestId('menu-visibility-area-overview')).getAllByText(
        enAdmin.menu.alwaysShown,
      ).length,
    ).toBeGreaterThan(0);
    // Nothing changed yet: nothing to save.
    expect(within(card).getByTestId('menu-visibility-save')).toBeDisabled();
  });

  it('T-UI-565 saves the hidden names (sorted, hideable only) and re-reads the setting', async () => {
    stub.on(PUT, (request) => {
      stored = { ...(request.body as typeof stored), beta_screens: [] };
      return envelope(stored);
    });
    const card = await openCard();
    fireEvent.click(within(card).getByTestId('menu-visibility-area-toggle-logs'));
    fireEvent.click(within(card).getByTestId('menu-visibility-screen-dashboard'));
    fireEvent.click(within(card).getByTestId('menu-visibility-screen-xlog'));
    fireEvent.click(within(card).getByTestId('menu-visibility-save'));
    await waitFor(() => {
      expect(stub.calls(PUT)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(PUT)[0]?.body).toEqual({ hidden_areas: [], hidden_screens: ['dashboard'] });
    expect(await within(card).findByTestId('menu-visibility-saved', {}, FIND)).toBeInTheDocument();
    await waitFor(() => {
      expect(stub.calls(GET).length).toBeGreaterThanOrEqual(2);
    }, FIND);
    expect(within(card).getByTestId('menu-visibility-screen-dashboard')).not.toBeChecked();
  });
});

describe('menu visibility card errors (T-UI-569)', () => {
  it('T-UI-569 shows a refused name next to its box', async () => {
    stub.on(PUT, () =>
      errorBody(422, 'validation_failed', {
        details: [{ field: 'hidden_screens[0]', reason: 'not_hideable' }],
      }),
    );
    const card = await openCard();
    fireEvent.click(within(card).getByTestId('menu-visibility-screen-dashboard'));
    fireEvent.click(within(card).getByTestId('menu-visibility-save'));
    const error = await within(card).findByTestId('menu-visibility-error-dashboard', {}, FIND);
    expect(error).toHaveTextContent(enAdmin.menu.errors.notHideable);
  });

  it("T-UI-569 shows the server's list-level refusal (400 with the list as field) as a sentence", async () => {
    stub.on(PUT, () =>
      errorBody(400, 'invalid_request', {
        details: [{ field: 'hidden_screens', reason: 'not_hideable' }],
      }),
    );
    const card = await openCard();
    fireEvent.click(within(card).getByTestId('menu-visibility-screen-dashboard'));
    fireEvent.click(within(card).getByTestId('menu-visibility-save'));
    const error = await within(card).findByTestId('menu-visibility-error-general', {}, FIND);
    expect(error).toHaveTextContent(enAdmin.menu.errors.listNotHideable);
    expect(error).not.toHaveTextContent('not_hideable');
  });

  it('T-UI-569 maps error details by index or by name, the rest to the general line', () => {
    const sent = { hidden_areas: ['logs'], hidden_screens: ['dashboard', 'xlog'] };
    const result = refusalsByName(
      [
        { field: 'hidden_screens[1]', reason: 'unknown' },
        { field: 'logs', reason: 'not_hideable' },
        { field: 'hidden_screens[9]', reason: 'unknown' },
        { field: null, reason: 'too_many' },
      ],
      sent,
    );
    expect([...result.byName.entries()]).toEqual([
      ['xlog', 'unknown'],
      ['logs', 'not_hideable'],
    ]);
    expect(result.general).toEqual(['unknown', 'too_many']);
  });

  it('T-UI-569 shows any other failure under the buttons and keeps the draft', async () => {
    stub.on(PUT, () => errorBody(500, 'internal'));
    const card = await openCard();
    fireEvent.click(within(card).getByTestId('menu-visibility-screen-dashboard'));
    fireEvent.click(within(card).getByTestId('menu-visibility-save'));
    expect(await within(card).findByTestId('menu-visibility-error', {}, FIND)).toBeInTheDocument();
    expect(within(card).getByTestId('menu-visibility-screen-dashboard')).not.toBeChecked();
  });
});
