// SPDX-License-Identifier: Apache-2.0
//
// The shared visual components of ADR-0010 C-271 (docs/15 §13.1): Card and Section, PageHeader,
// Notice, KpiValue, Segmented, Switch, RowActions and the primary action of EmptyState.
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { Card, Section } from './Card';
import { EmptyState } from './EmptyState';
import { KpiValue, splitFigure } from './KpiValue';
import { Notice } from './Notice';
import { PageHeader } from './PageHeader';
import { RowActions } from './RowActions';
import { SafeText } from './SafeText';
import { Segmented } from './Segmented';
import { Switch } from './Switch';
import { installDomStubs } from './testing/dom';
import { withI18n } from './testing/withI18n';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from './testing/xssPayloads';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

installDomStubs();

const wrapper = withI18n('en');

afterEach(() => {
  Reflect.deleteProperty(window, '__xss');
  vi.restoreAllMocks();
});

describe('Card and Section (docs/15 §13.1 카드)', () => {
  it('names the card by its title and lays out actions, toolbar and body', () => {
    render(
      <Card
        title="Slowest SQL"
        description="Top 10 by total time"
        actions={<button type="button">Open</button>}
        toolbar={<span>10 rows</span>}
        data-testid="card"
      >
        <p>body</p>
      </Card>,
      { wrapper },
    );
    const card = screen.getByRole('region', { name: 'Slowest SQL' });
    expect(card).toHaveClass('card');
    expect(within(card).getByRole('heading', { level: 2 })).toHaveClass('card__title');
    expect(card.querySelector('.card__description')).toHaveTextContent('Top 10 by total time');
    expect(card.querySelector('.card__actions')).toContainElement(screen.getByRole('button'));
    expect(card.querySelector('.card__toolbar')).toHaveTextContent('10 rows');
    expect(card.querySelector('.card__body')).toHaveTextContent('body');
  });

  it('tints a status card instead of drawing a stripe and drops the header without a title', () => {
    render(
      <Card tone="down" flush aria-label="Instance app-01-1" data-testid="card">
        x
      </Card>,
      { wrapper },
    );
    const card = screen.getByTestId('card');
    expect(card).toHaveClass('card--down', 'card--flush');
    expect(card).toHaveAttribute('data-tone', 'down');
    expect(card).toHaveAccessibleName('Instance app-01-1');
    expect(card.querySelector('.card__header')).toBeNull();
  });

  it('gives a section an h2 title by default and an h3 inside a card', () => {
    render(
      <Section title="Instances" titleAs="h3" actions={<span>5</span>}>
        <p>tiles</p>
      </Section>,
      { wrapper },
    );
    const section = screen.getByRole('region', { name: 'Instances' });
    expect(within(section).getByRole('heading', { level: 3 })).toHaveClass('section__title');
    expect(section.querySelector('.section__actions')).toHaveTextContent('5');
  });
});

describe('PageHeader', () => {
  it('renders one h1 with meta pills and actions; a collected name stays text', () => {
    const payload = XSS_PAYLOADS[0] ?? '';
    render(
      <PageHeader
        title={<SafeText value={payload} mono />}
        meta={<span className="status-pill">Down</span>}
        actions={<button type="button">Refresh</button>}
        description="Source: raw data"
        data-testid="header"
      />,
      { wrapper },
    );
    const headings = screen.getAllByRole('heading', { level: 1 });
    expect(headings).toHaveLength(1);
    expect(headings[0]).toHaveClass('page-header__title');
    expect(headings[0]).toHaveTextContent(payload);
    const header = screen.getByTestId('header');
    expect(header.querySelector('.page-header__meta')).toHaveTextContent('Down');
    expect(header.querySelector('.page-header__actions')).toHaveTextContent('Refresh');
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-463 puts the description on the title row of a monitoring screen (v2, C-324)', () => {
    const { unmount } = render(
      <PageHeader
        title="Overview"
        actions={<button type="button">Tiles</button>}
        description="Values are the last five minutes."
        inlineDescription
        className="overview-header"
        data-testid="header"
      />,
      { wrapper },
    );
    const header = screen.getByTestId('header');
    expect(header).toHaveClass('page-header', 'page-header--inline-description', 'overview-header');
    const description = header.querySelector('.page-header__description');
    // The whole text stays in the page and in the tooltip of the one-line (ellipsis) display.
    expect(description).toHaveTextContent('Values are the last five minutes.');
    expect(description).toHaveAttribute('title', 'Values are the last five minutes.');
    unmount();
    // A node description brings its own tooltip; the default header keeps the line under the title.
    render(
      <PageHeader
        title="Services"
        description={<span title="Basis">Source: 1-minute rollup</span>}
        data-testid="plain"
      />,
      { wrapper },
    );
    const plain = screen.getByTestId('plain');
    expect(plain).not.toHaveClass('page-header--inline-description');
    expect(plain.querySelector('.page-header__description')).not.toHaveAttribute('title');
  });
});

describe('Notice (one style for every tone, no stripe)', () => {
  it('shows tone, title, text and actions, and dismisses', async () => {
    const user = userEvent.setup();
    const onDismiss = vi.fn();
    render(
      <Notice
        tone="warn"
        title="Partial result"
        actions={<button type="button">Retry</button>}
        onDismiss={onDismiss}
        data-testid="notice"
      >
        Two of five instances did not answer.
      </Notice>,
      { wrapper },
    );
    const notice = screen.getByTestId('notice');
    expect(notice).toHaveClass('notice', 'notice--warn');
    expect(notice).toHaveAttribute('data-tone', 'warn');
    expect(notice).not.toHaveAttribute('role');
    expect(notice.querySelector('.notice__title')).toHaveTextContent('Partial result');
    expect(notice.querySelector('.notice__icon')).toHaveAttribute('aria-hidden', 'true');
    await user.click(screen.getByRole('button', { name: 'Dismiss' }));
    expect(onDismiss).toHaveBeenCalledTimes(1);
  });

  it('announces only when asked, and has a muted form for routine facts', () => {
    const { rerender } = render(
      <Notice tone="error" live="assertive" data-testid="notice">
        Failed
      </Notice>,
      { wrapper },
    );
    expect(screen.getByTestId('notice')).toHaveAttribute('role', 'alert');
    rerender(
      <Notice tone="muted" live="polite" data-testid="notice">
        First 1,000 rows
      </Notice>,
    );
    expect(screen.getByTestId('notice')).toHaveClass('notice--muted');
    expect(screen.getByTestId('notice')).toHaveAttribute('role', 'status');
  });
});

describe('KpiValue (22px number, smaller muted unit)', () => {
  it('splits a single trailing unit from the number', () => {
    expect(splitFigure('286ms')).toEqual({ number: '286', unit: 'ms' });
    expect(splitFigure('110.5/s')).toEqual({ number: '110.5', unit: '/s' });
    expect(splitFigure('1.02%')).toEqual({ number: '1.02', unit: '%' });
    expect(splitFigure('9.31 GiB')).toEqual({ number: '9.31', unit: 'GiB' });
    expect(splitFigure('−5%')).toEqual({ number: '−5', unit: '%' });
    // Two-part durations and compact counts stay whole.
    expect(splitFigure('3m 12s')).toEqual({ number: '3m 12s', unit: '' });
    expect(splitFigure('77.8K')).toEqual({ number: '77.8K', unit: '' });
  });

  it('renders the unit apart, a missing value as the muted dash, and 0 as a value', () => {
    const { rerender } = render(<KpiValue value={286} unit="ms" data-testid="kpi" />, {
      wrapper,
    });
    const kpi = screen.getByTestId('kpi');
    expect(kpi.querySelector('.kpi-value__number')).toHaveTextContent('286');
    expect(kpi.querySelector('.kpi-value__unit')).toHaveTextContent('ms');
    rerender(<KpiValue value={null} unit="ms" data-testid="kpi" />);
    expect(screen.getByTestId('kpi')).toHaveClass('kpi-value--missing');
    expect(screen.getByTestId('kpi')).toHaveAttribute('data-missing', 'noData');
    expect(screen.getByTestId('kpi').querySelector('.kpi-value__unit')).toBeNull();
    rerender(<KpiValue value={0} unit="count" data-testid="kpi" />);
    expect(screen.getByTestId('kpi')).not.toHaveClass('kpi-value--missing');
    expect(screen.getByTestId('kpi')).toHaveTextContent('0');
    rerender(<KpiValue text="5/7" suffix="up" size="large" data-testid="kpi" />);
    expect(screen.getByTestId('kpi')).toHaveClass('kpi-value--large');
    expect(screen.getByTestId('kpi').querySelector('.kpi-value__unit')).toHaveTextContent('up');
  });
});

describe('Segmented (one choose-one-of-N control)', () => {
  const options = [
    { value: 'tiles', label: 'Tiles', 'data-testid': 'seg-tiles' },
    { value: 'table', label: 'Table', 'data-testid': 'seg-table' },
    {
      value: 'map',
      label: 'Map',
      disabled: true,
      disabledReason: 'No map data',
      'data-testid': 'seg-map',
    },
  ] as const;

  it('is a radio group: click and arrow keys choose, disabled options are skipped', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    render(
      <Segmented
        ariaLabel="View"
        value="tiles"
        options={options}
        onChange={onChange}
        data-testid="seg"
      />,
      { wrapper },
    );
    const group = screen.getByRole('radiogroup', { name: 'View' });
    expect(within(group).getAllByRole('radio')).toHaveLength(3);
    expect(screen.getByTestId('seg-tiles')).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByTestId('seg-tiles')).toHaveAttribute('tabindex', '0');
    expect(screen.getByTestId('seg-map')).toHaveAttribute('aria-disabled', 'true');
    await user.click(screen.getByTestId('seg-table'));
    expect(onChange).toHaveBeenLastCalledWith('table');
    await user.click(screen.getByTestId('seg-map'));
    expect(onChange).toHaveBeenCalledTimes(1);
    screen.getByTestId('seg-tiles').focus();
    await user.keyboard('{ArrowRight}');
    expect(onChange).toHaveBeenLastCalledWith('table');
    await user.keyboard('{ArrowLeft}');
    expect(onChange).toHaveBeenLastCalledWith('tiles');
  });

  it('has a dense form', () => {
    render(
      <Segmented ariaLabel="View" value="tiles" options={options} onChange={vi.fn()} dense />,
      { wrapper },
    );
    expect(screen.getByRole('radiogroup')).toHaveClass('segmented', 'segmented--dense');
  });
});

describe('Switch (a single on/off choice)', () => {
  it('is a switch named by its label that flips on click', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    const { rerender } = render(
      <Switch checked={false} onChange={onChange} label="Compare with 7 days ago" />,
      { wrapper },
    );
    const toggle = screen.getByRole('switch', { name: 'Compare with 7 days ago' });
    expect(toggle).toHaveAttribute('aria-checked', 'false');
    await user.click(toggle);
    expect(onChange).toHaveBeenCalledWith(true);
    rerender(<Switch checked onChange={onChange} label="Compare with 7 days ago" disabled />);
    expect(screen.getByRole('switch')).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByRole('switch')).toBeDisabled();
  });
});

describe('RowActions (one action and a "⋯" menu)', () => {
  it('shows the primary action and the others in a menu, destructive ones last and red', async () => {
    const user = userEvent.setup();
    const edit = vi.fn();
    const remove = vi.fn();
    const reset = vi.fn();
    render(
      <RowActions
        label="Actions for app-01"
        primary={{ label: 'Edit', onClick: edit }}
        items={[
          { label: 'Delete', onClick: remove, danger: true, 'data-testid': 'row-delete' },
          { label: 'Reset password', onClick: reset },
        ]}
      />,
      { wrapper },
    );
    await user.click(screen.getByRole('button', { name: 'Edit' }));
    expect(edit).toHaveBeenCalledTimes(1);
    const more = screen.getByRole('button', { name: 'Actions for app-01' });
    expect(more).toHaveAttribute('aria-expanded', 'false');
    await user.click(more);
    const menu = await screen.findByRole('menu', { name: 'Actions for app-01' });
    // The menu is in a portal (a table cell's overflow cannot clip it).
    expect(menu.parentElement).toBe(document.body);
    const items = within(menu).getAllByRole('menuitem');
    expect(items.map((item) => item.textContent)).toEqual(['Reset password', 'Delete']);
    expect(screen.getByTestId('row-delete')).toHaveClass('popup__menu-item--danger');
    await user.click(screen.getByTestId('row-delete'));
    expect(remove).toHaveBeenCalledTimes(1);
    await waitFor(() => {
      expect(screen.queryByRole('menu')).toBeNull();
    });
  });

  it('closes the menu on Escape and gives the focus back to the button', async () => {
    const user = userEvent.setup();
    render(<RowActions label="Actions" items={[{ label: 'Revoke', onClick: vi.fn() }]} />, {
      wrapper,
    });
    const more = screen.getByRole('button', { name: 'Actions' });
    await user.click(more);
    expect(await screen.findByRole('menu')).toBeInTheDocument();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('menu')).toBeNull();
    expect(more).toHaveFocus();
  });

  /** A trigger rectangle at `top` (24 px high, right edge at 1300 px) in a 1366x768 viewport. */
  function stubLayout(top: number, menuHeight: number): void {
    vi.spyOn(window, 'innerHeight', 'get').mockReturnValue(768);
    vi.spyOn(window, 'innerWidth', 'get').mockReturnValue(1366);
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockReturnValue(
      DOMRect.fromRect({ x: 1276, y: top, width: 24, height: 24 }),
    );
    vi.spyOn(HTMLElement.prototype, 'offsetHeight', 'get').mockReturnValue(menuHeight);
  }

  it('opens under the button when the menu fits there', async () => {
    const user = userEvent.setup();
    stubLayout(300, 160);
    render(<RowActions label="Actions" items={[{ label: 'Mute', onClick: vi.fn() }]} />, {
      wrapper,
    });
    await user.click(screen.getByRole('button', { name: 'Actions' }));
    const menu = await screen.findByRole('menu');
    expect(menu.style.top).toBe('328px');
    expect(menu.style.bottom).toBe('');
    expect(menu.style.right).toBe('66px');
  });

  it('opens above the button on the last rows, where the menu does not fit under it (1366x768)', async () => {
    const user = userEvent.setup();
    stubLayout(730, 160);
    render(<RowActions label="Actions" items={[{ label: 'Mute', onClick: vi.fn() }]} />, {
      wrapper,
    });
    await user.click(screen.getByRole('button', { name: 'Actions' }));
    const menu = await screen.findByRole('menu');
    // bottom = viewport height - trigger top + 4 px gap: the menu ends just above the button.
    expect(menu.style.bottom).toBe('42px');
    expect(menu.style.top).toBe('auto');
  });
});

describe('EmptyState (icon, fact, next step, button)', () => {
  it('styles the next step as the primary button', () => {
    render(
      <EmptyState
        title="No mutes"
        description="Mute an alert rule during maintenance."
        actions={[{ label: 'Create a mute', onClick: vi.fn(), primary: true }]}
        compact
      />,
      { wrapper },
    );
    expect(screen.getByRole('button', { name: 'Create a mute' })).toHaveClass(
      'state__button--primary',
    );
    expect(screen.getByTestId('empty-state')).toHaveClass('state--compact');
  });
});
