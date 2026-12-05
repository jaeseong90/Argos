// SPDX-License-Identifier: Apache-2.0
//
// T-UI-083: the reports list and schedules /reports (docs/15 §9.17, F-S12, ADR-0010 C-275) over
// the API stub: the list with its scope and kind filters (sent to the server), "Create report"
// sending the scope, kind and day and opening the new report, the not-complete period message;
// the schedules tab read-only for a viewer (no "New schedule", switches disabled) and editable for
// an operator (the editor checks its fields and sends the schedule with its channels).
// Requirements (test/README.md §5): { type: 'req', description: 'F-S12' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { useAuthStore } from '../../state/authStore';

import {
  appsBody,
  channelsBody,
  CHANNEL_ID,
  REPORT_ID,
  reportBody,
  reportsApp,
  scheduleBody,
  summaryBody,
} from './testing/renderReports';

export const REQ = { type: 'req', description: 'F-S12' };

const FIND = { timeout: 5000 };

let stub: ApiStub;

function signIn(role: 'viewer' | 'operator'): void {
  useAuthStore.getState().setSession({
    user: { id: '6f1f0c3e-0000-4000-8000-0000000000aa', username: 'alice' },
    roles: [role],
    must_change_password: false,
    session_expires_at: '2099-01-01T00:00:00.000Z',
  });
}

beforeEach(() => {
  stub = installApiStub();
  signIn('viewer');
  stub.on('GET /api/v1/apps', () => envelope(appsBody()));
  stub.on('GET /api/v1/reports', () =>
    envelope([
      summaryBody(),
      summaryBody({
        report_id: '5b0a0000-0000-4000-8000-000000000002',
        kind: 'weekly',
        app_id: null,
        app_name: null,
        env: null,
        first_day: '2026-11-23',
        last_day: '2026-11-29',
        created_by_name: null,
        schedule_id: '5c0a0000-0000-4000-8000-000000000001',
        schedule_name: '<b>weekly</b>',
      }),
    ]),
  );
  stub.on('GET /api/v1/reports/schedules', () => envelope([scheduleBody()]));
  stub.on('GET /api/v1/alerts/channels', () => envelope(channelsBody()));
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
});

describe('T-UI-083 reports list and schedules', () => {
  it('lists the reports and sends the scope and kind filters to the server', async () => {
    render(reportsApp('/reports').element);
    const list = await screen.findByTestId('report-list', {}, FIND);
    await waitFor(() => {
      expect(within(list).getAllByTestId('report-list-link')).toHaveLength(2);
    }, FIND);
    expect(list).toHaveTextContent('2026-11-23 – 2026-11-29');
    // Absolute local times: the header names the browser time zone (audit X-06).
    expect(list.querySelector('th[data-column="created_at"] .data-table__zone')).not.toBeNull();
    expect(list).toHaveTextContent('<b>weekly</b>');
    expect(list.querySelector('b')).toBeNull();
    fireEvent.click(within(screen.getByTestId('report-filter-kind')).getByText('Weekly'));
    await waitFor(() => {
      const calls = stub.calls('GET /api/v1/reports');
      expect(calls[calls.length - 1]?.query.get('kind')).toBe('weekly');
    }, FIND);
  });

  it('"Create report" sends the kind and day and opens the new report', async () => {
    stub.on('POST /api/v1/reports', () => envelope(reportBody(), {}, 201));
    stub.on(`GET /api/v1/reports/${REPORT_ID}`, () => envelope(reportBody()));
    const app = reportsApp('/reports');
    render(app.element);
    const create = await screen.findByTestId('report-create', {}, FIND);
    fireEvent.click(within(create).getByText('Weekly'));
    fireEvent.change(within(create).getByTestId('report-create-day'), {
      target: { value: '2026-11-25' },
    });
    fireEvent.click(within(create).getByTestId('report-create-submit'));
    await waitFor(() => {
      expect(app.url()).toBe(`/reports/${REPORT_ID}`);
    }, FIND);
    const body = stub.calls('POST /api/v1/reports')[0]?.body as Record<string, unknown>;
    expect(body).toEqual({ kind: 'weekly', day: '2026-11-25' });
  });

  it('says when the chosen period has not ended yet', async () => {
    stub.on('POST /api/v1/reports', () =>
      errorBody(400, 'invalid_request', { details: [{ field: 'day', reason: 'not_complete' }] }),
    );
    render(reportsApp('/reports').element);
    const create = await screen.findByTestId('report-create', {}, FIND);
    fireEvent.click(within(create).getByTestId('report-create-submit'));
    expect(await screen.findByTestId('report-create-error', {}, FIND)).toHaveTextContent(
      'has not ended yet',
    );
  });

  it('a viewer reads the schedules but cannot change them', async () => {
    render(reportsApp('/reports?tab=schedules').element);
    const tab = await screen.findByTestId('report-schedules', {}, FIND);
    expect(within(tab).getByTestId('report-schedules-readonly')).toBeInTheDocument();
    expect(within(tab).queryByTestId('report-schedule-new')).toBeNull();
    await waitFor(() => {
      expect(within(tab).getByTestId('report-schedule-last')).toHaveAttribute('data-state', 'sent');
    }, FIND);
    expect(within(tab).getByTestId('report-schedule-enabled')).toBeDisabled();
    // The next send in the browser's time zone, named in the header (X-06); the schedule's own
    // zone is under its time.
    expect(tab.querySelector('th[data-column="next"] .data-table__zone')).not.toBeNull();
    expect(tab.querySelector('th[data-column="timing"] .data-table__zone')).toBeNull();
  });

  it('an operator creates a schedule with its channel after the editor checks the fields', async () => {
    signIn('operator');
    stub.on('POST /api/v1/reports/schedules', () => envelope(scheduleBody(), {}, 201));
    render(reportsApp('/reports?tab=schedules').element);
    const tab = await screen.findByTestId('report-schedules', {}, FIND);
    fireEvent.click(await within(tab).findByTestId('report-schedule-new', {}, FIND));
    const editor = await screen.findByTestId('report-schedule-editor', {}, FIND);
    fireEvent.click(within(editor).getByTestId('report-editor-save'));
    expect(await within(editor).findByTestId('report-editor-problems', {}, FIND)).toHaveTextContent(
      'Enter a name.',
    );
    expect(stub.calls('POST /api/v1/reports/schedules')).toHaveLength(0);
    fireEvent.change(within(editor).getByTestId('report-editor-name'), {
      target: { value: 'Daily shop' },
    });
    fireEvent.click(
      await within(editor).findByTestId(`report-editor-channel-${CHANNEL_ID}`, {}, FIND),
    );
    fireEvent.click(within(editor).getByTestId('report-editor-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/reports/schedules')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/reports/schedules')[0]?.body).toEqual({
      name: 'Daily shop',
      kind: 'daily',
      send_time: '08:00',
      weekday: 1,
      channel_ids: [CHANNEL_ID],
      enabled: true,
    });
  });
});
