// SPDX-License-Identifier: Apache-2.0
//
// T-UI-092a, T-UI-092b: the GC events of the instance metrics tab (F-A38, ADR-0010 C-282 (1)): the
// chart markers (major collections and pauses of 1 s or more, a long pause critical, at most 200),
// the table with its summary, the highlighted long pauses, the "Long pauses only" switch, and
// collector and cause names as text.
// Requirements (test/README.md §5): { type: 'req', description: 'F-A38' }, { type: 'req', description: 'SEC-61' }
import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import type { GcEvent, GcEvents } from '../../../api/postmortem';
import { appTree } from '../commands/testing/fixtures';

import { gcEventMarkers, GcEventsPanel, MAX_GC_MARKERS } from './GcEventsPanel';

function event(overrides: Partial<Record<keyof GcEvent, unknown>> = {}): GcEvent {
  return {
    ts: '2026-12-04T10:00:00.000Z',
    duration_ms: 12,
    collector: 'G1 Young Generation',
    gc: 'g1',
    gc_type: 'young',
    pause: true,
    major: false,
    action: 'end of minor GC',
    cause: 'G1 Evacuation Pause',
    heap_before_bytes: 300_000_000,
    heap_after_bytes: 100_000_000,
    reclaimed_bytes: 200_000_000,
    pools: [],
    gc_id: 1,
    ...overrides,
  } as GcEvent;
}

function answer(events: GcEvent[]): GcEvents {
  return {
    summary: {
      events: events.length,
      long_pauses: 1,
      max_pause_ms: 1_500,
      pause_ms: 1_512,
      reclaimed_bytes: 400_000_000,
    },
    events,
  };
}

describe('T-UI-092a GC event markers', () => {
  it('marks major collections and long pauses only; a long pause is critical', () => {
    const markers = gcEventMarkers([
      event({ gc_id: 1 }),
      event({ gc_id: 2, duration_ms: 1_500, ts: '2026-12-04T10:00:05.000Z' }),
      event({
        gc_id: 3,
        major: true,
        collector: 'G1 Old Generation',
        ts: '2026-12-04T10:00:01.000Z',
      }),
      event({ gc_id: 4, duration_ms: 5_000, pause: false, gc_type: 'concurrent' }),
    ]);
    expect(markers.map((m) => m.severity ?? null)).toEqual([null, 'critical']);
    expect(markers.every((m) => m.type === 'gc')).toBe(true);
    expect(markers[1]?.title).toBe('G1 Young Generation · G1 Evacuation Pause');
  });

  it('keeps the longest when there are more than the cap', () => {
    const many = Array.from({ length: MAX_GC_MARKERS + 50 }, (_, i) =>
      event({ gc_id: i, major: true, duration_ms: i }),
    );
    const markers = gcEventMarkers(many);
    expect(markers).toHaveLength(MAX_GC_MARKERS);
    expect(markers.some((m) => m.id.includes('-49-'))).toBe(false);
  });
});

describe('T-UI-092b GC events table', () => {
  it('shows the summary, the rows, a highlighted long pause and collected names as text', () => {
    render(
      appTree(
        <GcEventsPanel
          answer={answer([
            event({ gc_id: 2, duration_ms: 1_500, cause: 'Allocation Failure <img src=x>' }),
            event({ gc_id: 1 }),
          ])}
          truncated={false}
          error={null}
          onRetry={() => undefined}
          longOnly={false}
          onLongOnlyChange={() => undefined}
        />,
      ).element,
    );
    expect(screen.getByTestId('gc-events-summary')).toHaveTextContent('2 events');
    const rows = screen.getAllByTestId('gc-event-row');
    expect(rows).toHaveLength(2);
    const long = rows.find((r) => r.getAttribute('data-long-pause') === 'true');
    expect(long).toBeDefined();
    expect(long).toHaveTextContent('Long pause');
    expect(long).toHaveTextContent('Allocation Failure <img src=x>');
    expect(long?.querySelector('img')).toBeNull();
    expect(screen.getAllByTestId('gc-event-long-pause')).toHaveLength(1);
  });

  it('the switch asks for long pauses only', () => {
    const change = vi.fn();
    render(
      appTree(
        <GcEventsPanel
          answer={answer([])}
          truncated={false}
          error={null}
          onRetry={() => undefined}
          longOnly={false}
          onLongOnlyChange={change}
        />,
      ).element,
    );
    fireEvent.click(screen.getByTestId('gc-events-long-only'));
    expect(change).toHaveBeenCalledWith(true);
  });
});
