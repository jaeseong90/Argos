// SPDX-License-Identifier: Apache-2.0
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';

import { deltaTone, DeltaValue, isSmallSample } from './DeltaValue';
import { sparklinePath, StatTile } from './StatTile';
import { installDomStubs } from './testing/dom';
import { withI18n } from './testing/withI18n';
import { ValueText } from './ValueText';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'D-23' };

installDomStubs();

const wrapper = withI18n('en');

describe('StatTile (docs/15 §6.2)', () => {
  it('shows value, unit, delta against the basis and a sparkline', () => {
    render(
      <StatTile
        label="p95"
        value={1234}
        unit="ms"
        delta={{ value: 0.12, basis: '7d' }}
        goodWhen="down"
        sparkline={[1, 2, null, 4]}
      />,
      { wrapper },
    );
    const tile = screen.getByTestId('stat-tile');
    expect(tile).toHaveTextContent('p95');
    expect(tile).toHaveTextContent('1.23s');
    expect(tile).toHaveTextContent('▲+12%');
    expect(tile).toHaveTextContent('(worse)');
    expect(tile).toHaveTextContent('vs 7 days ago');
    expect(screen.getByTestId('delta')).toHaveAttribute('data-tone', 'bad');
    expect(screen.getByTestId('stat-tile-sparkline').querySelector('path')?.getAttribute('d')).toBe(
      sparklinePath([1, 2, null, 4]),
    );
  });

  it('keeps "No comparison data" and its basis in one inline footer block (C-220 (11))', () => {
    render(
      <StatTile
        label="Requests"
        value={10}
        unit="count"
        delta={{ value: null, basis: 'prev', noBasisText: true }}
      />,
      { wrapper },
    );
    const footer = screen.getByTestId('stat-tile').querySelector('.stat-tile__footer');
    expect(footer).not.toBeNull();
    expect(footer).toHaveTextContent('No comparison data');
    expect(footer?.querySelector('.stat-tile__basis')).toHaveTextContent('vs previous period');
    // The footer is one text block (badges.css): the delta and its basis are its only children.
    expect(Array.from(footer?.children ?? []).map((c) => c.className)).toEqual([
      expect.stringContaining('delta'),
      'stat-tile__basis',
    ]);
  });

  it('T-UI-007 shows the dash with the No data tooltip for a missing value, never 0', async () => {
    const user = userEvent.setup();
    render(<StatTile label="Error rate" value={null} unit="ratio" />, { wrapper });
    const tile = screen.getByTestId('stat-tile');
    expect(tile).toHaveAttribute('data-missing', 'true');
    expect(tile.querySelector('.stat-tile__value')).toHaveTextContent('—');
    expect(tile.querySelector('.stat-tile__value')).not.toHaveTextContent('0');
    await user.hover(tile.querySelector('.stat-tile__missing') as HTMLElement);
    expect(await screen.findByRole('tooltip')).toHaveTextContent('No data');
  });

  it('T-UI-007 shows Not measurable when measured=false and 0 as a value', () => {
    const { rerender } = render(
      <StatTile label="CPU" value={0.4} unit="ratio" measured={false} />,
      { wrapper },
    );
    expect(screen.getByTestId('stat-tile')).toHaveTextContent('Not measurable');
    rerender(<StatTile label="Errors" value={0} unit="count" />);
    expect(screen.getByTestId('stat-tile').querySelector('.stat-tile__value')).toHaveTextContent(
      '0',
    );
    expect(screen.getByTestId('stat-tile')).not.toHaveAttribute('data-missing');
  });

  it('becomes a button when clickable', async () => {
    const user = userEvent.setup();
    const onClick = vi.fn();
    render(
      <StatTile
        label="TPS"
        value={12.5}
        unit="rate"
        delta={{ value: -0.1, basis: 'prev' }}
        onClick={onClick}
      />,
      {
        wrapper,
      },
    );
    await user.click(screen.getByRole('button'));
    expect(onClick).toHaveBeenCalledTimes(1);
    expect(screen.getByRole('button')).toHaveTextContent('vs previous period');
    expect(screen.getByTestId('delta')).toHaveAttribute('data-tone', 'bad');
  });
});

describe('DeltaValue and ValueText', () => {
  it('colours by the metric direction and keeps an arrow and sign', () => {
    expect(deltaTone(0.1, 'up')).toBe('good');
    expect(deltaTone(-0.1, 'up')).toBe('bad');
    expect(deltaTone(0.1, 'down')).toBe('bad');
    expect(deltaTone(-0.1, 'down')).toBe('good');
    expect(deltaTone(0, 'down')).toBe('neutral');
    expect(deltaTone(0.5, 'neutral')).toBe('neutral');
    const { rerender } = render(<DeltaValue value={-0.05} goodWhen="down" />, { wrapper });
    expect(screen.getByTestId('delta')).toHaveTextContent('▼−5%(better)');
    rerender(<DeltaValue value={0.002} goodWhen="down" mode="absolute" unit="ratio" />);
    expect(screen.getByTestId('delta')).toHaveTextContent('▲+0.20%(worse)');
    rerender(<DeltaValue value={null} goodWhen="up" />);
    expect(screen.getByTestId('delta')).toHaveTextContent('—');
  });

  it('rounds a change to its shown precision before the sign, arrow and colour (§13.1)', () => {
    const { rerender } = render(<DeltaValue value={0.0004} goodWhen="down" />, { wrapper });
    const delta = screen.getByTestId('delta');
    expect(delta).toHaveAttribute('data-tone', 'neutral');
    expect(delta).toHaveTextContent('0%(unchanged)');
    expect(delta).not.toHaveTextContent('▲');
    rerender(<DeltaValue value={-0.00003} goodWhen="down" mode="absolute" unit="ratio" />);
    expect(screen.getByTestId('delta')).toHaveAttribute('data-tone', 'neutral');
    expect(screen.getByTestId('delta')).not.toHaveTextContent('▼');
    rerender(<DeltaValue value={null} goodWhen="up" hideMissing />);
    expect(screen.getByTestId('delta')).not.toHaveTextContent('—');
    expect(screen.getByTestId('delta')).toHaveAttribute('data-missing', 'true');
  });

  it('reads ten times or more as a multiple, and mutes a change from few samples (UI review round 3)', async () => {
    installDomStubs();
    const { rerender } = render(<DeltaValue value={11.3} goodWhen="down" />, { wrapper });
    expect(screen.getByTestId('delta')).toHaveTextContent('▲×12(worse)');
    rerender(<DeltaValue value={8.99} goodWhen="down" />);
    expect(screen.getByTestId('delta')).toHaveTextContent('▲+899%(worse)');
    // 3 executions before, 20 now: the change is shown, muted, and says why.
    rerender(<DeltaValue value={5.67} goodWhen="down" sample={{ current: 20, previous: 3 }} />);
    const delta = screen.getByTestId('delta');
    expect(delta).toHaveClass('delta--muted');
    expect(delta).toHaveAttribute('data-muted', 'true');
    expect(delta).toHaveTextContent('▲+567%(few samples)');
    expect(delta).not.toHaveTextContent('(worse)');
    await userEvent.setup().hover(delta);
    expect(await screen.findByRole('tooltip')).toHaveTextContent(
      'Few samples: 20 in this period and 3 in the comparison period.',
    );
    // Enough samples on both sides: coloured as usual.
    rerender(<DeltaValue value={0.2} goodWhen="down" sample={{ current: 300, previous: 250 }} />);
    expect(screen.getByTestId('delta')).not.toHaveClass('delta--muted');
    expect(screen.getByTestId('delta')).toHaveAttribute('data-tone', 'bad');
    expect(isSmallSample({ current: 29, previous: 1000 })).toBe(true);
    expect(isSmallSample({ current: null, previous: 30 })).toBe(false);
  });

  it('T-UI-007 tells missing bytes and durations from zero', () => {
    const { rerender } = render(<ValueText value={undefined} unit="bytes" data-testid="v" />, {
      wrapper,
    });
    expect(screen.getByTestId('v')).toHaveTextContent('—');
    expect(screen.getByTestId('v')).toHaveAttribute('data-missing', 'noData');
    rerender(<ValueText value={0} unit="bytes" data-testid="v" />);
    expect(screen.getByTestId('v')).toHaveTextContent('0B');
    rerender(<ValueText value={0} unit="ms" data-testid="v" />);
    expect(screen.getByTestId('v')).toHaveTextContent('0ms');
    rerender(<ValueText value={5} unit="ms" measured={false} data-testid="v" />);
    expect(screen.getByTestId('v')).toHaveTextContent('Not measurable');
  });

  it('draws sparklines with gaps at null', () => {
    expect(sparklinePath([])).toBe('');
    expect(sparklinePath([null, null])).toBe('');
    const path = sparklinePath([1, null, 3]);
    expect(path.match(/M/g)).toHaveLength(2);
    expect(path).not.toContain('L');
  });
});
