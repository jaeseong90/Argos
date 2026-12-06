// SPDX-License-Identifier: Apache-2.0
//
// T-UI-124: the SLO picker of the rule editor (ADR-0010 C-285 (9)): the SLOs of the rule's
// application with target and status, the highest burn rate of the chosen SLO in the hint, the
// budget hint for slo_budget_remaining, a link to create one when the application has none; and
// the rule form of an slo target (one SLO id required, sent as target.ids).
// Requirements (test/README.md §5): { type: 'req', description: 'C-285' }
import { render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import { emptyForm, toRequest, validateForm } from '../alerts/rules/ruleForm';

import { SloPicker } from './SloPicker';
import { sloBody, slosApp } from './testing/renderSlos';

// uPlot reads matchMedia when it is imported: install the jsdom stand-ins first.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

export const REQ = { type: 'req', description: 'C-285' };

const FIND = { timeout: 5000 };

let stub: ApiStub;

beforeEach(() => {
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-124 SLO picker of the rule editor', () => {
  it('offers the SLOs of the application and names the highest burn rate of the chosen one', async () => {
    stub.on('GET /api/v1/slos', () =>
      envelope([sloBody({ target_percent: 99, max_burn_rate: 100 })]),
    );
    render(
      slosApp('/extra', {
        extra: <SloPicker appId={3} value="7" metric="slo_burn_rate" onChange={() => {}} />,
      }).element,
    );
    expect(await screen.findByTestId('slo-picker-select', {}, FIND)).toBeInTheDocument();
    expect(screen.getByTestId('slo-picker-help')).toHaveTextContent('×100');
    expect(stub.calls('GET /api/v1/slos')[0]?.query.get('app')).toBe('3');
  });

  it('explains the budget metric and links to the SLO list when there is none', async () => {
    stub.on('GET /api/v1/slos', () => envelope([]));
    render(
      slosApp('/extra', {
        extra: <SloPicker appId={3} value="" metric="slo_budget_remaining" onChange={() => {}} />,
      }).element,
    );
    expect(await screen.findByTestId('slo-picker-none', {}, FIND)).toHaveTextContent('no SLO yet');
    expect(screen.getByTestId('slo-picker-help')).toHaveTextContent('remaining error budget');
  });

  it('requires one SLO for an slo target and sends it as target.ids', () => {
    const form = {
      ...emptyForm(3),
      name: 'Checkout fast burn',
      metric: 'slo_burn_rate',
      targetType: 'slo' as const,
      window: '1h',
      for: '0s',
      critical: '14.4',
    };
    expect(validateForm(form).target_slo).toBe('required');
    const valid = { ...form, sloId: '7' };
    expect(validateForm(valid).target_slo).toBeUndefined();
    const request = toRequest(valid);
    expect(request.target).toMatchObject({ app_id: 3, type: 'slo', ids: ['7'] });
    expect(request.metric).toBe('slo_burn_rate');
  });
});
