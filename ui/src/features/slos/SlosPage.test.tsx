// SPDX-License-Identifier: Apache-2.0
//
// T-UI-120: the SLO list /slos (docs/15 §9.19, ADR-0010 C-285 (9)) over the API stub: rows with
// status, SLI, target, budget (negative when overspent), one-hour burn rate and owner team;
// collected names as text; the application and status filters sent to the server; "New SLO" only
// for operators, the editor checking its fields and sending the SLO, then opening it.
// Requirements (test/README.md §5): { type: 'req', description: 'C-285' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import { useAuthStore } from '../../state/authStore';

import { appsBody, sloBody, slosApp, statusBody } from './testing/renderSlos';

// uPlot reads matchMedia when it is imported: install the jsdom stand-ins first.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

export const REQ = { type: 'req', description: 'C-285' };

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
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('GET /api/v1/slos', () =>
    envelope([
      sloBody({ name: '<img src=x onerror=alert(1)>', team_name: 'payments' }),
      sloBody({
        id: 8,
        name: 'Shop latency',
        service_id: null,
        service_name: null,
        sli_type: 'latency',
        latency_threshold: 'apdex_t',
        status: statusBody({
          state: 'no_data',
          sli: null,
          budget_remaining: null,
          burn_rates: { '5m': null, '30m': null, '1h': null, '6h': null, '24h': null },
        }),
      }),
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
});

describe('T-UI-120 SLO list', () => {
  it('lists the SLOs with status, values and collected names as text', async () => {
    render(slosApp('/slos').element);
    const list = await screen.findByTestId('slo-list', {}, FIND);
    await waitFor(() => {
      expect(within(list).getAllByTestId('slo-list-link')).toHaveLength(2);
    }, FIND);
    expect(list).toHaveTextContent('<img src=x onerror=alert(1)>');
    expect(list.querySelector('img')).toBeNull();
    const states = within(list).getAllByTestId('slo-state');
    expect(states.map((s) => s.getAttribute('data-state'))).toEqual(['at_risk', 'no_data']);
    expect(list).toHaveTextContent('99.85%');
    expect(list).toHaveTextContent('-50%');
    expect(list).toHaveTextContent('×15.2');
    expect(list).toHaveTextContent('POST /checkout');
    expect(list).toHaveTextContent('All services');
    expect(list).toHaveTextContent('payments');
    expect(screen.queryByTestId('slo-new')).toBeNull();
  });

  it('sends the application and status filters to the server', async () => {
    const app = slosApp('/slos?app=3&state=exhausted');
    render(app.element);
    await screen.findByTestId('slo-list', {}, FIND);
    await waitFor(() => {
      const query = stub.calls('GET /api/v1/slos').at(-1)?.query;
      expect(query?.get('app')).toBe('3');
      expect(query?.get('state')).toBe('exhausted');
    }, FIND);
    fireEvent.click(within(screen.getByTestId('slo-filter-state')).getByText('All'));
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/slos').at(-1)?.query.get('state')).toBeNull();
    }, FIND);
  });

  it('lets an operator create an SLO: checks the fields, sends the SLO, opens it', async () => {
    signIn('operator');
    stub.on('GET /api/v1/apps/3/services/stats', () =>
      envelope([
        {
          service_id: '18446744073709551615',
          service: 'POST /checkout',
          count: 10,
        },
      ]),
    );
    stub.on('POST /api/v1/slos', () => envelope(sloBody({ id: 42 }), {}, 201));
    stub.on('GET /api/v1/slos/42', () =>
      envelope({ slo: sloBody({ id: 42 }), rules: [], apdex_t_ms: null }),
    );
    const app = slosApp('/slos?app=3');
    render(app.element);
    fireEvent.click(await screen.findByTestId('slo-new', {}, FIND));
    const form = await screen.findByTestId('slo-form', {}, FIND);
    fireEvent.click(within(form).getByTestId('slo-form-save'));
    expect(await within(form).findByTestId('slo-form-invalid', {}, FIND)).toHaveTextContent(
      'Enter a name',
    );
    expect(stub.calls('POST /api/v1/slos')).toHaveLength(0);
    fireEvent.change(within(form).getByTestId('slo-form-name'), {
      target: { value: 'Checkout availability' },
    });
    fireEvent.change(within(form).getByTestId('slo-form-target'), { target: { value: '99.95' } });
    fireEvent.change(within(form).getByTestId('slo-form-window'), { target: { value: '7' } });
    fireEvent.click(within(form).getByTestId('slo-form-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/slos')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/slos')[0]?.body).toEqual({
      name: 'Checkout availability',
      app_id: 3,
      sli_type: 'availability',
      target_percent: 99.95,
      window_days: 7,
    });
    await waitFor(() => {
      expect(app.url()).toBe('/slos/42');
    }, FIND);
  });
});
