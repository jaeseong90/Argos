// SPDX-License-Identifier: Apache-2.0
//
// T-UI-113: "Declare incident" (docs/15 §9.20, ADR-0010 C-285 (8)) over the API stub: hidden for
// viewers; from an alert the dialog starts with the rule name, critical as SEV2 and the alert's
// application, and sends the alert event so the server links it; the severity's meaning is shown;
// a declaration at 100 open incidents explains the limit; success opens the incident; the alert
// history row menu offers the action to operators.
// Requirements (test/README.md §5): { type: 'req', description: 'SEC-60' }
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

import { DeclareIncidentButton } from './DeclareIncidentButton';
import {
  CHANNEL_ID,
  EVENT_ID,
  incidentBody,
  incidentsApp,
  INCIDENT_ID,
  signIn,
} from './testing/renderIncidents';

export const REQ = { type: 'req', description: 'SEC-60' };

const FIND = { timeout: 5000 };

const ALERT = {
  eventId: EVENT_ID,
  ruleName: 'Error rate <b>high</b>',
  severity: 'critical',
  appId: 3,
};

let stub: ApiStub;

function app() {
  return incidentsApp('/alerts-stub', {
    extra: [{ path: '/alerts-stub', element: <DeclareIncidentButton alert={ALERT} /> }],
  });
}

beforeEach(() => {
  stub = installApiStub();
  signIn('operator');
  stub.on('GET /api/v1/apps', () =>
    envelope([
      { app_id: 3, name: 'shop', env: 'prod' },
      { app_id: 4, name: 'pay', env: 'prod' },
    ]),
  );
  stub.on('GET /api/v1/incidents/commanders', () => envelope([]));
  stub.on('GET /api/v1/alerts/channels', () =>
    envelope([{ channel_id: CHANNEL_ID, name: 'ops-slack', type: 'slack', enabled: true }]),
  );
  stub.on(`GET /api/v1/incidents/${INCIDENT_ID}`, () => envelope(incidentBody()));
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
});

describe('T-UI-113 declare an incident', () => {
  it('is not offered to a viewer', () => {
    signIn('viewer');
    render(app().element);
    expect(screen.queryByTestId('declare-incident')).toBeNull();
  });

  it('starts from the alert, sends it and opens the new incident', async () => {
    stub.on('POST /api/v1/incidents', () => envelope(incidentBody(), {}, 201));
    const harness = app();
    render(harness.element);
    fireEvent.click(await screen.findByTestId('declare-incident', {}, FIND));
    const dialog = await screen.findByTestId('declare-incident-dialog', {}, FIND);
    expect(within(dialog).getByTestId('declare-incident-title')).toHaveValue(
      'Error rate <b>high</b>',
    );
    expect(within(dialog).getByTestId('declare-incident-from-alert')).toHaveTextContent(
      'Error rate <b>high</b>',
    );
    expect(dialog.querySelector('b')).toBeNull();
    expect(within(dialog).getByTestId('declare-incident-severity-meaning')).toHaveTextContent(
      'Major function down',
    );
    await waitFor(() => {
      expect(within(dialog).getByTestId('declare-incident-apps')).toHaveTextContent('shop');
    }, FIND);
    fireEvent.click(await within(dialog).findByTestId(`declare-incident-channel-${CHANNEL_ID}`));
    fireEvent.click(within(dialog).getByTestId('declare-incident-severity-SEV1'));
    expect(within(dialog).getByTestId('declare-incident-severity-meaning')).toHaveTextContent(
      'Total outage',
    );
    fireEvent.click(within(dialog).getByTestId('declare-incident-submit'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/incidents')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/incidents')[0]?.body).toEqual({
      title: 'Error rate <b>high</b>',
      severity: 'SEV1',
      app_ids: [3],
      channel_ids: [CHANNEL_ID],
      alert_event_id: EVENT_ID,
    });
    await waitFor(() => {
      expect(harness.url()).toBe(`/incidents/${INCIDENT_ID}`);
    }, FIND);
  });

  it('explains the limit of 100 open incidents', async () => {
    stub.on('POST /api/v1/incidents', () =>
      errorBody(400, 'limit_exceeded', {
        details: [{ field: 'incidents', reason: 'too_many_open' }],
      }),
    );
    render(app().element);
    fireEvent.click(await screen.findByTestId('declare-incident', {}, FIND));
    fireEvent.click(await screen.findByTestId('declare-incident-submit', {}, FIND));
    expect(await screen.findByTestId('declare-incident-error', {}, FIND)).toHaveTextContent(
      '100 incidents are open already.',
    );
  });

  it('needs a title', async () => {
    render(app().element);
    fireEvent.click(await screen.findByTestId('declare-incident', {}, FIND));
    const title = await screen.findByTestId('declare-incident-title', {}, FIND);
    fireEvent.change(title, { target: { value: '   ' } });
    expect(screen.getByTestId('declare-incident-submit')).toBeDisabled();
  });
});
