// SPDX-License-Identifier: Apache-2.0
//
// T-UI-112: one incident /incidents/:incidentId (docs/15 §9.20, ADR-0010 C-285 (8)) over the API
// stub: the header with the operator's controls (status, severity, take command) sending PATCH,
// none of them for a viewer; the 7-day reopening window; the timeline with its type filter, notes
// with their line breaks and the note form; linked alerts with detach; what changed nearest first;
// the postmortem draft into the editor, save and the Markdown download link; the not-found state.
// Requirements (test/README.md §5): { type: 'req', description: 'SEC-60' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { useAuthStore } from '../../state/authStore';

import {
  EVENT_ID,
  entryBody,
  incidentBody,
  incidentsApp,
  INCIDENT_ID,
  OTHER_ID,
  signIn,
  USER_ID,
} from './testing/renderIncidents';

export const REQ = { type: 'req', description: 'SEC-60' };

const FIND = { timeout: 5000 };
const PATH = `/incidents/${INCIDENT_ID}`;
const BASE = `/api/v1/incidents/${INCIDENT_ID}`;

let stub: ApiStub;
let incident: Record<string, unknown>;

beforeEach(() => {
  stub = installApiStub();
  signIn('operator');
  incident = incidentBody();
  stub.on(`GET ${BASE}`, () => envelope(incident));
  stub.on('GET /api/v1/incidents/commanders', () =>
    envelope([
      { id: USER_ID, name: 'alice' },
      { id: OTHER_ID, name: 'bob' },
    ]),
  );
  stub.on(`GET ${BASE}/timeline`, () =>
    envelope([
      entryBody(),
      entryBody({
        entry_id: 'a1',
        ts: '2026-12-06T01:01:00Z',
        type: 'alert',
        kind: 'firing',
        author_id: null,
        actor: null,
        app_id: 3,
        app_name: 'shop',
        rule_name: 'Error <i>rate</i>',
        severity: 'critical',
        to_state: 'FIRING',
        detail: {},
      }),
      entryBody({
        entry_id: 'n1',
        ts: '2026-12-06T01:02:00Z',
        type: 'note',
        kind: 'note',
        text: 'Rolled back\n<script>x</script>',
        detail: {},
      }),
      entryBody({
        entry_id: 'n2',
        ts: '2026-12-06T01:03:00Z',
        type: 'note',
        kind: 'note',
        text: 'by bob',
        author_id: OTHER_ID,
        actor: 'bob',
        detail: {},
      }),
      entryBody({
        entry_id: 'c1',
        ts: '2026-12-06T01:04:00Z',
        type: 'command',
        kind: 'thread_dump',
        author_id: null,
        actor: null,
        status: 'DONE',
        detail: {},
      }),
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
});

describe('T-UI-112 one incident', () => {
  it('shows the header and sends the status, severity and commander changes', async () => {
    stub.on(`PATCH ${BASE}`, (req) => {
      incident = { ...incident, ...(req.body as Record<string, unknown>) };
      return envelope(incident);
    });
    render(incidentsApp(PATH).element);
    const page = await screen.findByTestId('incident-page', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveTextContent('INC-12');
    }, FIND);
    expect(page).toHaveTextContent('Checkout <b>fails</b>');
    expect(page.querySelector('h1 b, h2 b')).toBeNull();
    expect(screen.getByTestId('incident-impact')).toHaveTextContent('Payments fail for some users');
    expect(screen.getByTestId('incident-apps')).toHaveTextContent('+1 restricted');
    fireEvent.click(screen.getByTestId('incident-status-stable'));
    await waitFor(() => {
      expect(stub.calls(`PATCH ${BASE}`)[0]?.body).toEqual({ status: 'stable' });
    }, FIND);
    await waitFor(() => {
      expect(screen.getByTestId('incident-page')).toHaveAttribute('data-status', 'stable');
    }, FIND);
    expect(screen.getByTestId('incident-status-active')).toHaveTextContent('Back to active');
    expect(screen.queryByTestId('incident-take-command')).toBeNull();
  });

  it('gives a viewer no controls, and an expired reopening window says so', async () => {
    signIn('viewer');
    incident = incidentBody({
      status: 'resolved',
      resolved_at: '2026-11-20T01:00:00Z',
      reopen_until: '2026-11-27T01:00:00Z',
      commander_id: OTHER_ID,
      commander_name: 'bob',
    });
    render(incidentsApp(PATH).element);
    await screen.findByTestId('incident-summary', {}, FIND);
    expect(screen.queryByTestId('incident-severity-select')).toBeNull();
    expect(screen.queryByTestId('incident-status-reopen')).toBeNull();
    expect(screen.queryByTestId('incident-edit')).toBeNull();
    expect(screen.queryByTestId('incident-delete')).toBeNull();
    expect(screen.queryByTestId('incident-note-form')).toBeNull();
    expect(screen.getByTestId('incident-reopen-until')).toHaveTextContent(
      'The 7-day reopening window has passed.',
    );
  });

  it('lets an operator take command and reopen within the window', async () => {
    incident = incidentBody({
      status: 'resolved',
      resolved_at: new Date(Date.now() - 86_400_000).toISOString(),
      reopen_until: new Date(Date.now() + 6 * 86_400_000).toISOString(),
      commander_id: OTHER_ID,
      commander_name: 'bob',
    });
    stub.on(`PATCH ${BASE}`, (req) => envelope({ ...incident, ...(req.body as object) }));
    render(incidentsApp(PATH).element);
    fireEvent.click(await screen.findByTestId('incident-take-command', {}, FIND));
    await waitFor(() => {
      expect(stub.calls(`PATCH ${BASE}`)[0]?.body).toEqual({ commander_id: USER_ID });
    }, FIND);
    fireEvent.click(screen.getByTestId('incident-status-reopen'));
    await waitFor(() => {
      expect(stub.calls(`PATCH ${BASE}`)[1]?.body).toEqual({ status: 'active' });
    }, FIND);
  });

  it('explains a refused reopening', async () => {
    incident = incidentBody({
      status: 'resolved',
      resolved_at: new Date(Date.now() - 86_400_000).toISOString(),
      reopen_until: new Date(Date.now() + 86_400_000).toISOString(),
    });
    stub.on(`PATCH ${BASE}`, () =>
      errorBody(409, 'invalid_state', {
        details: [{ field: 'status', reason: 'reopen_window_passed' }],
      }),
    );
    render(incidentsApp(PATH).element);
    fireEvent.click(await screen.findByTestId('incident-status-reopen', {}, FIND));
    expect(await screen.findByTestId('incident-change-error', {}, FIND)).toHaveTextContent(
      'The 7-day reopening window has passed.',
    );
  });

  it('merges the timeline, filters it by type and keeps note text as text', async () => {
    render(incidentsApp(PATH).element);
    const timeline = await screen.findByTestId('incident-timeline-list', {}, FIND);
    const entries = within(timeline).getAllByTestId('incident-timeline-entry');
    expect(entries.map((e) => e.getAttribute('data-type'))).toEqual([
      'incident',
      'alert',
      'note',
      'note',
      'command',
    ]);
    expect(entries[0]).toHaveTextContent('Declared as SEV2');
    expect(entries[1]).toHaveTextContent('Error <i>rate</i>');
    expect(timeline.querySelector('i, script')).toBeNull();
    const note = within(entries[2] as HTMLElement).getByTestId('incident-note-text');
    expect(note.textContent).toBe('Rolled back\n<script>x</script>');
    expect(within(entries[2] as HTMLElement).getByTestId('incident-note-delete')).toBeTruthy();
    expect(within(entries[3] as HTMLElement).queryByTestId('incident-note-delete')).toBeNull();
    expect(entries[4]).toHaveTextContent('Command thread_dump (DONE)');
    fireEvent.click(screen.getByTestId('incident-timeline-type-note'));
    await waitFor(() => {
      expect(within(timeline).getAllByTestId('incident-timeline-entry')).toHaveLength(2);
    }, FIND);
    expect(screen.getByTestId('incident-timeline-type-note')).toHaveAttribute(
      'aria-pressed',
      'true',
    );
  });

  it('adds a note', async () => {
    stub.on(`POST ${BASE}/notes`, () =>
      envelope(
        entryBody({ entry_id: 'n9', type: 'note', kind: 'note', text: 'Pool raised' }),
        {},
        201,
      ),
    );
    render(incidentsApp(PATH).element);
    const input = await screen.findByTestId('incident-note-text-input', {}, FIND);
    expect(screen.getByTestId('incident-note-submit')).toBeDisabled();
    fireEvent.change(input, { target: { value: 'Pool raised\nto 50' } });
    fireEvent.click(screen.getByTestId('incident-note-submit'));
    await waitFor(() => {
      expect(stub.calls(`POST ${BASE}/notes`)[0]?.body).toEqual({ text: 'Pool raised\nto 50' });
    }, FIND);
  });

  it('lists linked alerts with detach, and what changed nearest first', async () => {
    stub.on(`GET ${BASE}/alerts`, () =>
      envelope([
        {
          event_id: EVENT_ID,
          event_ts: '2026-12-06T00:59:00Z',
          rule_id: '7b0a0000-0000-4000-8000-000000000001',
          rule_name: 'Pool usage',
          app_id: 3,
          app_name: 'shop',
          env: 'prod',
          target_kind: 'app',
          target_name: null,
          instance_id: null,
          severity: 'critical',
          auto: true,
          attached_at: '2026-12-06T01:00:00Z',
          attached_by_name: null,
          current_state: 'FIRING',
          current_ts: '2026-12-06T00:59:00Z',
        },
      ]),
    );
    stub.on(`DELETE ${BASE}/alerts/${EVENT_ID}`, () => noContent());
    stub.on(`GET ${BASE}/changes`, () =>
      envelope([
        {
          change_id: 'c2',
          ts: '2026-12-06T00:55:00Z',
          kind: 'instance_down',
          app_id: 3,
          app_name: 'shop',
          instance_id: 12,
          instance_name: 'shop-12',
          version: null,
          actor: null,
          rule_id: null,
          rule_name: null,
          seconds_before: 300,
        },
        {
          change_id: 'c1',
          ts: '2026-12-06T00:40:00Z',
          kind: 'deploy',
          app_id: 3,
          app_name: 'shop',
          instance_id: null,
          instance_name: null,
          version: '1.4.0',
          actor: 'ci',
          rule_id: null,
          rule_name: null,
          seconds_before: 1200,
        },
      ]),
    );
    render(incidentsApp(PATH).element);
    fireEvent.click(await screen.findByTestId('incident-tab-alerts', {}, FIND));
    const alerts = await screen.findByTestId('incident-alerts', {}, FIND);
    await waitFor(() => {
      expect(alerts).toHaveTextContent('Pool usage');
    }, FIND);
    expect(alerts).toHaveTextContent('Automatically');
    fireEvent.click(within(alerts).getByTestId(`incident-alert-detach-${EVENT_ID}`));
    await waitFor(() => {
      expect(stub.calls(`DELETE ${BASE}/alerts/${EVENT_ID}`)).toHaveLength(1);
    }, FIND);
    fireEvent.click(screen.getByTestId('incident-tab-changes'));
    const changes = await screen.findByTestId('incident-changes-list', {}, FIND);
    const items = within(changes).getAllByTestId('incident-change');
    expect(items.map((i) => i.getAttribute('data-kind'))).toEqual(['instance_down', 'deploy']);
    expect(items[0]).toHaveTextContent('5m before');
    expect(items[1]).toHaveTextContent('Deploy');
    expect(items[1]).toHaveTextContent('1.4.0');
    expect(screen.getByTestId('incident-changes')).toHaveTextContent(
      'Symptoms such as response time or errors are never listed here.',
    );
  });

  it('fills the postmortem draft, saves it and links the Markdown download', async () => {
    stub.on(`GET ${BASE}/postmortem/draft`, () => envelope({ text: '## Summary\n\nDraft' }));
    stub.on(`PATCH ${BASE}`, (req) => envelope({ ...incident, ...(req.body as object) }));
    render(incidentsApp(PATH).element);
    fireEvent.click(await screen.findByTestId('incident-tab-postmortem', {}, FIND));
    const body = await screen.findByTestId('incident-postmortem-text', {}, FIND);
    fireEvent.change(body, { target: { value: 'Our notes' } });
    fireEvent.click(screen.getByTestId('incident-postmortem-draft'));
    await waitFor(() => {
      expect((body as HTMLTextAreaElement).value).toBe('Our notes\n\n---\n\n## Summary\n\nDraft');
    }, FIND);
    fireEvent.click(screen.getByTestId('incident-postmortem-save'));
    await waitFor(() => {
      expect(stub.calls(`PATCH ${BASE}`)[0]?.body).toEqual({
        summary: '',
        root_cause: '',
        postmortem: 'Our notes\n\n---\n\n## Summary\n\nDraft',
      });
    }, FIND);
    expect(screen.getByTestId('incident-postmortem-download')).toHaveAttribute(
      'href',
      `/api/v1/incidents/${INCIDENT_ID}/postmortem.md`,
    );
  });

  it('says an incident does not exist or cannot be seen', async () => {
    stub.on(`GET ${BASE}`, () => errorBody(404, 'not_found'));
    render(incidentsApp(PATH).element);
    expect(await screen.findByTestId('incident-not-found', {}, FIND)).toHaveTextContent(
      'This incident does not exist or you cannot see it.',
    );
  });
});
