// SPDX-License-Identifier: Apache-2.0
//
// T-UI-098e: the team filter of the top bar on the overview (docs/15 §3.2, §9.1, ADR-0010 C-284
// (3)): a member of a team starts on "My teams" (team=mine on the overview and its alert list), a
// stored "All teams" sends no team, the application selector lists the team's applications only,
// and without teams there is no team select at all.
import { screen, waitFor, within } from '@testing-library/react';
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
  renderApp('/overview');
  const page = await screen.findByTestId('overview-page', {}, FIND);
  await waitFor(() => {
    expect(['ready', 'empty', 'error']).toContain(page.getAttribute('data-state'));
  }, FIND);
  return page;
}

describe('T-UI-098e team filter on the overview (ADR-0010 C-284 (3))', () => {
  it('starts a team member on My teams and narrows the application selector', async () => {
    const user = userEvent.setup();
    stub.on('GET /api/v1/teams', () => envelope(teams(true)));
    await openOverview();
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/overview').at(-1)?.query.get('team')).toBe('mine');
    }, FIND);
    expect(stub.calls('GET /api/v1/overview').every((c) => c.query.get('team') === 'mine')).toBe(
      true,
    );
    expect(await screen.findByTestId('topbar-team-select', {}, FIND)).toBeInTheDocument();

    await user.click(within(screen.getByTestId('app-select')).getByRole('combobox'));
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
