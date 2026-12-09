// SPDX-License-Identifier: Apache-2.0
//
// T-UI-408 (C-322, docs/25 §4.1): the status board sorts problems first (down, warning, unknown,
// ok, disabled, then by name) or by name, counts every state, caps at 500 tiles with the overflow,
// and maps device, database and host states onto one vocabulary with a glyph each.
// T-UI-409 (C-322, docs/25 §4.2): the TV mode's rotation reads `ids` (valid, distinct, at most 20)
// and `interval` (30 to 600 s, default 60), shows the right dashboard at a time, raises the
// disconnection band after two failed refreshes in a row, and hides the cursor after 3 s idle.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../api/untrusted';

import {
  cursorHidden,
  isTvSearch,
  nextFailures,
  parseTvIds,
  parseTvInterval,
  rotationIndex,
  showDisconnected,
  tvHref,
  untilNext,
} from './tv';
import {
  deviceTileState,
  healthTileState,
  matchesTag,
  statusBoard,
  tileGlyph,
  type StatusTile,
} from './widgets/statusGrid';

function tile(id: string, name: string, state: StatusTile['state']): StatusTile {
  return { id, name: untrusted(name), state, href: `/x/${id}` };
}

describe('T-UI-408 status board', () => {
  const tiles = [
    tile('1', 'b-ok', 'ok'),
    tile('2', 'a-down', 'down'),
    tile('3', 'c-warn', 'warning'),
    tile('4', 'a-ok', 'ok'),
    tile('5', 'z-down', 'down'),
    tile('6', 'm-off', 'disabled'),
    tile('7', 'q-unknown', 'unknown'),
  ];

  it('sorts problems first, then by name', () => {
    const board = statusBoard(tiles, 'problems_first');
    expect(board.shown.map((t) => String(t.name))).toEqual([
      'a-down',
      'z-down',
      'c-warn',
      'q-unknown',
      'a-ok',
      'b-ok',
      'm-off',
    ]);
    expect(board.counts).toEqual({ down: 2, warning: 1, unknown: 1, ok: 2, disabled: 1 });
  });

  it('sorts by name', () => {
    expect(statusBoard(tiles, 'name').shown.map((t) => t.id)).toEqual([
      '2',
      '4',
      '1',
      '3',
      '6',
      '7',
      '5',
    ]);
  });

  it('caps the board and keeps the counts of every tile', () => {
    const many = Array.from({ length: 520 }, (_, i) =>
      tile(String(i), `n${String(i).padStart(3, '0')}`, i === 519 ? 'down' : 'ok'),
    );
    const board = statusBoard(many, 'problems_first');
    expect(board.shown).toHaveLength(500);
    expect(board.overflow).toBe(20);
    // The down tile is listed although it came last.
    expect(board.shown[0]?.id).toBe('519');
    expect(board.counts.ok).toBe(519);
  });

  it('maps every source onto one vocabulary with a glyph each', () => {
    expect(deviceTileState('unresponsive')).toBe('warning');
    expect(deviceTileState('up')).toBe('ok');
    expect(deviceTileState('mystery')).toBe('unknown');
    expect(healthTileState('critical')).toBe('down');
    expect(healthTileState('STALE')).toBe('warning');
    expect(healthTileState(null)).toBe('unknown');
    const glyphs = ['down', 'warning', 'unknown', 'ok', 'disabled'].map((s) =>
      tileGlyph(s as 'ok'),
    );
    expect(new Set(glyphs).size).toBe(5);
    expect(matchesTag({ Role: 'Core' }, 'role:core')).toBe(true);
    expect(matchesTag({ role: 'edge' }, 'role:core')).toBe(false);
    expect(matchesTag({ role: 'edge' }, 'role')).toBe(true);
    expect(matchesTag(null, '')).toBe(true);
  });
});

describe('T-UI-409 TV rotation, disconnection band and idle cursor', () => {
  it('reads valid, distinct ids, at most 20', () => {
    expect(parseTvIds('a1, b2,a1,,bad id,<x>')).toEqual(['a1', 'b2']);
    expect(parseTvIds(null)).toEqual([]);
    const many = Array.from({ length: 30 }, (_, i) => `d${String(i)}`).join(',');
    expect(parseTvIds(many)).toHaveLength(20);
  });

  it('reads the interval within 30 to 600 s, default 60', () => {
    expect(parseTvInterval(null)).toBe(60);
    expect(parseTvInterval('5')).toBe(30);
    expect(parseTvInterval('90')).toBe(90);
    expect(parseTvInterval('9999')).toBe(600);
    expect(parseTvInterval('1e3')).toBe(60);
    expect(parseTvInterval('-30')).toBe(60);
  });

  it('shows each dashboard for one interval, in order, then starts over', () => {
    expect(rotationIndex(0, 60, 3)).toBe(0);
    expect(rotationIndex(59_999, 60, 3)).toBe(0);
    expect(rotationIndex(60_000, 60, 3)).toBe(1);
    expect(rotationIndex(180_000, 60, 3)).toBe(0);
    expect(rotationIndex(10_000, 60, 0)).toBe(0);
    expect(untilNext(45_000, 60)).toBe(15_000);
  });

  it('raises the band after two failures in a row and clears it on success', () => {
    let failures = 0;
    failures = nextFailures(failures, false);
    expect(showDisconnected(failures)).toBe(false);
    failures = nextFailures(failures, false);
    expect(showDisconnected(failures)).toBe(true);
    failures = nextFailures(failures, true);
    expect(showDisconnected(failures)).toBe(false);
  });

  it('hides the cursor after 3 s without a move', () => {
    expect(cursorHidden(2_999, 0)).toBe(false);
    expect(cursorHidden(3_000, 0)).toBe(true);
  });

  it('builds and recognises the TV addresses', () => {
    expect(tvHref(['a', 'b'])).toBe('/dashboards/tv?ids=a,b');
    expect(tvHref(['a'], 120)).toBe('/dashboards/tv?ids=a&interval=120');
    expect(isTvSearch('?tv=1&from=now-1h')).toBe(true);
    expect(isTvSearch('?tv=0')).toBe(false);
  });
});
