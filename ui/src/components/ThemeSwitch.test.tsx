// SPDX-License-Identifier: Apache-2.0
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { installTheme } from '../state/theme';

import { withI18n } from './testing/withI18n';
import { ThemeSwitch } from './ThemeSwitch';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U13' };

describe('ThemeSwitch (ADR-0010 C-271)', () => {
  let stop: () => void = () => undefined;

  beforeEach(() => {
    localStorage.clear();
    stop = installTheme(window);
  });

  afterEach(() => {
    stop();
    localStorage.clear();
    document.documentElement.removeAttribute('data-theme');
  });

  it('offers System, Light and Dark, applies a choice at once and remembers it', async () => {
    const user = userEvent.setup();
    render(<ThemeSwitch ariaLabel="Theme" />, { wrapper: withI18n('en') });
    const group = screen.getByRole('radiogroup', { name: 'Theme' });
    expect(group).toBeInTheDocument();
    const options = screen.getAllByRole('radio');
    expect(options.map((option) => option.textContent)).toEqual(['System', 'Light', 'Dark']);
    expect(screen.getByRole('radio', { name: 'System' })).toHaveAttribute('aria-checked', 'true');

    await user.click(screen.getByRole('radio', { name: 'Dark' }));
    expect(screen.getByRole('radio', { name: 'Dark' })).toHaveAttribute('aria-checked', 'true');
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    expect(localStorage.getItem('argos.ui.theme')).toBe('dark');

    await user.click(screen.getByRole('radio', { name: 'Light' }));
    expect(document.documentElement.getAttribute('data-theme')).toBe('light');
    expect(localStorage.getItem('argos.ui.theme')).toBe('light');
  });

  it('labels the choices in Korean', () => {
    render(<ThemeSwitch ariaLabel="테마" />, { wrapper: withI18n('ko') });
    expect(screen.getAllByRole('radio').map((option) => option.textContent)).toEqual([
      '시스템',
      '밝게',
      '어둡게',
    ]);
  });
});
