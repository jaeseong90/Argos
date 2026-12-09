// SPDX-License-Identifier: Apache-2.0
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';

import { AlertStateLabel, normalizeAlertState } from './AlertStateLabel';
import { KindFilter } from './KindFilter';
import { countsAsUp, normalizeStatus, StatusBadge, worstStatus } from './StatusBadge';
import { installDomStubs } from './testing/dom';
import { withI18n } from './testing/withI18n';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S28' };

installDomStubs();

/** Reads a stylesheet next to this test (Vitest turns CSS imports into empty modules). */
async function readSibling(name: string): Promise<string> {
  const fsModule = 'node:fs';
  const fs = (await import(/* @vite-ignore */ fsModule)) as {
    readFileSync(path: URL, encoding: 'utf8'): string;
  };
  return fs.readFileSync(new URL(name, import.meta.url), 'utf8');
}

const badgesCss = await readSibling('./badges.css');

describe('StatusBadge (docs/15 §6.4, C-8)', () => {
  it('T-UI-008, T-UI-389 maps the five states to their colour classes and always shows the label', () => {
    for (const [status, label, className] of [
      // One sentence-case vocabulary (docs/15 §13.1), never the API's capitals. ADR-0011 C-321:
      // STALE is "Suspected down" (was "Not responding"), BUSY is additive.
      ['UP', 'Up', 'status-badge--up'],
      ['stale', 'Suspected down', 'status-badge--stale'],
      ['DOWN', 'Down', 'status-badge--down'],
      ['WARN', 'Warning', 'status-badge--warn'],
      ['busy', 'Busy', 'status-badge--busy'],
    ] as const) {
      const { unmount } = render(<StatusBadge status={status} />, { wrapper: withI18n('en') });
      const badge = screen.getByTestId('status-badge');
      expect(badge).toHaveClass(className);
      expect(badge.querySelector('.status-badge__label')).toHaveTextContent(label);
      unmount();
    }
    expect(normalizeStatus('bogus')).toBe('UNKNOWN');
    expect(normalizeStatus(null)).toBe('UNKNOWN');
  });

  it('T-UI-008 uses the status tokens: dot colour, -text label colour, orange border for WARN', () => {
    const rule = (selector: string): string => {
      const start = badgesCss.indexOf(`${selector} {`);
      return start < 0 ? '' : badgesCss.slice(start, badgesCss.indexOf('}', start));
    };
    expect(rule('.status-badge--up .status-badge__dot')).toContain('var(--status-up)');
    expect(rule('.status-badge--stale .status-badge__dot')).toContain('var(--status-stale)');
    expect(rule('.status-badge--down .status-badge__dot')).toContain('var(--status-down)');
    expect(rule('.status-badge--warn')).toContain('border: 2px solid var(--status-warn)');
    expect(rule('.status-badge--warn .status-badge__dot')).toContain('var(--status-up)');
    expect(rule('.status-badge--stale')).toContain('var(--status-stale-text)');
    // ADR-0011 C-320: BUSY is purple with an hourglass instead of the dot.
    expect(rule('.status-badge--busy')).toContain('var(--status-busy-text)');
    expect(rule('.status-badge--busy .status-badge__hourglass')).toContain('var(--status-busy)');
  });

  it('T-UI-008, T-UI-389 explains STALE (connection lost) and DOWN without a cause (C-320)', async () => {
    const user = userEvent.setup();
    const { unmount } = render(<StatusBadge status="STALE" />, { wrapper: withI18n('en') });
    expect(screen.getByTestId('status-badge')).toHaveTextContent(
      'Connection lost: suspected down.',
    );
    await user.hover(screen.getByTestId('status-badge'));
    expect(await screen.findByRole('tooltip')).toHaveTextContent(
      'Connection lost: suspected down.',
    );
    unmount();
    render(<StatusBadge status="DOWN" />, { wrapper: withI18n('en') });
    expect(screen.getByTestId('status-badge')).toHaveTextContent(
      'No heartbeat and no reconnect, or 5 minutes since the agent shut down.',
    );
  });

  it('T-UI-389 tooltips name the liveness cause, how long ago and the seconds left before DOWN', () => {
    const now = Date.parse('2026-12-08T10:00:10Z');
    const since = '2026-12-08T10:00:04Z';
    const cases: [string, string | null, string][] = [
      ['STALE', 'stream_closed', 'Connection closed 6s ago. · Down in 9s without a reconnect'],
      ['STALE', 'heartbeat_missed', 'No heartbeat for 18s. · Down in 2s without a reconnect'],
      [
        'DOWN',
        'stream_closed',
        'The connection closed and the agent did not reconnect within 15s.',
      ],
      ['DOWN', 'busy_timeout', 'Busy for 60s or more without a heartbeat.'],
      [
        'DOWN',
        'no_reconnect_after_restart',
        'The agent did not reconnect within 60s of a server restart.',
      ],
    ];
    for (const [status, cause, text] of cases) {
      const { unmount } = render(
        <StatusBadge status={status} cause={cause} since={since} now={now} />,
        { wrapper: withI18n('en') },
      );
      expect(screen.getByTestId('status-badge')).toHaveTextContent(text);
      unmount();
    }
    render(
      <StatusBadge
        status="BUSY"
        cause="gc_pressure"
        since={since}
        now={now}
        liveness={{ gc_pause_max_ms_10m: 14_230, heap_after_gc_pct: 93.4, stall_max_ms_10m: 0 }}
      />,
      { wrapper: withI18n('ko') },
    );
    const busy = screen.getByTestId('status-badge');
    expect(busy).toHaveAttribute('data-status', 'BUSY');
    expect(busy.querySelector('.status-badge__label')).toHaveTextContent('바쁨');
    expect(busy).toHaveTextContent(
      '살아 있으나 18초째 응답이 없습니다. · 최근 GC 정지 14.2초 · GC 뒤 힙 93% · 재접속이 없으면 42초 뒤 장애',
    );
  });

  it('T-UI-389 BUSY by a stall or a command names that evidence', () => {
    const { unmount } = render(
      <StatusBadge status="BUSY" cause="stall" liveness={{ stall_max_ms_10m: 3_100 }} />,
      { wrapper: withI18n('en') },
    );
    expect(screen.getByTestId('status-badge')).toHaveTextContent('Stall 3.1s');
    unmount();
    render(<StatusBadge status="BUSY" cause="command" />, { wrapper: withI18n('en') });
    expect(screen.getByTestId('status-badge')).toHaveTextContent('Heap dump or GC run in progress');
  });

  it('T-UI-390 an unknown state value shows "Unknown" / "알 수 없음" in grey, never a guess', () => {
    const { unmount } = render(<StatusBadge status="SUSPECT" />, { wrapper: withI18n('en') });
    const badge = screen.getByTestId('status-badge');
    expect(badge).toHaveClass('status-badge--unknown');
    expect(badge.querySelector('.status-badge__label')).toHaveTextContent('Unknown');
    unmount();
    render(<StatusBadge status="" />, { wrapper: withI18n('ko') });
    expect(
      screen.getByTestId('status-badge').querySelector('.status-badge__label'),
    ).toHaveTextContent('알 수 없음');
  });

  it('T-UI-391 worst order DOWN > STALE > BUSY > WARN > UP; up counts UP and WARN only', () => {
    expect(worstStatus(['UP', 'WARN', 'BUSY'])).toBe('BUSY');
    expect(worstStatus(['BUSY', 'STALE', 'UP'])).toBe('STALE');
    expect(worstStatus(['BUSY', 'DOWN'])).toBe('DOWN');
    expect(worstStatus(['WARN', 'UP'])).toBe('WARN');
    expect(worstStatus(['UP', 'mystery'])).toBe('DOWN');
    expect(worstStatus([])).toBe('DOWN');
    expect(countsAsUp('UP')).toBe(true);
    expect(countsAsUp('warn')).toBe(true);
    expect(countsAsUp('BUSY')).toBe(false);
    expect(countsAsUp('STALE')).toBe(false);
  });

  it('T-UI-008 lists the WARN reasons with the appendix B terms in Korean', () => {
    render(
      <StatusBadge status="WARN" warnReasons={['clock_skew', 'drops', 'module_disabled', 'x']} />,
      {
        wrapper: withI18n('ko'),
      },
    );
    expect(screen.getByTestId('status-badge')).toHaveTextContent(
      '경고와 함께 동작 중: · 시간 오차 · 유실 · 모듈 비활성 · 기타',
    );
  });
});

describe('alert state labels (docs/01 appendix B)', () => {
  it('T-UI-008 shows OK/PENDING/FIRING/ACKED/RESOLVED/NO_DATA as 정상/대기/발생/확인/해제/데이터 없음', () => {
    const expected = {
      OK: '정상',
      PENDING: '대기',
      FIRING: '발생',
      ACKED: '확인',
      RESOLVED: '해제',
      NO_DATA: '데이터 없음',
    } as const;
    for (const [state, label] of Object.entries(expected)) {
      const { unmount } = render(<AlertStateLabel state={state} />, { wrapper: withI18n('ko') });
      expect(
        screen.getByTestId('alert-state').querySelector('.alert-state__label'),
      ).toHaveTextContent(label);
      unmount();
    }
  });

  it('shows English labels, severity and normalises API spellings', () => {
    render(<AlertStateLabel state="firing" severity="critical" />, { wrapper: withI18n('en') });
    const label = screen.getByTestId('alert-state');
    expect(label).toHaveTextContent('Critical·Firing');
    expect(label).toHaveClass('alert-state--firing', 'alert-state--sev-critical');
    expect(normalizeAlertState('nodata')).toBe('NO_DATA');
    expect(normalizeAlertState('no_data')).toBe('NO_DATA');
    expect(normalizeAlertState('weird')).toBeNull();
  });

  it('T-UI-006 labels the kinds 요청/배치/메시지 in Korean (appendix B)', () => {
    render(<KindFilter value="HTTP" onChange={() => undefined} />, { wrapper: withI18n('ko') });
    expect(screen.getAllByRole('radio').map((radio) => radio.textContent)).toEqual([
      '요청',
      '배치',
      '메시지',
    ]);
  });
});
