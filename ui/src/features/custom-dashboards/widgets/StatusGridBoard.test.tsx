// SPDX-License-Identifier: Apache-2.0
//
// T-UI-416 (docs/25 §4.1, ADR-0011 C-322): the status board renders the count of each state with
// its glyph and word, one link per entity in the chosen order whose text names the state, the open
// alert count, "+n" past the tile limit, an empty message, and collected names as text (SEC-131).
import { render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router';
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { withI18n } from '../../../components/testing/withI18n';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';

import type { StatusTile, TileState } from './statusGrid';
import { StatusGridBoard } from './StatusGridBoard';

export const REQ = { type: 'req', description: 'docs/25 §4.1' };

function tile(id: string, name: string, state: TileState): StatusTile {
  return { id, name: untrusted(name), state, href: `/network/devices/${id}` };
}

const TILES: StatusTile[] = [
  tile('1', 'core-sw-01', 'ok'),
  tile('2', 'edge-fw-01', 'down'),
  tile('3', 'access-sw-07', 'warning'),
  tile('4', 'ups-a', 'unknown'),
  tile('5', 'branch-rt', 'ok'),
];

function renderBoard(props: Partial<Parameters<typeof StatusGridBoard>[0]> = {}) {
  return render(
    <MemoryRouter>
      <StatusGridBoard tiles={TILES} sort="problems_first" label="Status of devices" {...props} />
    </MemoryRouter>,
    { wrapper: withI18n('en') },
  );
}

describe('T-UI-416 status board (docs/25 §4.1)', () => {
  it('T-UI-416 counts each state with its glyph and word', () => {
    renderBoard();
    const counts = screen.getAllByTestId('status-grid-count');
    expect(counts.map((c) => [c.dataset.state, c.textContent])).toEqual([
      ['down', '✕1Down'],
      ['warning', '!1Warning'],
      ['unknown', '?1Unknown'],
      ['ok', '✓2OK'],
    ]);
  });

  it('T-UI-416 orders problems first, links each entity and names its state in the link text', () => {
    renderBoard({ alerts: new Map([['2', 3]]) });
    const tiles = screen.getAllByTestId('status-tile');
    expect(tiles.map((t) => t.dataset.id)).toEqual(['2', '3', '4', '5', '1']);
    const down = tiles[0] as HTMLElement;
    expect(down).toHaveAttribute('href', '/network/devices/2');
    expect(down).toHaveAccessibleName('edge-fw-01, Down 3 open alerts');
    expect(within(down).getByTestId('status-tile-alerts')).toHaveTextContent('3 open alerts');
    expect(screen.getByRole('list', { name: 'Status of devices' })).toBeInTheDocument();
  });

  it('T-UI-416 a tile of an entity with no screen (a host) is text, not a link', () => {
    const host: StatusTile = {
      id: 'h-1',
      name: untrusted('app-host-1'),
      state: 'down',
      href: null,
    };
    renderBoard({ tiles: [host, ...TILES] });
    const tiles = screen.getAllByTestId('status-tile');
    const first = tiles.find((t) => t.dataset.id === 'h-1');
    expect(first?.tagName).toBe('SPAN');
    expect(first).not.toHaveAttribute('href');
    expect(first).toHaveTextContent('app-host-1');
    expect(first).toHaveTextContent('Down');
    expect(tiles.filter((t) => t.tagName === 'A')).toHaveLength(TILES.length);
  });

  it('T-UI-416 sorts by name when asked', () => {
    renderBoard({ sort: 'name' });
    expect(screen.getAllByTestId('status-tile').map((t) => t.dataset.id)).toEqual([
      '3',
      '5',
      '1',
      '2',
      '4',
    ]);
  });

  it('T-UI-416 shows "+n" past the limit and counts every tile', () => {
    renderBoard({ max: 2 });
    expect(screen.getAllByTestId('status-tile')).toHaveLength(2);
    expect(screen.getByTestId('status-grid-more')).toHaveTextContent('+3 more not shown');
    expect(
      screen.getAllByTestId('status-grid-count').find((c) => c.dataset.state === 'ok'),
    ).toHaveTextContent('2');
  });

  it('T-UI-416 says when nothing matches', () => {
    renderBoard({ tiles: [] });
    expect(screen.getByTestId('status-grid-empty')).toHaveTextContent(
      'Nothing to show with these filters.',
    );
    expect(screen.queryAllByTestId('status-tile')).toHaveLength(0);
  });

  it('T-UI-416 renders collected names as text (SEC-131)', () => {
    renderBoard({
      tiles: XSS_PAYLOADS.map((payload, i) => tile(String(i + 1), payload, 'down')),
    });
    const names = screen.getAllByTestId('status-tile').map((t) => t.textContent);
    for (const payload of XSS_PAYLOADS) {
      expect(names.some((n) => n.includes(payload))).toBe(true);
    }
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-416 status board with the server counts', () => {
  it('T-UI-416 takes the counts and the tiles not sent from GET /status-grid', () => {
    renderBoard({
      counts: { down: 4, warning: 0, unknown: 0, ok: 600, disabled: 0 },
      more: 104,
    });
    const ok = screen.getAllByTestId('status-grid-count').find((c) => c.dataset.state === 'ok');
    expect(ok).toHaveTextContent('600');
    expect(screen.getByTestId('status-grid-more')).toHaveTextContent('+104 more not shown');
  });
});
