// SPDX-License-Identifier: Apache-2.0
//
// T-UI-123: the SLO line of the application dashboard (ADR-0010 C-285 (9)): the application's SLOs
// by status (zero counts left out) and the link to the SLO list of the application; "No SLO" with
// the link when there is none.
// Requirements (test/README.md §5): { type: 'req', description: 'C-285' }
import { render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';

import { SloSummaryLine } from './SloSummaryLine';
import { sloBody, slosApp, statusBody } from './testing/renderSlos';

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

describe('T-UI-123 dashboard SLO line', () => {
  it('counts the SLOs of the application by status and links to its SLO list', async () => {
    stub.on('GET /api/v1/slos', () =>
      envelope([
        sloBody({ status: statusBody({ state: 'exhausted' }) }),
        sloBody({ id: 8, status: statusBody({ state: 'healthy' }) }),
        sloBody({ id: 9, status: statusBody({ state: 'healthy' }) }),
      ]),
    );
    render(slosApp('/extra', { extra: <SloSummaryLine appId={3} /> }).element);
    const line = await screen.findByTestId('slo-summary', {}, FIND);
    expect(await within(line).findByTestId('slo-summary-exhausted', {}, FIND)).toHaveTextContent(
      '1 Budget spent',
    );
    expect(within(line).getByTestId('slo-summary-healthy')).toHaveTextContent('2 Healthy');
    expect(within(line).queryByTestId('slo-summary-at_risk')).toBeNull();
    expect(within(line).getByTestId('slo-summary-link')).toHaveAttribute('href', '/slos?app=3');
    expect(stub.calls('GET /api/v1/slos')[0]?.query.get('app')).toBe('3');
  });

  it('says there is no SLO and still links to the list', async () => {
    stub.on('GET /api/v1/slos', () => envelope([]));
    render(slosApp('/extra', { extra: <SloSummaryLine appId={3} /> }).element);
    expect(await screen.findByTestId('slo-summary-none', {}, FIND)).toHaveTextContent('No SLO');
    expect(screen.getByTestId('slo-summary-link')).toHaveAttribute('href', '/slos?app=3');
  });
});
