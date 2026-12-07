// SPDX-License-Identifier: Apache-2.0
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router';
import { describe, expect, it, vi } from 'vitest';

import { AppSelect, type AppOption } from '../components/AppSelect';
import { installDomStubs } from '../components/testing/dom';
import { withI18n } from '../components/testing/withI18n';

import { AntdRoot } from './AntdRoot';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U14' };

installDomStubs();

const APPS: AppOption[] = [
  { app_id: 1, name: 'shop-api', env: 'prod' },
  { app_id: 2, name: 'billing', env: 'prod' },
];

describe('AntdRoot select defaults', () => {
  it('marks the chosen option of an open single select with a check, and only that one', async () => {
    const user = userEvent.setup();
    render(
      <MemoryRouter>
        <Routes>
          <Route element={<AntdRoot />}>
            <Route path="/" element={<AppSelect apps={APPS} value={2} onChange={vi.fn()} />} />
          </Route>
        </Routes>
      </MemoryRouter>,
      { wrapper: withI18n('en') },
    );
    await user.click(within(screen.getByTestId('app-select')).getByRole('combobox'));
    const chosen = await waitFor(() => {
      const option = document.querySelector('.ant-select-item-option-selected');
      expect(option).not.toBeNull();
      return option as HTMLElement;
    });
    expect(chosen).toHaveTextContent('billing');
    expect(chosen.querySelector('.anticon-check')).not.toBeNull();
    const others = [...document.querySelectorAll('.ant-select-item-option')].filter(
      (option) => option !== chosen,
    );
    expect(others.length).toBeGreaterThan(0);
    for (const option of others) {
      expect(option.querySelector('.anticon-check')).toBeNull();
    }
  });
});
