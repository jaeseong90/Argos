// SPDX-License-Identifier: Apache-2.0
//
// T-UI-ndm-1 (overview): the one network line of the overview (docs/24 §12.1, ADR-0011 C-307):
// down devices, critical links and collection problems in words with the tone of the worst, a link
// to the network list (down devices only when there are some), nothing at all when the user sees
// no network device or the summary cannot be read.
// Requirements (test/README.md §5): { type: 'req', description: 'C-307' }
import { QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { createQueryClient } from '../../api/queryClient';
import { withI18n } from '../../components/testing/withI18n';
import { summaryBody } from '../network/testing/fixtures';

import { NetworkStatusLine } from './NetworkStatusLine';

const SUMMARY = 'GET /api/v1/network/summary';
const FIND = { timeout: 5000 };
let stub: ApiStub;

beforeEach(() => {
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

function renderLine() {
  const I18n = withI18n('en');
  const queryClient = createQueryClient();
  function Wrapper({ children }: { readonly children: ReactNode }) {
    return (
      <QueryClientProvider client={queryClient}>
        <MemoryRouter>
          <I18n>{children}</I18n>
        </MemoryRouter>
      </QueryClientProvider>
    );
  }
  return render(<NetworkStatusLine />, { wrapper: Wrapper });
}

async function answered(): Promise<void> {
  await waitFor(() => {
    expect(stub.calls(SUMMARY).length).toBeGreaterThan(0);
  });
  // Let the query settle after the response.
  await new Promise((resolve) => setTimeout(resolve, 50));
}

describe('T-UI-ndm-1 (overview) network line', () => {
  it('down devices and critical links are critical, in words, and link to the down devices', async () => {
    stub.on(SUMMARY, () => envelope(summaryBody()));
    renderLine();
    const line = await screen.findByTestId('overview-network', {}, FIND);
    expect(line).toHaveAttribute('data-tone', 'critical');
    expect(line).toHaveAttribute('data-down', '1');
    expect(screen.getByTestId('overview-network-link')).toHaveTextContent(
      '1 device down · 1 critical link down · 2 devices with collection problems',
    );
    expect(screen.getByTestId('overview-network-link')).toHaveAttribute(
      'href',
      '/network/devices?state=down',
    );
  });

  it('collection problems or devices not answering SNMP only warn and link to the whole list', async () => {
    stub.on(SUMMARY, () =>
      envelope(
        summaryBody({
          devices_by_state: { up: 2, unresponsive: 1 },
          down_devices: [],
          critical_links_down: 0,
          collection_errors: 1,
        }),
      ),
    );
    renderLine();
    const line = await screen.findByTestId('overview-network', {}, FIND);
    expect(line).toHaveAttribute('data-tone', 'warn');
    expect(screen.getByTestId('overview-network-link')).toHaveTextContent(
      '1 not answering SNMP · 1 device with collection problems',
    );
    expect(screen.getByTestId('overview-network-link')).toHaveAttribute('href', '/network');
  });

  it('no problem: the device count, ok tone', async () => {
    stub.on(SUMMARY, () =>
      envelope(
        summaryBody({
          devices_by_state: { up: 3 },
          down_devices: [],
          critical_links_down: 0,
          collection_errors: 0,
        }),
      ),
    );
    renderLine();
    const line = await screen.findByTestId('overview-network', {}, FIND);
    expect(line).toHaveAttribute('data-tone', 'ok');
    expect(line).toHaveTextContent('3 devices, no problems');
  });

  it('no visible network device or an unreadable summary: no line at all', async () => {
    stub.on(SUMMARY, () =>
      envelope(
        summaryBody({
          devices_total: 0,
          devices_by_state: {},
          down_devices: [],
          critical_links_down: 0,
          collection_errors: 0,
        }),
      ),
    );
    const first = renderLine();
    await answered();
    expect(screen.queryByTestId('overview-network')).toBeNull();
    first.unmount();
    uninstallApiStub();
    stub = installApiStub();
    stub.on(SUMMARY, () => errorBody(500, 'internal_error'));
    renderLine();
    await answered();
    expect(screen.queryByTestId('overview-network')).toBeNull();
  });
});
