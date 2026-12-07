// SPDX-License-Identifier: Apache-2.0
//
// Outage preparedness on the alert history `/alerts` (ADR-0010 C-285 (2) to (6)): the link of a
// notification (`action=ack`) opens the acknowledgement dialog once and the expiry is sent; the
// "firing for longer than" filter; bulk acknowledgement of the selected alerts with per-item
// results; taking an acknowledgement back; the maintenance hold and acknowledgement expiry of a
// row; the automatic evidence dialog; the health tab with its fix links; names as text.
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import type { AlertEventItem, AlertHealthFinding } from '../../../api/alerts';
import { untrusted } from '../../../api/untrusted';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { resetWrittenUrls } from '../../../state/useUrlState';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S26' };

const FIND = { timeout: 5000 };
const RANGE = 'from=2026-11-23T00:00:00.000Z&to=2026-11-23T01:00:00.000Z';
const E1 = '6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a41';
const E2 = '6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a42';

let stub: ApiStub;

function active(id: string, overrides: Partial<AlertEventItem> = {}): AlertEventItem {
  return {
    event_id: id,
    ts: '2026-11-23T00:30:00.000Z',
    state: 'FIRING',
    severity: 'critical',
    app: { id: 1, name: untrusted('order-api') },
    env: untrusted('prod'),
    target: { type: 'instance', id: '42', name: untrusted('web-1') },
    rule: {
      id: '0b6f2f8e-3f0e-4c1a-9a43-2d7b51c0e9aa',
      name: untrusted('Error rate high'),
      metric: 'error_rate',
      unit: 'ratio',
    },
    value: 0.25,
    threshold: 0.05,
    duration_s: 600,
    acked_by: null,
    acked_at: null,
    note: null,
    deeplink: `/apps/1/dashboard?alert=${id}`,
    ack_expires_at: null,
    held_by_maintenance: null,
    group: null,
    ...overrides,
  };
}

function answer(): void {
  stub.on('GET /api/v1/alerts/events', () => envelope([], { next_cursor: null }));
  stub.on('GET /api/v1/overview/alerts', () => envelope(items));
  stub.on('GET /api/v1/alerts/channels', () => envelope([]));
  stub.on('GET /api/v1/alerts/rules', () => envelope([]));
  stub.on('GET /api/v1/alerts/mutes', () => envelope([]));
  stub.on('GET /api/v1/alerts/stats', () => envelope([]));
  stub.on('GET /api/v1/alerts/health', () =>
    envelope({
      findings,
      critical: findings.filter((f) => f.severity === 'critical').length,
      warn: findings.filter((f) => f.severity === 'warn').length,
      info: findings.filter((f) => f.severity === 'info').length,
    }),
  );
}

let items: AlertEventItem[] = [];
let findings: AlertHealthFinding[] = [];

async function open(query: string, roles: string[] = ['operator']) {
  signedIn(stub, { roles });
  answer();
  const app = renderApp(`/alerts?${query}`);
  const page = await screen.findByTestId('alerts-history', {}, FIND);
  await waitFor(() => {
    expect(['ready', 'empty', 'error']).toContain(page.getAttribute('data-state'));
  }, FIND);
  return { app, page };
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  resetWrittenUrls();
  stub = installApiStub();
  items = [];
  findings = [];
});

afterEach(() => {
  uninstallApiStub();
});

describe('alert history: outage preparedness (ADR-0010 C-285)', () => {
  it('T-UI-100a action=ack opens the acknowledgement dialog of the alert once and sends the chosen expiry', async () => {
    items = [active(E1)];
    stub.on(`POST /api/v1/alerts/events/${E1}/ack`, () =>
      envelope({
        event_id: E1,
        state: 'ACKED',
        acked_by: untrusted('ops'),
        acked_at: '2026-11-23T00:31:00.000Z',
        note: null,
        expires_at: '2026-11-23T04:31:00.000Z',
      }),
    );
    const { app } = await open(`${RANGE}&alert=${E1}&action=ack`);
    const dialog = await screen.findByTestId('alerts-ack-modal', {}, FIND);
    fireEvent.change(within(dialog).getByTestId('alerts-ack-expiry'), { target: { value: '4' } });
    fireEvent.click(within(dialog).getByTestId('alerts-ack-submit'));
    await waitFor(() => {
      expect(stub.calls(`POST /api/v1/alerts/events/${E1}/ack`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`POST /api/v1/alerts/events/${E1}/ack`)[0]?.body).toEqual({
      expires_in_hours: 4,
    });
    await waitFor(() => {
      expect(screen.queryByTestId('alerts-ack-modal')).toBeNull();
    }, FIND);
    expect(app.url()).not.toContain('action=ack');
  });

  it('T-UI-100b a viewer following action=ack gets no dialog', async () => {
    items = [active(E1)];
    await open(`${RANGE}&alert=${E1}&action=ack`, ['viewer']);
    await new Promise((r) => setTimeout(r, 200));
    expect(screen.queryByTestId('alerts-ack-modal')).toBeNull();
    expect(screen.queryByTestId('alerts-bulk-actions')).toBeNull();
  });

  it('T-UI-101a the firing-for filter keeps the alerts firing longer than the choice', async () => {
    items = [active(E1, { duration_s: 600 }), active(E2, { duration_s: 7_200 })];
    await open(RANGE);
    await waitFor(() => {
      expect(screen.getAllByTestId('alerts-pinned-row')).toHaveLength(2);
    }, FIND);
    fireEvent.click(screen.getByTestId('alerts-firing-for-1h'));
    await waitFor(() => {
      expect(screen.getAllByTestId('alerts-pinned-row').map((r) => r.dataset.eventId)).toEqual([
        E2,
      ]);
    }, FIND);
  });

  it('T-UI-101b bulk acknowledgement sends the selected ids and shows the per-item results', async () => {
    items = [active(E1), active(E2)];
    stub.on('POST /api/v1/alerts/events/bulk-ack', () =>
      envelope({
        items: [
          { event_id: E1, result: 'acked', mute_id: null },
          { event_id: E2, result: 'not_firing', mute_id: null },
        ],
      }),
    );
    await open(RANGE);
    await waitFor(() => {
      expect(screen.getAllByTestId('alerts-pinned-select')).toHaveLength(2);
    }, FIND);
    fireEvent.click(screen.getByTestId('alerts-bulk-select-all'));
    expect(screen.getByTestId('alerts-bulk-count').textContent).toContain('2');
    fireEvent.click(screen.getByTestId('alerts-bulk-ack'));
    const dialog = await screen.findByTestId('alerts-bulk-modal', {}, FIND);
    fireEvent.click(within(dialog).getByTestId('alerts-bulk-submit'));
    const result = await screen.findByTestId('alerts-bulk-result', {}, FIND);
    expect(stub.calls('POST /api/v1/alerts/events/bulk-ack')[0]?.body).toEqual({
      event_ids: [E1, E2],
    });
    expect(result.querySelector('[data-result="acked"]')).not.toBeNull();
    expect(result.querySelector('[data-result="not_firing"]')).not.toBeNull();
  });

  it('T-UI-101c an ACKED row shows its expiry and can be taken back; a held row names its maintenance window', async () => {
    items = [
      active(E1, {
        state: 'ACKED',
        acked_by: untrusted('kim'),
        acked_at: '2026-11-23T00:35:00.000Z',
        ack_expires_at: '2026-11-23T01:35:00.000Z',
      }),
      active(E2, {
        held_by_maintenance: { id: 'w-1', name: untrusted(XSS_PAYLOADS[0] ?? '<b>x</b>') },
      }),
    ];
    stub.on(`POST /api/v1/alerts/events/${E1}/unack`, () =>
      envelope({ event_id: E1, state: 'FIRING' }),
    );
    await open(RANGE);
    expect(await screen.findByTestId('alerts-pinned-ack-expires', {}, FIND)).toBeTruthy();
    const held = screen.getByTestId('alerts-pinned-maintenance');
    expect(findInjectedMarkup(held)).toEqual([]);
    fireEvent.click(screen.getByTestId('alerts-pinned-unack'));
    await waitFor(() => {
      expect(stub.calls(`POST /api/v1/alerts/events/${E1}/unack`)).toHaveLength(1);
    }, FIND);
  });

  it('T-UI-102a the evidence dialog lists the captures with a link to the dump viewer and the skip reasons', async () => {
    items = [active(E1)];
    stub.on(`GET /api/v1/alerts/events/${E1}/captures`, () =>
      envelope([
        {
          capture_id: 'c-1',
          kind: 'thread_dump',
          instance_id: 42,
          instance_name: untrusted('web-1'),
          command_id: '1b6f2f8e-3f0e-4c1a-9a43-2d7b51c0e9ab',
          command_status: 'done',
          skip_reason: null,
          created_at: '2026-11-23T00:30:05.000Z',
        },
        {
          capture_id: 'c-2',
          kind: 'thread_dump',
          instance_id: 43,
          instance_name: untrusted('web-2'),
          command_id: null,
          command_status: null,
          skip_reason: 'server_cap',
          created_at: '2026-11-23T00:30:05.000Z',
        },
      ]),
    );
    await open(RANGE);
    fireEvent.click(await screen.findByTestId('alerts-pinned-evidence', {}, FIND));
    const dialog = await screen.findByTestId('alerts-captures-modal', {}, FIND);
    await waitFor(() => {
      expect(within(dialog).getAllByTestId('alerts-capture')).toHaveLength(2);
    }, FIND);
    expect(within(dialog).getAllByTestId('alerts-capture-open')).toHaveLength(1);
    expect(dialog.querySelector('[data-skip="server_cap"]')).not.toBeNull();
  });

  it('T-UI-103a the health tab lists the findings with their fix links, most severe first', async () => {
    items = [];
    findings = [
      {
        kind: 'channel_failing',
        severity: 'critical',
        target_type: 'channel',
        target_id: 'ch-1',
        target_name: untrusted('ops-hook'),
        app_id: null,
        link: '/alerts/channels?channel=ch-1',
      },
      {
        kind: 'app_no_rules',
        severity: 'warn',
        target_type: 'app',
        target_id: '2',
        target_name: untrusted('billing'),
        app_id: 2,
        link: '/alerts/rules?app=2',
      },
    ];
    const { app } = await open(`${RANGE}&tab=health`);
    const card = await screen.findByTestId('alerts-health', {}, FIND);
    await waitFor(() => {
      expect(card.querySelectorAll('[data-kind]')).toHaveLength(2);
    }, FIND);
    const kinds = [...card.querySelectorAll<HTMLElement>('[data-kind]')].map((r) => r.dataset.kind);
    expect(kinds).toEqual(['channel_failing', 'app_no_rules']);
    fireEvent.click(within(card).getAllByTestId('alerts-health-fix')[1] as HTMLElement);
    await waitFor(() => {
      expect(app.url().split('?')[0]).toBe('/alerts/rules');
    }, FIND);
  });
});
