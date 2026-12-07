// SPDX-License-Identifier: Apache-2.0
//
// T-UI-098e: the team filter of the top bar on the overview (docs/15 §3.2, §9.1, ADR-0010 C-284
// (3)): a member of a team starts on "My teams" (team=mine on the overview and its alert list), a
// stored "All teams" sends no team, the application selector lists the team's applications only
// (on an APM screen: the overview has no entity selector since ADR-0011 C-293), and without teams
// there is no team select at all.
import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';

import { overviewApp, overviewBody, overviewMeta } from './testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-95' };

const FIND = { timeout: 5000 };
const TEAM = 'a0000000-0000-4000-8000-000000000001';
let stub: ApiStub;

function teams(mine: boolean) {
  return [
    {
      id: TEAM,
      name: 'Payments',
      description: null,
      member_count: 2,
      mine,
      app_ids: [3],
    },
  ];
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  signedIn(stub);
  stub.on('GET /api/v1/overview', () =>
    envelope(overviewBody([overviewApp(3, 'billing')]), overviewMeta('2026-11-23T10:00:00.000Z')),
  );
});

afterEach(() => {
  uninstallApiStub();
  localStorage.removeItem('argos.ui.teamFilter');
});

async function openOverview() {
  const app = renderApp('/overview');
  const page = await screen.findByTestId('overview-page', {}, FIND);
  await waitFor(() => {
    expect(['ready', 'empty', 'error']).toContain(page.getAttribute('data-state'));
  }, FIND);
  return { page, app };
}

describe('T-UI-098e team filter on the overview (ADR-0010 C-284 (3))', () => {
  it('starts a team member on My teams and narrows the application selector', async () => {
    const user = userEvent.setup();
    stub.on('GET /api/v1/teams', () => envelope(teams(true)));
    const { app } = await openOverview();
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/overview').at(-1)?.query.get('team')).toBe('mine');
    }, FIND);
    expect(stub.calls('GET /api/v1/overview').every((c) => c.query.get('team') === 'mine')).toBe(
      true,
    );
    expect(await screen.findByTestId('topbar-team-select', {}, FIND)).toBeInTheDocument();
    // The overview has no entity selector (ADR-0011 C-293); the application map of every
    // application is an APM screen with "All applications".
    expect(screen.queryByTestId('app-select')).toBeNull();
    act(() => {
      void app.router.navigate('/map');
    });
    await user.click(
      within(await screen.findByTestId('app-select', {}, FIND)).getByRole('combobox'),
    );
    await waitFor(() => {
      expect(document.querySelector('.ant-select-dropdown')).not.toBeNull();
    });
    expect(document.querySelector('[data-testid="app-select-option-3"]')).not.toBeNull();
    expect(document.querySelector('[data-testid="app-select-option-1"]')).toBeNull();
  });

  it('sends no team for a stored All teams', async () => {
    localStorage.setItem('argos.ui.teamFilter', 'all');
    stub.on('GET /api/v1/teams', () => envelope(teams(true)));
    await openOverview();
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/overview').length).toBeGreaterThan(0);
    }, FIND);
    expect(stub.calls('GET /api/v1/overview').every((c) => !c.query.has('team'))).toBe(true);
  });

  it('starts a member whose teams cover no application on All teams', async () => {
    stub.on('GET /api/v1/teams', () => envelope([{ ...teams(true)[0], app_ids: [] }]));
    await openOverview();
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/overview').length).toBeGreaterThan(0);
    }, FIND);
    expect(stub.calls('GET /api/v1/overview').every((c) => !c.query.has('team'))).toBe(true);
  });

  it('says that the team filter empties the list and offers all teams', async () => {
    const user = userEvent.setup();
    localStorage.setItem('argos.ui.teamFilter', 'mine');
    stub.on('GET /api/v1/teams', () => envelope([{ ...teams(true)[0], app_ids: [] }]));
    stub.on('GET /api/v1/overview', (call) =>
      envelope(
        overviewBody(call.query.has('team') ? [] : [overviewApp(3, 'billing')]),
        overviewMeta('2026-11-23T10:00:00.000Z'),
      ),
    );
    await openOverview();
    const empty = await screen.findByTestId('overview-empty', {}, FIND);
    expect(empty).toHaveTextContent('The team filter of the top bar');
    expect(empty).not.toHaveTextContent('No application has connected');
    await user.click(within(empty).getByTestId('overview-empty-all-teams'));
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/overview').at(-1)?.query.has('team')).toBe(false);
    }, FIND);
    expect(localStorage.getItem('argos.ui.teamFilter')).toBe('all');
  });

  it('shows no team select and sends no team without teams', async () => {
    stub.on('GET /api/v1/teams', () => envelope([]));
    await openOverview();
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/overview').length).toBeGreaterThan(0);
    }, FIND);
    expect(screen.queryByTestId('topbar-team-select')).toBeNull();
    expect(stub.calls('GET /api/v1/overview').every((c) => !c.query.has('team'))).toBe(true);
  });
});
