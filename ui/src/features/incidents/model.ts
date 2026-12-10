// SPDX-License-Identifier: Apache-2.0
//
// Pure rules of the incident screens (docs/15 §9.20, ADR-0010 C-285 (8)): the status controls an
// incident offers (active and stable both ways and to resolved, resolved back to active within the
// reopening window), durations, the timeline entry types of the filter, the alert defaults of a
// declaration (critical SEV2, warn SEV3), where the postmortem draft goes, and the clock of the
// durations of open incidents.
import { useEffect, useState } from 'react';

import type { IncidentSeverity, IncidentStatus, IncidentTimelineEntry } from '../../api/incidents';

/** The entry types of the timeline filter, in their order. */
export const TIMELINE_TYPES = [
  'note',
  'incident',
  'alert',
  'event',
  'command',
  'evidence',
  'database',
] as const;

export type TimelineType = (typeof TIMELINE_TYPES)[number];

/** A status change the screen offers: the target and its button text key. */
export interface StatusAction {
  readonly to: IncidentStatus;
  /** Key under incidents:status.action. */
  readonly action: 'stable' | 'resolve' | 'reopen' | 'active';
}

/**
 * The status changes of an incident now: active offers stable and resolve, stable offers active
 * and resolve, resolved offers reopen until `reopenUntil` and nothing after.
 */
export function statusActions(
  status: IncidentStatus,
  reopenUntil: string | null,
  now: number,
): StatusAction[] {
  switch (status) {
    case 'active':
      return [
        { to: 'stable', action: 'stable' },
        { to: 'resolved', action: 'resolve' },
      ];
    case 'stable':
      return [
        { to: 'active', action: 'active' },
        { to: 'resolved', action: 'resolve' },
      ];
    case 'resolved':
      return canReopen(reopenUntil, now) ? [{ to: 'active', action: 'reopen' }] : [];
  }
}

/** Whether a resolved incident may still be reopened (until `reopenUntil`). */
export function canReopen(reopenUntil: string | null, now: number): boolean {
  if (reopenUntil === null) {
    return false;
  }
  const until = Date.parse(reopenUntil);
  return Number.isFinite(until) && now <= until;
}

/** Milliseconds from the start to the resolution, or to now while not resolved (never negative). */
export function incidentDurationMs(
  startedAt: string,
  resolvedAt: string | null,
  now: number,
): number {
  const start = Date.parse(startedAt);
  const end = resolvedAt === null ? now : Date.parse(resolvedAt);
  if (!Number.isFinite(start) || !Number.isFinite(end)) {
    return 0;
  }
  return Math.max(0, end - start);
}

/** The severity of an incident declared from an alert: critical SEV2, anything else SEV3. */
export function severityOfAlert(alertSeverity: string | null | undefined): IncidentSeverity {
  return alertSeverity === 'critical' ? 'SEV2' : 'SEV3';
}

/** The entries of the chosen types (all types when the set is empty), in their order. */
export function filterTimeline(
  entries: readonly IncidentTimelineEntry[],
  types: ReadonlySet<TimelineType>,
): IncidentTimelineEntry[] {
  if (types.size === 0) {
    return [...entries];
  }
  return entries.filter((e) => types.has(e.type));
}

/** How many entries each type has (for the filter's counts). */
export function countByType(
  entries: readonly IncidentTimelineEntry[],
): Record<TimelineType, number> {
  const out: Record<TimelineType, number> = {
    note: 0,
    incident: 0,
    alert: 0,
    event: 0,
    command: 0,
    evidence: 0,
    database: 0,
  };
  for (const e of entries) {
    if ((TIMELINE_TYPES as readonly string[]).includes(e.type)) {
      out[e.type] += 1;
    }
  }
  return out;
}

/**
 * The postmortem text after "Fill draft": an empty editor takes the draft, a filled one keeps its
 * text and gets the draft below a separator (nothing typed is lost).
 */
export function withDraft(current: string, draft: string): string {
  if (current.trim() === '') {
    return draft;
  }
  return `${current.trimEnd()}\n\n---\n\n${draft}`;
}

/** The length of a text in code points, as the server counts it. */
export function charCount(text: string): number {
  return Array.from(text).length;
}

/** A text that fits its limit (in code points, as the server counts). */
export function fits(text: string, max: number): boolean {
  return charCount(text) <= max;
}

/** A severity's CSS modifier (badge colour). */
export function severityTone(severity: IncidentSeverity): 'critical' | 'major' | 'minor' | 'low' {
  switch (severity) {
    case 'SEV1':
      return 'critical';
    case 'SEV2':
      return 'major';
    case 'SEV3':
      return 'minor';
    case 'SEV4':
      return 'low';
  }
}

/** A local `datetime-local` input value of an instant (minutes), or '' for null. */
export function toLocalInput(iso: string | null, offsetMinutes?: number): string {
  if (iso === null) {
    return '';
  }
  const ms = Date.parse(iso);
  if (!Number.isFinite(ms)) {
    return '';
  }
  const offset = offsetMinutes ?? new Date(ms).getTimezoneOffset();
  const local = new Date(ms - offset * 60_000);
  return local.toISOString().slice(0, 16);
}

/** The ISO instant of a `datetime-local` input value, or null when empty or invalid. */
export function fromLocalInput(value: string): string | null {
  if (value.trim() === '') {
    return null;
  }
  const ms = new Date(value).getTime();
  return Number.isFinite(ms) ? new Date(ms).toISOString() : null;
}

/** The current time, refreshed every `intervalMs` (durations of open incidents). */
export function useNow(intervalMs = 30_000): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const id = setInterval(() => {
      setNow(Date.now());
    }, intervalMs);
    return () => {
      clearInterval(id);
    };
  }, [intervalMs]);
  return now;
}
