// SPDX-License-Identifier: Apache-2.0
//
// T-UI-111: the incident list /incidents (docs/15 §9.20, ADR-0010 C-285 (8)) over the API stub:
// the header numbers per severity (30 / 90 days) with the mean time to resolve, the rows with the
// title as text (never HTML), restricted applications counted not named, the status filter sent to
// the server, and the "Declare incident" button for operators only.
// Requirements (test/README.md §5): { type: 'req', description: 'SEC-60' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import { useAuthStore } from '../../state/authStore';

import { incidentsApp, signIn, statsBody, summaryBody } from './testing/renderIncidents';

export const REQ = { type: 'req', description: 'SEC-60' };

const FIND = { timeout: 5000 };

let stub: ApiStub;

beforeEach(() => {
  stub = installApiStub();
  signIn('viewer');
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('GET /api/v1/incidents/stats', () => envelope(statsBody()));
  stub.on('GET /api/v1/incidents', () =>
    envelope([
      summaryBody(),
      summaryBody({
        incident_id: '5e0a0000-0000-4000-8000-000000000002',
        number: 11,
        name: 'INC-11',
        title: 'Batch late',
        severity: 'SEV4',
        status: 'stable',
        commander_id: null,
        commander_name: null,
        apps: [],
        restricted_apps: 0,
      }),
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
});

describe('T-UI-111 incident list', () => {
  it('shows the header numbers and the rows, titles as text and hidden applications counted', async () => {
    render(incidentsApp('/incidents').element);
    const stats = await screen.findByTestId('incidents-stats', {}, FIND);
    await waitFor(() => {
      expect(within(stats).getByTestId('incidents-stats-SEV2')).toHaveTextContent('7 in 90 days');
    }, FIND);
    expect(within(stats).getByTestId('incidents-stats-SEV2')).toHaveTextContent(
      'SEV2Major function down330 days',
    );
    expect(within(stats).getByTestId('incidents-stats-mttr')).toHaveTextContent('1h 30m');
    expect(within(stats).getByTestId('incidents-stats-open')).toHaveTextContent(
      '1 active, 1 stable',
    );
    const list = screen.getByTestId('incident-list');
    await waitFor(() => {
      expect(within(list).getAllByTestId('incident-list-link')).toHaveLength(2);
    }, FIND);
    expect(list).toHaveTextContent('INC-12');
    expect(list).toHaveTextContent('Checkout <b>fails</b>');
    expect(list.querySelector('b')).toBeNull();
    expect(list).toHaveTextContent('shop');
    expect(list).toHaveTextContent('+1 restricted');
    expect(list).toHaveTextContent('Unassigned');
    expect(list).toHaveTextContent('All of Argos');
    expect(within(list).getAllByTestId('incident-list-link')[0]).toHaveAttribute(
      'href',
      '/incidents/5e0a0000-0000-4000-8000-000000000001',
    );
  });

  it('asks the server for open incidents first and for resolved ones on the filter', async () => {
    render(incidentsApp('/incidents').element);
    await screen.findByTestId('incident-list', {}, FIND);
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/incidents').length).toBeGreaterThan(0);
    }, FIND);
    expect(stub.calls('GET /api/v1/incidents')[0]?.query.get('status')).toBe('open');
    fireEvent.click(screen.getByTestId('incidents-filter-resolved'));
    await waitFor(() => {
      expect(
        stub.calls('GET /api/v1/incidents').some((c) => c.query.get('status') === 'resolved'),
      ).toBe(true);
    }, FIND);
    fireEvent.click(screen.getByTestId('incidents-filter-all'));
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/incidents').some((c) => !c.query.has('status'))).toBe(true);
    }, FIND);
  });

  it('offers "Declare incident" to operators only', async () => {
    const viewer = render(incidentsApp('/incidents').element);
    await screen.findByTestId('incident-list', {}, FIND);
    expect(screen.queryByTestId('declare-incident')).toBeNull();
    viewer.unmount();
    signIn('operator');
    render(incidentsApp('/incidents').element);
    expect(await screen.findByTestId('declare-incident', {}, FIND)).toHaveTextContent(
      'Declare incident',
    );
  });

  it('reads in Korean', async () => {
    render(incidentsApp('/incidents', { language: 'ko' }).element);
    expect(await screen.findByTestId('incidents-page', {}, FIND)).toHaveTextContent('장애');
    await waitFor(() => {
      expect(screen.getByTestId('incidents-stats-SEV1')).toHaveTextContent('전면 중단');
    }, FIND);
  });
});
