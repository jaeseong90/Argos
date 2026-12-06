// SPDX-License-Identifier: Apache-2.0
//
// T-UI-114: the open incident count of the top bar (docs/15 §3.2, ADR-0010 C-285 (8)): hidden
// without open incidents and when the API is missing, a red count of the active incidents linking
// to /incidents, amber with only stable ones; no team filter is sent.
// Requirements (test/README.md §5): { type: 'req', description: 'SEC-50' }
import { render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { useAuthStore } from '../../state/authStore';

import { IncidentsBadge } from './IncidentsBadge';
import { incidentsApp, signIn } from './testing/renderIncidents';

export const REQ = { type: 'req', description: 'SEC-50' };

const FIND = { timeout: 5000 };

let stub: ApiStub;

function app() {
  return incidentsApp('/badge', { extra: [{ path: '/badge', element: <IncidentsBadge /> }] });
}

beforeEach(() => {
  stub = installApiStub();
  signIn('viewer');
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
});

describe('T-UI-114 open incident count', () => {
  it('shows the active count in red and links to the incidents', async () => {
    stub.on('GET /api/v1/incidents/open-count', () => envelope({ active: 2, stable: 1 }));
    render(app().element);
    const badge = await screen.findByTestId('incidents-badge', {}, FIND);
    expect(badge).toHaveTextContent('2');
    expect(badge).toHaveClass('incidents-badge--active');
    expect(badge).toHaveAttribute('href', '/incidents');
    expect(badge).toHaveAttribute('aria-label', '2 active incidents (1 stable)');
    expect(stub.calls('GET /api/v1/incidents/open-count')[0]?.query.has('team')).toBe(false);
  });

  it('is amber with only stable incidents', async () => {
    stub.on('GET /api/v1/incidents/open-count', () => envelope({ active: 0, stable: 3 }));
    render(app().element);
    const badge = await screen.findByTestId('incidents-badge', {}, FIND);
    expect(badge).toHaveTextContent('3');
    expect(badge).not.toHaveClass('incidents-badge--active');
  });

  it('is hidden without open incidents and when the API answers 404', async () => {
    stub.on('GET /api/v1/incidents/open-count', () => envelope({ active: 0, stable: 0 }));
    const first = render(app().element);
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/incidents/open-count').length).toBeGreaterThan(0);
    }, FIND);
    expect(screen.queryByTestId('incidents-badge')).toBeNull();
    first.unmount();
    stub.on('GET /api/v1/incidents/open-count', () => errorBody(404, 'not_found'));
    render(app().element);
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/incidents/open-count').length).toBeGreaterThan(1);
    }, FIND);
    expect(screen.queryByTestId('incidents-badge')).toBeNull();
  });
});
