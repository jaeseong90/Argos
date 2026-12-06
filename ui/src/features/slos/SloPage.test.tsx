// SPDX-License-Identifier: Apache-2.0
//
// T-UI-121: one SLO /slos/:sloId (docs/15 §9.19, ADR-0010 C-285 (9)) over the API stub: tiles,
// definition with the Apdex T of a latency SLI, the burn-rate table against the alert thresholds,
// the SLI and budget charts with the deploy markers of the window, the alert rules with links;
// operators create the burn-rate alerts (created and skipped rules reported) and delete the SLO;
// an unknown SLO shows the not-found state.
// Requirements (test/README.md §5): { type: 'req', description: 'C-285' }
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
import { useAuthStore } from '../../state/authStore';

import { appsBody, detailBody, seriesBody, sloBody, slosApp } from './testing/renderSlos';

// uPlot reads matchMedia when it is imported: install the jsdom stand-ins first.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

export const REQ = { type: 'req', description: 'C-285' };

const FIND = { timeout: 5000 };
const RULE_ID = '5e0a0000-0000-4000-8000-000000000001';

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
  stub.on('GET /api/v1/slos/7', () =>
    envelope(
      detailBody(
        sloBody({
          sli_type: 'latency',
          latency_threshold: 'apdex_4t',
          description: 'Payments <b>must</b> work',
        }),
        [
          {
            id: RULE_ID,
            name: 'Checkout availability - fast burn',
            metric: 'slo_burn_rate',
            enabled: true,
            window: '1h',
            operator: '>',
            warn: null,
            critical: 14.4,
          },
        ],
        500,
      ),
    ),
  );
  stub.on('GET /api/v1/slos/7/series', () => envelope(seriesBody()));
  stub.on('GET /api/v1/apps/3/events', () =>
    envelope([
      {
        event_id: '5f0a0000-0000-4000-8000-000000000001',
        ts: '2026-12-06T02:00:00Z',
        type: 'deploy',
        title: '<script>x</script>',
        version: '1.2.3',
      },
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
});

describe('T-UI-121 SLO detail', () => {
  it('shows tiles, the definition, the burn rates, the charts with deploys and the rules', async () => {
    render(slosApp('/slos/7').element);
    const tiles = await screen.findByTestId('slo-tiles', {}, FIND);
    expect(within(tiles).getByTestId('slo-tile-sli')).toHaveTextContent('99.85%');
    expect(within(tiles).getByTestId('slo-tile-target')).toHaveTextContent('99.9%');
    expect(within(tiles).getByTestId('slo-tile-budget')).toHaveTextContent('-50%');
    expect(within(tiles).getByTestId('slo-tile-burn')).toHaveTextContent('×15.2');
    expect(within(tiles).getByTestId('slo-tile-bad')).toHaveTextContent('allowed 100');
    expect(screen.getByTestId('slo-detail-state')).toHaveAttribute('data-state', 'at_risk');
    const definition = screen.getByTestId('slo-definition');
    expect(definition).toHaveTextContent('Latency (At or under 4 × Apdex T)');
    expect(definition).toHaveTextContent('Apdex T now: 500 ms');
    expect(definition).toHaveTextContent('about 40 minutes');
    expect(screen.getByTestId('slo-description')).toHaveTextContent('Payments <b>must</b> work');
    expect(definition.querySelector('b')).toBeNull();
    expect(within(screen.getByTestId('slo-burn-1h')).getByText('Fast burn')).toBeInTheDocument();
    expect(within(screen.getByTestId('slo-burn-30m')).getByText('Slow burn')).toBeInTheDocument();
    expect(
      within(screen.getByTestId('slo-burn-24h')).getByText('Over budget pace'),
    ).toBeInTheDocument();
    await screen.findByTestId('slo-chart-sli-plot', {}, FIND);
    await waitFor(() => {
      const query = stub.calls('GET /api/v1/apps/3/events')[0]?.query;
      expect(query?.get('type')).toBe('deploy');
      expect(query?.get('from')).toBe('2026-11-08T10:00:00Z');
    }, FIND);
    const rules = screen.getByTestId('slo-rules');
    expect(within(rules).getByTestId('slo-rule-link')).toHaveAttribute(
      'href',
      `/alerts/rules/${RULE_ID}`,
    );
    expect(rules).toHaveTextContent('×14.4');
    expect(screen.queryByTestId('slo-create-alerts')).toBeNull();
  });

  it('lets an operator create the burn-rate alerts and reports created and skipped rules', async () => {
    signIn('operator');
    stub.on('POST /api/v1/slos/7/alert-rules', () =>
      envelope(
        {
          created: [{ kind: 'slow', rule_id: RULE_ID, name: 'Checkout availability - slow burn' }],
          skipped: [{ kind: 'fast', reason: 'exists' }],
        },
        {},
        201,
      ),
    );
    render(slosApp('/slos/7').element);
    fireEvent.click(await screen.findByTestId('slo-create-alerts', {}, FIND));
    const result = await screen.findByTestId('slo-alerts-result', {}, FIND);
    expect(result).toHaveTextContent('Created 1 alert rule.');
    expect(result).toHaveTextContent('The fast burn rule exists already.');
    expect(stub.calls('POST /api/v1/slos/7/alert-rules')).toHaveLength(1);
  });

  it('deletes the SLO after the confirmation and goes back to the list', async () => {
    signIn('operator');
    stub.on('DELETE /api/v1/slos/7', () => noContent());
    stub.on('GET /api/v1/slos', () => envelope([]));
    const app = slosApp('/slos/7');
    render(app.element);
    fireEvent.click(await screen.findByTestId('slo-delete', {}, FIND));
    const dialog = await screen.findByTestId('slo-delete-dialog', {}, FIND);
    expect(dialog).toHaveTextContent('its 1 alert rules are deleted');
    fireEvent.click(within(dialog).getByTestId('slo-delete-confirm'));
    await waitFor(() => {
      expect(stub.calls('DELETE /api/v1/slos/7')).toHaveLength(1);
      expect(app.url()).toBe('/slos');
    }, FIND);
  });

  it('shows the not-found state for an SLO the user may not see', async () => {
    stub.on('GET /api/v1/slos/9', () => errorBody(404, 'not_found'));
    render(slosApp('/slos/9').element);
    expect(await screen.findByTestId('slo-not-found', {}, FIND)).toHaveTextContent(
      'does not exist',
    );
    render(slosApp('/slos/abc').element);
    expect(await screen.findAllByTestId('slo-not-found', {}, FIND)).toHaveLength(2);
  });
});
