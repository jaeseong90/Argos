// SPDX-License-Identifier: Apache-2.0
//
// T-UI-ndm-39: the network devices of a team on Administration › Teams, read only (docs/24 §13
// PD-5, ADR-0011 C-307): the count is the device list's total for the team's name, the link opens
// the device list filtered by that name, nothing links when no device is assigned, and the team
// name stays text.
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { installDomStubs } from '../../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';
import { deviceRow } from '../../network/testing/fixtures';

import { teamDevicesPath, TeamNetworkDevices } from './TeamNetworkDevices';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-307' };

const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

let stub: ApiStub;

function renderDevices(teamName: string) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrapper = ({ children }: { readonly children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>
        <MemoryRouter>{children}</MemoryRouter>
      </I18nextProvider>
    </QueryClientProvider>
  );
  return render(<TeamNetworkDevices team={{ id: 't-1', name: teamName }} />, { wrapper });
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-ndm-39 the network devices of a team', () => {
  it('T-UI-ndm-39 the count is the list total for the team, the link filters the device list by its name', async () => {
    stub.on('GET /api/v1/network/devices', () =>
      envelope([deviceRow('501', 'core-sw-1')], { total: 3, shown: 1 }),
    );
    renderDevices('Network ops');
    const count = await screen.findByTestId('team-network-devices-count', {}, FIND);
    await waitFor(() => {
      expect(count).toHaveAttribute('data-count', '3');
    }, FIND);
    expect(count).toHaveTextContent('3 network devices are assigned to this team.');
    const query = stub.calls('GET /api/v1/network/devices')[0]?.query;
    expect(query?.get('team')).toBe('Network ops');
    expect(query?.get('limit')).toBe('1');
    const link = screen.getByTestId('team-network-devices-link');
    expect(link).toHaveAttribute('href', '/network/devices?team=Network%20ops');
    expect(teamDevicesPath('a&b=c')).toBe('/network/devices?team=a%26b%3Dc');
    // Read only: no control changes a device's teams here.
    expect(screen.queryByRole('checkbox')).toBeNull();
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('T-UI-ndm-39 no device: the count says none and nothing links; a failed read says so', async () => {
    stub.on('GET /api/v1/network/devices', () => envelope([], { total: 0, shown: 0 }));
    const first = renderDevices('empty-team');
    await waitFor(() => {
      expect(screen.getByTestId('team-network-devices-count')).toHaveAttribute('data-count', '0');
    }, FIND);
    expect(screen.queryByTestId('team-network-devices-link')).toBeNull();
    first.unmount();

    stub.on('GET /api/v1/network/devices', () => errorBody(400, 'invalid_request'));
    renderDevices('broken-team');
    await waitFor(() => {
      expect(screen.getByTestId('team-network-devices-count')).toHaveTextContent(
        'The number of network devices could not be read.',
      );
    }, FIND);
    expect(screen.queryByTestId('team-network-devices-link')).toBeNull();
  });

  it('T-UI-ndm-39 a team name with markup stays text in the link and goes to the URL encoded', async () => {
    stub.on('GET /api/v1/network/devices', () =>
      envelope([deviceRow('501', 'core-sw-1')], { total: 1, shown: 1 }),
    );
    const { container } = renderDevices(XSS);
    const link = await screen.findByTestId('team-network-devices-link', {}, FIND);
    expect(link).toHaveAttribute('href', `/network/devices?team=${encodeURIComponent(XSS)}`);
    expect(link.textContent).toContain(XSS);
    expect(findInjectedMarkup(container)).toEqual([]);
  });
});
