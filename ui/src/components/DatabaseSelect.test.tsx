// SPDX-License-Identifier: Apache-2.0
//
// T-UI-159: the database instance picker of the top bar (components/DatabaseSelect.tsx, ADR-0011
// C-293): "All databases" first, databases by name with their address, the chosen database kept
// in the list, local or server search, the "more exist" line, collected names as text and never in
// a `title` attribute (X-08, SEC-60).
// Requirements (test/README.md §5): { type: 'req', description: 'C-293' }, { type: 'req', description: 'SEC-60' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { DatabaseSelect, databaseOptions, type DatabaseSelectTexts } from './DatabaseSelect';
import { installDomStubs } from './testing/dom';
import { withI18n } from './testing/withI18n';
import { XSS_PAYLOADS } from './testing/xssPayloads';

installDomStubs();

const TEXTS: DatabaseSelectTexts = {
  label: 'Database',
  all: 'All databases',
  placeholder: 'Select a database',
  loading: 'Loading databases…',
  notFound: 'No database found',
  more: null,
};

const DBS = [
  { id: '18446744073709551615', name: 'orders-db', address: 'pg-orders:5432' },
  { id: '42', name: 'billing', address: 'billing' },
  { id: '7', name: 'analytics', address: 'ora:1521/AN' },
];

function open(): void {
  fireEvent.mouseDown(within(screen.getByTestId('db-select')).getByRole('combobox'));
}

describe('T-UI-159 database picker', () => {
  it('T-UI-159 lists "All databases" first, then the databases by name, keeping the chosen one', () => {
    const chosen = { id: '99', name: 'zeta', address: 'z:1433' };
    const options = databaseOptions(DBS, chosen, 'All databases');
    expect(options.map((option) => option.value)).toEqual([
      'all',
      '7',
      '42',
      '18446744073709551615',
      '99',
    ]);
    expect(options.map((option) => option.title)).toEqual(['', '', '', '', '']);
    // The chosen database is not listed twice.
    expect(databaseOptions(DBS, DBS[1] ?? null, 'All').map((o) => o.value)).toEqual([
      'all',
      '7',
      '42',
      '18446744073709551615',
    ]);
  });

  it('T-UI-159 shows "All databases" without a choice and the chosen name with one; a choice and "All" call back', async () => {
    const onChange = vi.fn();
    const view = render(
      <DatabaseSelect
        databases={DBS}
        value={null}
        chosen={null}
        onChange={onChange}
        texts={TEXTS}
      />,
      { wrapper: withI18n('en') },
    );
    expect(screen.getByTestId('db-select')).toHaveTextContent('All databases');
    expect(screen.getByTestId('db-select')).not.toHaveClass('db-select--chosen');
    open();
    fireEvent.click(await screen.findByTestId('db-select-option-42'));
    expect(onChange).toHaveBeenLastCalledWith('42');
    view.rerender(
      <DatabaseSelect
        databases={DBS}
        value="18446744073709551615"
        chosen={DBS[0] ?? null}
        onChange={onChange}
        texts={TEXTS}
      />,
    );
    expect(screen.getByTestId('db-select')).toHaveTextContent('orders-db');
    expect(screen.getByTestId('db-select')).toHaveClass('db-select--chosen');
    open();
    fireEvent.click(await screen.findByTestId('db-select-option-all'));
    expect(onChange).toHaveBeenLastCalledWith(null);
  });

  it('T-UI-159 filters locally by name and address, or hands the text to the server search', async () => {
    const onSearch = vi.fn();
    const view = render(
      <DatabaseSelect
        databases={DBS}
        value={null}
        chosen={null}
        onChange={vi.fn()}
        texts={TEXTS}
      />,
      { wrapper: withI18n('en') },
    );
    open();
    const input = within(screen.getByTestId('db-select')).getByRole('combobox');
    fireEvent.change(input, { target: { value: 'ora:15' } });
    await waitFor(() => {
      expect(document.querySelector('[data-testid="db-select-option-7"]')).not.toBeNull();
      expect(document.querySelector('[data-testid="db-select-option-42"]')).toBeNull();
    });
    view.rerender(
      <DatabaseSelect
        databases={DBS}
        value={null}
        chosen={null}
        onChange={vi.fn()}
        texts={{ ...TEXTS, more: 'Showing the first 200.' }}
        search={{ value: '', onSearch }}
      />,
    );
    fireEvent.change(within(screen.getByTestId('db-select')).getByRole('combobox'), {
      target: { value: 'orders' },
    });
    expect(onSearch).toHaveBeenLastCalledWith('orders');
    expect(await screen.findByTestId('db-select-more')).toHaveTextContent('Showing the first 200.');
  });

  it('T-UI-159 renders collected names as text and puts none into a title attribute', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    render(
      <DatabaseSelect
        databases={[{ id: '1', name: payload, address: payload }]}
        value="1"
        chosen={{ id: '1', name: payload, address: payload }}
        onChange={vi.fn()}
        texts={TEXTS}
      />,
      { wrapper: withI18n('en') },
    );
    expect(screen.getByTestId('db-select')).toHaveTextContent(payload);
    open();
    await screen.findByTestId('db-select-option-1');
    expect(document.querySelector('img')).toBeNull();
    for (const element of document.querySelectorAll('[title]')) {
      expect(element.getAttribute('title')).not.toContain(payload);
    }
  });
});
