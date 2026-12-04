// SPDX-License-Identifier: Apache-2.0
//
// The custom dashboards list (docs/15 §9.14, F-U15) over the API stub: own and shared dashboards in
// their own tables (title, description, owner, widgets, last change), titles and owner names as
// text (T-UI-005), "New dashboard" from a template sends a valid definition on $apps and opens the
// new dashboard in edit mode, delete only where the server allows it and only after confirmation,
// duplicate, the owner limit message and the empty state with its next action.
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { findInjectedMarkup, xssFired } from '../../components/testing/xssPayloads';
import { useAuthStore } from '../../state/authStore';

import { parseDefinition } from './definition';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});
const { appsBody, dashboardBody, dashboardsApp, ME, OTHER, summaryBody } =
  await import('./testing/renderDashboards');

export const REQ = { type: 'req', description: 'F-U15' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/dashboards';
const SHARED_ID = '9c4d0000-0000-4000-8000-000000000002';
const XSS_TITLE = '<img src=x onerror="window.__xss=1">';

let stub: ApiStub;

function renderList() {
  const app = dashboardsApp('/dashboards');
  return { ...render(app.element), url: app.url };
}

async function ready(state = 'ready'): Promise<HTMLElement> {
  const page = await screen.findByTestId('cdash-list', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', state);
  }, FIND);
  return page;
}

beforeEach(() => {
  stub = installApiStub();
  useAuthStore.getState().setSession({
    user: { id: ME, username: 'alice' },
    roles: ['viewer'],
    must_change_password: false,
    session_expires_at: '2099-01-01T00:00:00.000Z',
  });
  stub.on('GET /api/v1/apps', () => envelope(appsBody()));
  stub.on(LIST, () =>
    envelope([
      summaryBody({ description: 'Checkout\nflow' }),
      summaryBody({
        dashboard_id: SHARED_ID,
        title: XSS_TITLE,
        visibility: 'shared',
        owner_id: OTHER,
        owner_name: '<b>bob</b>',
        can_edit: false,
      }),
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
});

describe('custom dashboards list (docs/15 §9.14)', () => {
  it('lists own and shared dashboards apart, collected names as text (T-UI-005)', async () => {
    renderList();
    await ready();
    const mine = screen.getByTestId('cdash-mine');
    const shared = screen.getByTestId('cdash-shared');
    expect(within(mine).getByText('Payments')).toBeInTheDocument();
    expect(
      within(mine).getByText('Checkout flow', { normalizer: (s) => s.replace(/\s+/g, ' ') }),
    ).toBeInTheDocument();
    expect(within(mine).getByTestId('cdash-list-visibility')).toHaveTextContent('Private');
    expect(within(shared).getByText(XSS_TITLE)).toBeInTheDocument();
    expect(within(shared).getByText('<b>bob</b>')).toBeInTheDocument();
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
    // Delete only where the server allows it (owner or administrator): in the row's "⋯" menu,
    // last and red; duplicate stays the one visible action.
    expect(within(mine).getAllByTestId('cdash-list-duplicate')).toHaveLength(1);
    expect(within(shared).getAllByTestId('cdash-list-duplicate')).toHaveLength(1);
    expect(within(shared).queryByTestId('row-actions-more')).toBeNull();
    const more = within(mine).getAllByTestId('row-actions-more');
    expect(more).toHaveLength(1);
    expect(more[0]).toHaveAccessibleName('More actions for this dashboard');
    fireEvent.click(more[0] as HTMLElement);
    const menu = screen.getByTestId('row-actions-menu');
    expect(within(menu).getByTestId('cdash-list-delete')).toHaveClass('popup__menu-item--danger');
  });

  it('creates a dashboard from a template on $apps and opens it in edit mode', async () => {
    let sent: Record<string, unknown> | null = null;
    stub.on('POST /api/v1/dashboards', (request) => {
      sent = request.body as Record<string, unknown>;
      return envelope(
        dashboardBody({ dashboard_id: '9c4d0000-0000-4000-8000-000000000009' }),
        {},
        201,
      );
    });
    stub.on('GET /api/v1/dashboards/9c4d0000-0000-4000-8000-000000000009', () =>
      envelope(dashboardBody({ dashboard_id: '9c4d0000-0000-4000-8000-000000000009' })),
    );
    const { url } = renderList();
    await ready();
    fireEvent.click(screen.getByTestId('cdash-template-app'));
    const dialog = await screen.findByTestId('cdash-settings-dialog');
    expect(within(dialog).getByTestId('cdash-settings-start-app')).toBeChecked();
    // A name is required.
    fireEvent.click(within(dialog).getByTestId('cdash-settings-submit'));
    expect(within(dialog).getByRole('alert')).toHaveTextContent('Enter a name');
    fireEvent.change(within(dialog).getByTestId('cdash-settings-title'), {
      target: { value: '  Orders  ' },
    });
    fireEvent.click(within(dialog).getByTestId('cdash-settings-visibility-shared'));
    fireEvent.click(within(dialog).getByTestId('cdash-settings-submit'));
    await waitFor(() => {
      expect(sent).not.toBeNull();
    });
    const body = sent as unknown as Record<string, unknown>;
    expect(body.title).toBe('Orders');
    expect(body.visibility).toBe('shared');
    const definition = parseDefinition(body.definition);
    expect(definition).not.toBeNull();
    expect(definition?.widgets.some((w) => w.type === 'xlog')).toBe(true);
    await waitFor(() => {
      expect(url()).toMatch(/^\/dashboards\/9c4d0000-0000-4000-8000-000000000009/);
    });
    await waitFor(() => {
      expect(screen.getByTestId('cdash-view')).toHaveAttribute('data-editing', 'true');
    }, FIND);
  });

  it('deletes only after confirmation and says when the owner limit is reached', async () => {
    stub.on('DELETE /api/v1/dashboards/9c4d0000-0000-4000-8000-000000000001', () => noContent());
    stub.on('POST /api/v1/dashboards/9c4d0000-0000-4000-8000-000000000002/duplicate', () =>
      errorBody(409, 'invalid_state', { details: [{ field: 'dashboards', reason: 'too_many' }] }),
    );
    renderList();
    await ready();
    fireEvent.click(within(screen.getByTestId('cdash-mine')).getByTestId('row-actions-more'));
    fireEvent.click(screen.getByTestId('cdash-list-delete'));
    const dialog = await screen.findByTestId('cdash-delete-dialog');
    expect(
      stub.calls('DELETE /api/v1/dashboards/9c4d0000-0000-4000-8000-000000000001'),
    ).toHaveLength(0);
    fireEvent.click(within(dialog).getByTestId('cdash-delete-confirm'));
    await waitFor(() => {
      expect(
        stub.calls('DELETE /api/v1/dashboards/9c4d0000-0000-4000-8000-000000000001'),
      ).toHaveLength(1);
    });

    const shared = screen.getByTestId('cdash-shared');
    fireEvent.click(within(shared).getByTestId('cdash-list-duplicate'));
    expect(await screen.findByTestId('cdash-list-error')).toHaveTextContent('100 dashboards');
    const request = stub.calls(
      'POST /api/v1/dashboards/9c4d0000-0000-4000-8000-000000000002/duplicate',
    )[0];
    expect((request?.body as { title?: string }).title).toBe(`${XSS_TITLE} (copy)`);
  });

  it('shows the empty state with its next action when there is nothing yet', async () => {
    stub.on(LIST, () => envelope([]));
    renderList();
    await ready('empty');
    expect(screen.getByTestId('cdash-mine-empty')).toBeInTheDocument();
    expect(screen.getByTestId('cdash-shared-empty')).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('cdash-empty-new'));
    expect(await screen.findByTestId('cdash-settings-dialog')).toBeInTheDocument();
  });
});
