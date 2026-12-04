// SPDX-License-Identifier: Apache-2.0
//
// The rule list (05 §2.4, docs/15 §9.9) under its route with the URL schema, over the API stub:
// the columns (application and environment, metric, thresholds in the metric's unit, channels by
// name, state, last change), the application and state filters as server parameters, clone to
// another application (request body), disable distinct from delete (confirmation), "create from
// template" opening the editor with the drawer, collected names as text (T-UI-005), a missing
// threshold apart from 0 (T-UI-007) and the empty state with its next action.
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { untrusted } from '../../../api/untrusted';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';

import { channelBody, RULE_ID, ruleBody, stubReads } from './testing/fixtures';

await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});
const { rulesApp } = await import('./testing/renderRules');

function renderRules(path: string, options: Parameters<typeof rulesApp>[1] = {}) {
  const app = rulesApp(path, options);
  return { ...render(app.element), router: app.router, url: app.url };
}

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U09' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/alerts/rules';
const SERVER_RULE = '9c4d0000-0000-4000-8000-0000000000bb';

let stub: ApiStub;

/** A rule row: every group card has its own table with the id `alert-rules`. */
function row(ruleId: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(
    `[data-table-id="alert-rules"] [data-row-key="${ruleId}"]`,
  );
  if (element === null) {
    throw new Error(`no row ${ruleId}`);
  }
  return element;
}

function cell(ruleId: string, column: string): HTMLElement {
  const element = row(ruleId).querySelector<HTMLElement>(`[data-column="${column}"]`);
  if (element === null) {
    throw new Error(`no cell ${ruleId}/${column}`);
  }
  return element;
}

async function ready(state = 'ready'): Promise<HTMLElement> {
  const page = await screen.findByTestId('alert-rules', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', state);
  }, FIND);
  return page;
}

/** The group card that holds a rule's row. */
function groupOf(ruleId: string): HTMLElement {
  const group = row(ruleId).closest<HTMLElement>('[data-testid="alert-rule-group"]');
  if (group === null) {
    throw new Error(`no group around ${ruleId}`);
  }
  return group;
}

/** Opens a row's "⋯" menu and returns the menu item with that test id. */
function rowAction(ruleId: string, testId: string): HTMLElement {
  fireEvent.click(within(row(ruleId)).getByTestId('row-actions-more'));
  return within(screen.getByTestId('row-actions-menu')).getByTestId(testId);
}

function lastQuery(): Record<string, string> {
  return Object.fromEntries(stub.calls(LIST).at(-1)?.query.entries() ?? []);
}

beforeEach(() => {
  stub = installApiStub();
  stubReads(stub, [
    ruleBody(),
    ruleBody({
      rule_id: SERVER_RULE,
      name: untrusted('Collector certificate'),
      enabled: false,
      target: { app_id: null, env: null, type: 'server', ids: [] },
      metric: 'argos_server_tls_cert_expiry_days',
      condition: { operator: '<', warn: 30, critical: null },
      channels: { warn: [], critical: [] },
    }),
  ]);
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

describe('rule list (05 §2.4)', () => {
  it('lists every rule with its application, metric, thresholds in unit, channels and state', async () => {
    renderRules('/alerts/rules');
    await ready();
    // One card per application and environment, the server's own rules last.
    await waitFor(() => {
      expect(within(groupOf(RULE_ID)).getByTestId('alert-rule-group-toggle')).toHaveTextContent(
        'order-api',
      );
    }, FIND);
    const groups = screen.getAllByTestId('alert-rule-group');
    expect(groups).toHaveLength(2);
    expect(groups[1]).toBe(groupOf(SERVER_RULE));
    const toggle = within(groupOf(RULE_ID)).getByTestId('alert-rule-group-toggle');
    expect(toggle).toHaveTextContent('prod');
    // A short list opens every group.
    expect(toggle).toHaveAttribute('aria-expanded', 'true');
    expect(within(groupOf(RULE_ID)).getByText('1 rule')).toBeInTheDocument();
    expect(cell(RULE_ID, 'metric')).toHaveTextContent('Error rate');
    const thresholds = within(cell(RULE_ID, 'thresholds')).getByTestId('alert-rule-thresholds');
    expect(thresholds).toHaveAttribute('data-warn', '>5%');
    expect(thresholds).toHaveAttribute('data-critical', '>10%');
    expect(thresholds).toHaveTextContent('Warn>5%·Crit>10%');
    await waitFor(() => {
      expect(cell(RULE_ID, 'channels')).toHaveTextContent('ops-webhook');
    }, FIND);
    expect(cell(RULE_ID, 'enabled')).toHaveTextContent('Enabled');
    expect(cell(RULE_ID, 'evaluation_unit')).toHaveTextContent('Application');
    // The server's own rule: no application, days as a duration, a missing critical threshold as
    // the dash (T-UI-007), disabled, no clone action.
    expect(within(groupOf(SERVER_RULE)).getByTestId('alert-rule-group-toggle')).toHaveTextContent(
      'Argos server',
    );
    const serverThresholds = within(cell(SERVER_RULE, 'thresholds')).getByTestId(
      'alert-rule-thresholds',
    );
    expect(serverThresholds).toHaveAttribute('data-warn', '<30d');
    expect(serverThresholds).toHaveAttribute('data-critical', '—');
    expect(cell(SERVER_RULE, 'enabled')).toHaveTextContent('Disabled');
    // A rule without a channel shows a muted dash (named for assistive technology), its group
    // counts it and the notice above the list says it once.
    expect(
      within(cell(SERVER_RULE, 'channels')).getByTestId('alert-rule-no-channel'),
    ).toHaveTextContent('No channel');
    expect(
      within(groupOf(SERVER_RULE)).getByTestId('alert-rule-group-no-channel'),
    ).toHaveTextContent('1 without a channel');
    expect(within(cell(RULE_ID, 'channels')).queryByTestId('alert-rule-no-channel')).toBeNull();
    expect(screen.getByTestId('alert-rules-no-channel-notice')).toHaveTextContent(
      '1 rule has no notification channel',
    );
    fireEvent.click(within(row(SERVER_RULE)).getByTestId('row-actions-more'));
    expect(
      within(screen.getByTestId('row-actions-menu')).queryByTestId('alert-rule-clone'),
    ).toBeNull();
    fireEvent.keyDown(screen.getByTestId('row-actions-menu'), { key: 'Escape' });
    expect(within(cell(RULE_ID, 'name')).getByRole('link')).toHaveAttribute(
      'href',
      `/alerts/rules/${RULE_ID}`,
    );
  });

  it('sends the application and state filters to the server', async () => {
    const view = renderRules('/alerts/rules?app=1');
    await ready();
    expect(lastQuery()).toEqual({ app: '1' });
    fireEvent.click(screen.getByTestId('alert-rules-filter-enabled-disabled'));
    await waitFor(() => {
      expect(lastQuery()).toEqual({ app: '1', enabled: 'false' });
    }, FIND);
    expect(view.url()).toContain('enabled=disabled');
    // "All applications" in the application select clears the application filter.
    fireEvent.mouseDown(within(screen.getByTestId('alert-rules-filter-app')).getByRole('combobox'));
    fireEvent.click(await screen.findByTestId('app-select-option-all', {}, FIND));
    await waitFor(() => {
      expect(lastQuery()).toEqual({ enabled: 'false' });
    }, FIND);
  });

  it('clones a rule to another application with the chosen application in the body', async () => {
    stub.on(`POST /api/v1/alerts/rules/${RULE_ID}/clone`, () =>
      envelope(ruleBody({ rule_id: 'clone-1' }), {}, 201),
    );
    renderRules('/alerts/rules');
    await ready();
    fireEvent.click(rowAction(RULE_ID, 'alert-rule-clone'));
    const dialog = await screen.findByTestId('alert-rule-clone-modal', {}, FIND);
    expect(within(dialog).getByTestId('alert-rule-clone-submit')).toBeDisabled();
    const select = within(within(dialog).getByTestId('alert-rule-clone-app')).getByRole('combobox');
    fireEvent.mouseDown(select);
    fireEvent.click(await screen.findByTestId('app-select-option-2', {}, FIND));
    fireEvent.click(within(dialog).getByTestId('alert-rule-clone-submit'));
    await waitFor(() => {
      expect(stub.calls(`POST /api/v1/alerts/rules/${RULE_ID}/clone`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`POST /api/v1/alerts/rules/${RULE_ID}/clone`)[0]?.body).toEqual({ app: 2 });
    await waitFor(() => {
      expect(screen.queryByTestId('alert-rule-clone-modal')).toBeNull();
    }, FIND);
  });

  it('disables a rule (it stays in the list) and deletes only after the confirmation', async () => {
    stub.on(`POST /api/v1/alerts/rules/${RULE_ID}/disable`, () => noContent());
    stub.on(`DELETE /api/v1/alerts/rules/${RULE_ID}`, () => noContent());
    renderRules('/alerts/rules');
    await ready();
    fireEvent.click(rowAction(RULE_ID, 'alert-rule-toggle'));
    await waitFor(() => {
      expect(stub.calls(`POST /api/v1/alerts/rules/${RULE_ID}/disable`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`DELETE /api/v1/alerts/rules/${RULE_ID}`)).toHaveLength(0);
    // The list is asked again after the change.
    await waitFor(() => {
      expect(stub.calls(LIST).length).toBeGreaterThan(1);
    }, FIND);
    fireEvent.click(rowAction(RULE_ID, 'alert-rule-delete'));
    const confirm = await screen.findByTestId('alert-rule-delete-confirm', {}, FIND);
    expect(confirm).toHaveTextContent('Error rate high');
    expect(stub.calls(`DELETE /api/v1/alerts/rules/${RULE_ID}`)).toHaveLength(0);
    fireEvent.click(within(confirm).getByTestId('alert-rule-delete-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/alerts/rules/${RULE_ID}`)).toHaveLength(1);
    }, FIND);
  });

  it('puts the groups with a firing rule first and open, and folds a long list', async () => {
    const many = Array.from({ length: 40 }, (_, index) =>
      ruleBody({
        rule_id: `rule-${String(index)}`,
        name: untrusted(`Rule ${String(index)}`),
        // Four groups: order-api and billing, each in prod and stage.
        target: {
          app_id: index % 4 < 2 ? 1 : 2,
          env: untrusted(index % 2 === 0 ? 'prod' : 'stage'),
          type: 'app',
          ids: [],
        },
      }),
    );
    stub.on(LIST, () => envelope(many));
    stub.on('GET /api/v1/overview/alerts', () =>
      envelope([
        {
          event_id: 'e-1',
          ts: '2026-11-23T00:30:00.000Z',
          state: 'FIRING',
          severity: 'critical',
          app: { id: 2, name: untrusted('billing') },
          env: untrusted('stage'),
          target: { type: 'app', id: '2', name: untrusted('billing') },
          rule: { id: 'rule-3', name: untrusted('Rule 3'), metric: 'error_rate', unit: 'ratio' },
          value: 0.25,
          threshold: 0.05,
          duration_s: 600,
          acked_by: null,
          acked_at: null,
          note: null,
          deeplink: '/apps/2/dashboard?alert=e-1',
        },
      ]),
    );
    renderRules('/alerts/rules');
    await ready();
    await waitFor(() => {
      expect(screen.getAllByTestId('alert-rule-group-firing')).toHaveLength(1);
    }, FIND);
    const [first, second] = screen.getAllByTestId('alert-rule-group');
    if (first === undefined || second === undefined) {
      throw new Error('two groups expected');
    }
    // billing stage (firing) first and open; billing prod next, folded (40 rules in 4 groups).
    expect(within(first).getByTestId('alert-rule-group-toggle')).toHaveTextContent('billing');
    expect(within(first).getByTestId('alert-rule-group-firing')).toHaveTextContent('1 firing');
    expect(within(first).getByTestId('alert-rule-group-toggle')).toHaveAttribute(
      'aria-expanded',
      'true',
    );
    expect(within(row('rule-3')).getByTestId('alert-rule-firing')).toHaveTextContent('Firing');
    const folded = within(second).getByTestId('alert-rule-group-toggle');
    expect(folded).toHaveAttribute('aria-expanded', 'false');
    expect(within(second).getByTestId('alert-rule-group-toggle')).toHaveTextContent('billing');
    expect(second.querySelector('[data-row-key="rule-2"]')).toBeNull();
    fireEvent.click(folded);
    expect(folded).toHaveAttribute('aria-expanded', 'true');
    expect(row('rule-2')).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('alert-rules-expand-all'));
    for (const toggle of screen.getAllByTestId('alert-rule-group-toggle')) {
      expect(toggle).toHaveAttribute('aria-expanded', 'true');
    }
    expect(screen.getByTestId('alert-rules-expand-all')).toHaveTextContent('Collapse all');
  });

  it('opens the editor with the template drawer from "Create from template"', async () => {
    const view = renderRules('/alerts/rules?app=1');
    await ready();
    fireEvent.click(screen.getByTestId('alert-rule-from-template'));
    await waitFor(() => {
      expect(view.url()).toBe('/alerts/rules/new?app=1');
    }, FIND);
    expect(await screen.findByTestId('alert-rule-template-drawer', {}, FIND)).toBeInTheDocument();
  });

  it('shows the empty state with the template action', async () => {
    stub.on(LIST, () => envelope([]));
    renderRules('/alerts/rules');
    await ready('empty');
    expect(screen.getByTestId('alert-rules-empty-template')).toBeInTheDocument();
  });

  it('T-UI-005 renders rule and channel names as text', async () => {
    const payload = XSS_PAYLOADS[1] ?? '"><svg onload=window.__xss=1>';
    stub.on(LIST, () => envelope([ruleBody({ name: untrusted(payload) })]));
    stub.on('GET /api/v1/alerts/channels', () =>
      envelope([channelBody({ name: untrusted(payload) })]),
    );
    const { container } = renderRules('/alerts/rules');
    await ready();
    expect(cell(RULE_ID, 'name')).toHaveTextContent(payload);
    await waitFor(() => {
      expect(cell(RULE_ID, 'channels')).toHaveTextContent(payload);
    }, FIND);
    expect(findInjectedMarkup(container)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
