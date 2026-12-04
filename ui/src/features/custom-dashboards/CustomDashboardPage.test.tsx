// SPDX-License-Identifier: Apache-2.0
//
// A custom dashboard (docs/15 §9.14, F-U15) over the API stub: the widgets of the definition on the
// 12-column grid with their data (number with its threshold state as text, top list merged and
// ranked), every entered or collected string as text (note, titles, service names; T-UI-005), the
// editor's keyboard alternative of drag and resize with its live announcement (T-UI-033), adding a
// widget from the panel, Save with the revision it read, the revision conflict that overwrites
// nothing, read-only dashboards and the not-found state.
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { findInjectedMarkup, xssFired } from '../../components/testing/xssPayloads';

import { parseDefinition } from './definition';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});
const {
  appDashboardBody,
  appsBody,
  DASHBOARD_ID,
  dashboardBody,
  dashboardsApp,
  OTHER,
  serviceStatsBody,
} = await import('./testing/renderDashboards');

export const REQ = { type: 'req', description: 'F-U15' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const GET = `GET /api/v1/dashboards/${DASHBOARD_ID}`;
const PUT = `PUT /api/v1/dashboards/${DASHBOARD_ID}`;

let stub: ApiStub;

function renderDashboard(options: { state?: unknown } = {}) {
  const app = dashboardsApp(`/dashboards/${DASHBOARD_ID}`, options);
  return { ...render(app.element), url: app.url, router: app.router };
}

async function view(): Promise<HTMLElement> {
  // The loading section and the dashboard are different elements: query again every time.
  await waitFor(() => {
    expect(screen.getByTestId('cdash-view')).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return screen.getByTestId('cdash-view');
}

function widget(id: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(`[data-widget-id="${id}"]`);
  if (element === null) {
    throw new Error(`no widget ${id}`);
  }
  return element;
}

beforeEach(() => {
  stub = installApiStub();
  stub.on(GET, () => envelope(dashboardBody()));
  stub.on('GET /api/v1/apps', () => envelope(appsBody()));
  stub.on('GET /api/v1/apps/3/dashboard', () => envelope(appDashboardBody(0.12)));
  stub.on('GET /api/v1/apps/3/services/stats', () => envelope(serviceStatsBody()));
  stub.on('GET /api/v1/apps/3/instances', () => envelope([]));
});

afterEach(() => {
  uninstallApiStub();
});

describe('custom dashboard view (docs/15 §9.14)', () => {
  it('renders the widgets with their data and every string as text (T-UI-005)', async () => {
    renderDashboard();
    await view();
    expect(screen.getByTestId('cdash-view-title')).toHaveTextContent('Payments');
    expect(widget('w1')).toHaveAttribute('data-rect', '0,0,4,1');
    // Number: 12% against warn 5% / critical 10% is critical, said in words too.
    const item = await within(widget('w1')).findByTestId('cdash-number-item', {}, FIND);
    expect(item).toHaveAttribute('data-state', 'critical');
    expect(item).toHaveTextContent('Critical');
    // The figure is a key figure (large), number and unit apart.
    const figure = item.querySelector('.kpi-value');
    expect(figure).toHaveClass('kpi-value--large');
    expect(figure?.querySelector('.kpi-value__unit')).toHaveTextContent('%');
    // View mode names a widget by its title only: the type caption is an editing aid.
    expect(document.querySelector('.cdash-widget__type')).toBeNull();
    // Note and titles: the markup characters are text.
    expect(within(widget('w2')).getByText('<b>runbook</b>')).toBeInTheDocument();
    expect(
      within(widget('w2')).getByText(/<img src=x onerror="window.__xss=1">/),
    ).toBeInTheDocument();
    // Top list: ranked by p95, the collected service name as text.
    const rows = await within(widget('w3')).findAllByTestId('cdash-toplist-row', {}, FIND);
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent('<script>alert(1)</script>/checkout');
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
    // The widgets asked for the variable's application with the global range.
    const stats = stub.calls('GET /api/v1/apps/3/services/stats')[0];
    expect(stats?.query.get('sort')).toBe('p95_ms:desc');
    expect(stats?.query.get('limit')).toBe('5');
    expect(stats?.query.get('from')).not.toBeNull();
  });

  it('sums up the firing alerts beside their list, zero counts without colour', async () => {
    const definition = {
      version: 1,
      variables: { apps: [3], env: null, instance: null },
      widgets: [
        {
          id: 'w9',
          type: 'alerts',
          title: 'Firing alerts',
          x: 0,
          y: 0,
          w: 12,
          h: 2,
          options: {},
        },
      ],
    };
    stub.on(GET, () => envelope(dashboardBody({ definition, widget_count: 1 })));
    const alert = {
      event_id: 'e-1',
      ts: '2026-12-02T00:30:00.000Z',
      state: 'FIRING',
      severity: 'warn',
      app: { id: 3, name: 'payments' },
      env: 'prod',
      target: { type: 'app', id: '3', name: 'payments' },
      rule: { id: 'r-1', name: 'Error rate high', metric: 'error_rate', unit: 'ratio' },
      value: 0.25,
      threshold: 0.05,
      duration_s: 600,
      acked_by: null,
      acked_at: null,
      note: null,
      deeplink: '/apps/3/dashboard?alert=e-1',
    };
    stub.on('GET /api/v1/overview/alerts', () => envelope([alert]));
    renderDashboard();
    await view();
    const summary = await within(widget('w9')).findByTestId('cdash-alerts-summary', {}, FIND);
    expect(within(summary).getByTestId('cdash-alerts-firing')).toHaveTextContent('1');
    expect(summary).toHaveTextContent('firing now');
    // Only the severities that fire are named (round 4).
    expect(within(summary).queryByText('0 critical')).not.toBeInTheDocument();
    expect(within(summary).getByText('1 warning')).toHaveClass('cdash-severity--warn');
    expect(within(widget('w9')).getAllByTestId('cdash-alert-row')).toHaveLength(1);
  });

  it('says what the alert widget shows when nothing is firing, with the next step', async () => {
    const definition = {
      version: 1,
      variables: { apps: [3], env: null, instance: null },
      widgets: [{ id: 'w9', type: 'alerts', x: 0, y: 0, w: 6, h: 1, options: {} }],
    };
    stub.on(GET, () => envelope(dashboardBody({ definition, widget_count: 1 })));
    stub.on('GET /api/v1/overview/alerts', () => envelope([]));
    const { url } = renderDashboard();
    await view();
    const none = await within(widget('w9')).findByTestId('cdash-alerts-none', {}, FIND);
    expect(none).toHaveTextContent('No alerts are firing.');
    fireEvent.click(within(none).getByRole('button', { name: 'Open alert history' }));
    await waitFor(() => {
      expect(url()).toBe('/alerts');
    });
  });

  it('hides editing on a dashboard the user may not change', async () => {
    stub.on(GET, () =>
      envelope(dashboardBody({ can_edit: false, owner_id: OTHER, owner_name: 'bob' })),
    );
    renderDashboard({ state: { edit: true } });
    const page = await view();
    expect(page).toHaveAttribute('data-editing', 'false');
    expect(screen.queryByTestId('cdash-edit')).toBeNull();
    expect(screen.getByTestId('cdash-view-meta')).toHaveTextContent('Only the owner');
    expect(screen.getByTestId('cdash-duplicate')).toBeInTheDocument();
  });

  it('says when the dashboard does not exist or is private to someone else', async () => {
    stub.on(GET, () => errorBody(404, 'not_found'));
    renderDashboard();
    expect(await screen.findByTestId('cdash-not-found', {}, FIND)).toHaveTextContent(
      'This dashboard does not exist.',
    );
  });
});

describe('T-UI-033 custom dashboard editor (docs/15 §9.14)', () => {
  it('moves and resizes a widget with the keyboard, announces it and saves with the revision', async () => {
    let sent: Record<string, unknown> | null = null;
    stub.on(PUT, (request) => {
      sent = request.body as Record<string, unknown>;
      return envelope(
        dashboardBody({ revision: 4, definition: (sent as { definition: unknown }).definition }),
      );
    });
    renderDashboard();
    await view();
    fireEvent.click(screen.getByTestId('cdash-edit'));
    expect(screen.getByTestId('cdash-view')).toHaveAttribute('data-editing', 'true');
    expect(screen.getByTestId('cdash-save')).toBeDisabled();
    expect(within(widget('w1')).getByText('Number')).toHaveClass('cdash-widget__type');

    const grip = within(widget('w2')).getByTestId('cdash-widget-grip');
    grip.focus();
    fireEvent.keyDown(grip, { key: 'ArrowRight' });
    expect(widget('w2')).toHaveAttribute('data-rect', '5,0,4,1');
    expect(screen.getByTestId('cdash-announcer')).toHaveTextContent(
      '<b>runbook</b> moved to column 6, row 1.',
    );
    fireEvent.keyDown(grip, { key: 'ArrowDown', shiftKey: true });
    expect(widget('w2')).toHaveAttribute('data-rect', '5,0,4,2');
    // w2 now reaches row 1, where w3 (columns 0-5) starts: w3 is pushed below it.
    expect(widget('w3')).toHaveAttribute('data-rect', '0,2,6,2');
    expect(screen.getByTestId('cdash-announcer')).toHaveTextContent(
      '4 columns wide and 2 rows high',
    );

    fireEvent.click(screen.getByTestId('cdash-save'));
    await waitFor(() => {
      expect(sent).not.toBeNull();
    });
    const body = sent as unknown as { revision: number; definition: unknown; title: string };
    expect(body.revision).toBe(3);
    expect(body.title).toBe('Payments');
    const saved = parseDefinition(body.definition);
    expect(saved?.widgets.find((w) => w.id === 'w2')).toMatchObject({ x: 5, y: 0, w: 4, h: 2 });
    expect(saved?.widgets.find((w) => w.id === 'w3')).toMatchObject({ x: 0, y: 2 });
    await waitFor(() => {
      expect(screen.getByTestId('cdash-view')).toHaveAttribute('data-editing', 'false');
    });
    expect(screen.getByTestId('cdash-announcer')).toHaveTextContent('Dashboard saved.');
  });

  it('removes a widget with Delete and adds a note from the panel in the first free slot', async () => {
    renderDashboard({ state: { edit: true } });
    await view();
    expect(screen.getByTestId('cdash-view')).toHaveAttribute('data-editing', 'true');
    const grip = within(widget('w1')).getByTestId('cdash-widget-grip');
    fireEvent.keyDown(grip, { key: 'Delete' });
    expect(document.querySelector('[data-widget-id="w1"]')).toBeNull();
    expect(screen.getByTestId('cdash-announcer')).toHaveTextContent('Error rate removed.');

    const panel = screen.getByTestId('cdash-panel');
    fireEvent.click(within(panel).getByTestId('cdash-type-note'));
    fireEvent.change(within(panel).getByTestId('cdash-panel-title'), {
      target: { value: 'On call' },
    });
    fireEvent.change(within(panel).getByTestId('cdash-panel-text'), {
      target: { value: 'Ring <ops> first' },
    });
    fireEvent.click(within(panel).getByTestId('cdash-panel-add'));
    const added = document.querySelector<HTMLElement>(
      '[data-widget-type="note"][data-widget-id="w4"]',
    );
    expect(added).not.toBeNull();
    expect(added).toHaveAttribute('data-rect', '0,0,4,1');
    expect(within(added as HTMLElement).getByText('Ring <ops> first')).toBeInTheDocument();
    expect(screen.getByTestId('cdash-save')).toBeEnabled();
  });

  it('keeps the edits and offers a reload when another editor saved first', async () => {
    stub.on(PUT, () =>
      errorBody(409, 'invalid_state', { details: [{ field: 'revision', reason: 'conflict' }] }),
    );
    renderDashboard({ state: { edit: true } });
    await view();
    const grip = within(widget('w3')).getByTestId('cdash-widget-grip');
    fireEvent.keyDown(grip, { key: 'ArrowRight' });
    fireEvent.click(screen.getByTestId('cdash-save'));
    expect(await screen.findByTestId('cdash-conflict', {}, FIND)).toHaveTextContent(
      'Someone else saved this dashboard',
    );
    // Nothing was overwritten and the draft stays on screen.
    expect(screen.getByTestId('cdash-view')).toHaveAttribute('data-editing', 'true');
    expect(widget('w3')).toHaveAttribute('data-rect', '1,1,6,2');
    const reads = stub.calls(GET).length;
    await act(async () => {
      fireEvent.click(within(screen.getByTestId('cdash-conflict')).getByRole('button'));
      await Promise.resolve();
    });
    await waitFor(() => {
      expect(stub.calls(GET).length).toBeGreaterThan(reads);
    });
    expect(screen.getByTestId('cdash-view')).toHaveAttribute('data-editing', 'false');
  });

  it('asks before leaving with unsaved changes', async () => {
    const { router } = renderDashboard({ state: { edit: true } });
    await view();
    fireEvent.keyDown(within(widget('w1')).getByTestId('cdash-widget-grip'), { key: 'ArrowDown' });
    await act(async () => {
      await router.navigate('/dashboards');
    });
    const dialog = await screen.findByTestId('cdash-unsaved-dialog');
    expect(router.state.location.pathname).toBe(`/dashboards/${DASHBOARD_ID}`);
    fireEvent.click(within(dialog).getByTestId('cdash-unsaved-leave'));
    await waitFor(() => {
      expect(router.state.location.pathname).toBe('/dashboards');
    });
  });
});
