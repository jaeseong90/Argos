// SPDX-License-Identifier: Apache-2.0
//
// T-UI-110: the pure rules of the incident screens (ADR-0010 C-285 (8)): the status controls with
// the 7-day reopening window, durations, the alert defaults of a declaration, the timeline type
// filter and its counts, where the postmortem draft goes, text limits in code points and the
// datetime-local conversions.
import { describe, expect, it } from 'vitest';

import type { IncidentTimelineEntry } from '../../api/incidents';

import {
  canReopen,
  countByType,
  filterTimeline,
  fits,
  fromLocalInput,
  incidentDurationMs,
  severityOfAlert,
  severityTone,
  statusActions,
  toLocalInput,
  withDraft,
} from './model';

const NOW = Date.parse('2026-12-06T10:00:00Z');

function entry(type: string, kind = 'x'): IncidentTimelineEntry {
  return { entry_id: `${type}-${kind}`, type, kind } as unknown as IncidentTimelineEntry;
}

describe('T-UI-110 incident model', () => {
  it('offers active and stable both ways and resolve; a resolved incident reopens within its window', () => {
    expect(statusActions('active', null, NOW).map((a) => a.to)).toEqual(['stable', 'resolved']);
    expect(statusActions('stable', null, NOW).map((a) => a.action)).toEqual(['active', 'resolve']);
    expect(statusActions('resolved', '2026-12-08T10:00:00Z', NOW)).toEqual([
      { to: 'active', action: 'reopen' },
    ]);
    expect(statusActions('resolved', '2026-12-06T09:59:59Z', NOW)).toEqual([]);
    expect(statusActions('resolved', null, NOW)).toEqual([]);
    expect(canReopen('2026-12-06T10:00:00Z', NOW)).toBe(true);
    expect(canReopen('not a time', NOW)).toBe(false);
  });

  it('measures the duration to the resolution or to now, never negative', () => {
    expect(incidentDurationMs('2026-12-06T09:00:00Z', null, NOW)).toBe(3_600_000);
    expect(incidentDurationMs('2026-12-06T09:00:00Z', '2026-12-06T09:30:00Z', NOW)).toBe(1_800_000);
    expect(incidentDurationMs('2026-12-06T11:00:00Z', null, NOW)).toBe(0);
    expect(incidentDurationMs('bad', null, NOW)).toBe(0);
  });

  it('declares a critical alert as SEV2 and anything else as SEV3', () => {
    expect(severityOfAlert('critical')).toBe('SEV2');
    expect(severityOfAlert('warn')).toBe('SEV3');
    expect(severityOfAlert(null)).toBe('SEV3');
    expect(severityTone('SEV1')).toBe('critical');
    expect(severityTone('SEV4')).toBe('low');
  });

  it('filters the timeline by type and counts each type', () => {
    const entries = [
      entry('note'),
      entry('alert'),
      entry('alert', 'y'),
      entry('event'),
      entry('odd'),
      entry('database', 'deadlock'),
    ];
    expect(filterTimeline(entries, new Set())).toHaveLength(6);
    expect(filterTimeline(entries, new Set(['alert'] as const)).map((e) => e.kind)).toEqual([
      'x',
      'y',
    ]);
    expect(filterTimeline(entries, new Set(['note', 'event'] as const))).toHaveLength(2);
    expect(countByType(entries)).toEqual({
      note: 1,
      incident: 0,
      alert: 2,
      event: 1,
      command: 0,
      evidence: 0,
      database: 1,
    });
  });

  it('puts the draft into an empty editor and below the text of a filled one', () => {
    expect(withDraft('', '## Summary')).toBe('## Summary');
    expect(withDraft('  \n', '## Summary')).toBe('## Summary');
    expect(withDraft('Our notes\n\n', '## Summary')).toBe('Our notes\n\n---\n\n## Summary');
  });

  it('counts limits in code points and converts datetime-local values', () => {
    expect(fits('😀'.repeat(200), 200)).toBe(true);
    expect(fits('😀'.repeat(201), 200)).toBe(false);
    expect(toLocalInput('2026-12-06T01:00:00Z', 0)).toBe('2026-12-06T01:00');
    expect(toLocalInput('2026-12-06T01:00:00Z', -540)).toBe('2026-12-06T10:00');
    expect(toLocalInput(null)).toBe('');
    expect(fromLocalInput('')).toBeNull();
    expect(fromLocalInput('nonsense')).toBeNull();
    const local = fromLocalInput('2026-12-06T10:00');
    expect(local).not.toBeNull();
    expect(new Date(local ?? '').getMinutes()).toBe(0);
  });
});
