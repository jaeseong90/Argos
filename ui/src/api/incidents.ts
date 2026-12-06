// SPDX-License-Identifier: Apache-2.0
//
// Server calls of incidents (docs/14 §4.22, docs/15 §9.20, ADR-0010 C-285 (8)) through the
// generated client: the list (filters and keyset pages), its header statistics, the open count of
// the top bar, one incident with its texts, declaration, changes, deletion, the merged timeline,
// notes, linked alerts, "what changed", the postmortem draft and the Markdown download link. The
// cache keys of these queries live in this file only (prefix 'incidents'). Errors come back as
// ApiError (docs/14 §2.6): 400 limit_exceeded (`incidents: too_many_open`, `notes: too_many`,
// `alerts: too_many`), 409 invalid_state (`status: reopen_window_passed`, `not_allowed`,
// `conflict`), 404 for an incident or application the caller may not see.
import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import { isApiError } from './errors';
import type { components } from './generated/schema';

export type IncidentSummary = components['schemas']['IncidentSummary'];
export type Incident = components['schemas']['Incident'];
export type IncidentApp = components['schemas']['IncidentApp'];
export type IncidentStats = components['schemas']['IncidentStats'];
export type IncidentOpenCount = components['schemas']['IncidentOpenCount'];
export type IncidentCommander = components['schemas']['IncidentCommander'];
export type IncidentTimelineEntry = components['schemas']['IncidentTimelineEntry'];
export type IncidentLinkedAlert = components['schemas']['IncidentLinkedAlert'];
export type IncidentChange = components['schemas']['IncidentChange'];
export type IncidentSeverity = IncidentSummary['severity'];
export type IncidentStatus = IncidentSummary['status'];

type ListEnvelope = EnvelopeOf<'/api/v1/incidents', 'get'>;
type CreateEnvelope = EnvelopeOf<'/api/v1/incidents', 'post'>;
type StatsEnvelope = EnvelopeOf<'/api/v1/incidents/stats', 'get'>;
type OpenCountEnvelope = EnvelopeOf<'/api/v1/incidents/open-count', 'get'>;
type CommandersEnvelope = EnvelopeOf<'/api/v1/incidents/commanders', 'get'>;
type GetEnvelope = EnvelopeOf<'/api/v1/incidents/{incidentId}', 'get'>;
type UpdateEnvelope = EnvelopeOf<'/api/v1/incidents/{incidentId}', 'patch'>;
type TimelineEnvelope = EnvelopeOf<'/api/v1/incidents/{incidentId}/timeline', 'get'>;
type NoteEnvelope = EnvelopeOf<'/api/v1/incidents/{incidentId}/notes', 'post'>;
type AlertsEnvelope = EnvelopeOf<'/api/v1/incidents/{incidentId}/alerts', 'get'>;
type ChangesEnvelope = EnvelopeOf<'/api/v1/incidents/{incidentId}/changes', 'get'>;
type DraftEnvelope = EnvelopeOf<'/api/v1/incidents/{incidentId}/postmortem/draft', 'get'>;

/** The four fixed severities, most severe first. */
export const INCIDENT_SEVERITIES = ['SEV1', 'SEV2', 'SEV3', 'SEV4'] as const;

/** The statuses in their order. */
export const INCIDENT_STATUSES = ['active', 'stable', 'resolved'] as const;

/** Characters of a title at most. */
export const TITLE_MAX = 200;
/** Characters of the impact text at most. */
export const IMPACT_MAX = 2_000;
/** Characters of the summary, the root cause and the postmortem each at most. */
export const LONG_TEXT_MAX = 20_000;
/** Characters of a note at most. */
export const NOTE_MAX = 4_000;
/** Applications of an incident at most. */
export const APPS_MAX = 20;
/** Channels picked at the declaration at most. */
export const CHANNELS_MAX = 10;

/** The filters of the list. */
export interface IncidentFilter {
  /** `open` (active and stable), one status, or all. */
  readonly status?: 'open' | IncidentStatus | undefined;
  readonly severity?: IncidentSeverity | undefined;
  readonly app?: number | undefined;
  /** The team filter (a team id or `mine`, ADR-0010 C-284 (3)). */
  readonly team?: string | undefined;
  /** Incidents linking one alert event (the alert detail). */
  readonly alertEvent?: string | undefined;
}

/** Cache keys (all start with 'incidents'). */
export const incidentKeys = {
  all: () => ['incidents'] as const,
  list: (filter: IncidentFilter) =>
    [
      'incidents',
      'list',
      filter.status ?? null,
      filter.severity ?? null,
      filter.app ?? null,
      filter.team ?? null,
      filter.alertEvent ?? null,
    ] as const,
  stats: (team: string | undefined) => ['incidents', 'stats', team ?? null] as const,
  openCount: () => ['incidents', 'open-count'] as const,
  commanders: () => ['incidents', 'commanders'] as const,
  detail: (id: string) => ['incidents', 'detail', id] as const,
  timeline: (id: string) => ['incidents', 'timeline', id] as const,
  alerts: (id: string) => ['incidents', 'alerts', id] as const,
  changes: (id: string) => ['incidents', 'changes', id] as const,
};

function withSignal(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

function path(id: string): { path: { incidentId: string } } {
  return { path: { incidentId: id } };
}

/** One page of incidents, newest start first (`meta.next_cursor` for the next page). */
export async function listIncidents(
  filter: IncidentFilter,
  cursor: string | null,
  limit: number,
  signal?: AbortSignal,
): Promise<Enveloped<IncidentSummary[]>> {
  const query: Record<string, string | number> = { limit };
  if (filter.status !== undefined) {
    query.status = filter.status;
  }
  if (filter.severity !== undefined) {
    query.severity = filter.severity;
  }
  if (filter.app !== undefined) {
    query.app = filter.app;
  }
  if (filter.team !== undefined) {
    query.team = filter.team;
  }
  if (filter.alertEvent !== undefined) {
    query.alert_event = filter.alertEvent;
  }
  if (cursor !== null) {
    query.cursor = cursor;
  }
  return unwrap<ListEnvelope>(
    api().client.GET('/api/v1/incidents', { params: { query }, ...withSignal(signal) }),
  );
}

/** The list header numbers of the incidents the caller may see. */
export async function getIncidentStats(
  team: string | undefined,
  signal?: AbortSignal,
): Promise<IncidentStats> {
  const query: Record<string, string> = {};
  if (team !== undefined) {
    query.team = team;
  }
  const result = await unwrap<StatsEnvelope>(
    api().client.GET('/api/v1/incidents/stats', { params: { query }, ...withSignal(signal) }),
  );
  return result.data;
}

/** The active and stable incidents the caller may see (the top bar count). */
export async function getOpenIncidentCount(signal?: AbortSignal): Promise<IncidentOpenCount> {
  const result = await unwrap<OpenCountEnvelope>(
    api().client.GET('/api/v1/incidents/open-count', withSignal(signal)),
  );
  return result.data;
}

/** The users who may lead an incident (operators and administrators). */
export async function listCommanders(signal?: AbortSignal): Promise<IncidentCommander[]> {
  const result = await unwrap<CommandersEnvelope>(
    api().client.GET('/api/v1/incidents/commanders', withSignal(signal)),
  );
  return result.data;
}

/** One incident with its texts. */
export async function getIncident(id: string, signal?: AbortSignal): Promise<Incident> {
  const result = await unwrap<GetEnvelope>(
    api().client.GET('/api/v1/incidents/{incidentId}', { params: path(id), ...withSignal(signal) }),
  );
  return result.data;
}

/** What a declaration sends. */
export interface DeclareInput {
  readonly title: string;
  readonly severity: IncidentSeverity;
  readonly appIds: readonly number[];
  readonly commanderId?: string | undefined;
  readonly impact?: string | undefined;
  readonly channelIds?: readonly string[] | undefined;
  /** The alert event it is declared from (linked; defaults title, severity, app, start). */
  readonly alertEventId?: string | undefined;
  /** The start (ISO-8601); defaults to the alert's time, else now. */
  readonly startedAt?: string | undefined;
}

/** Declares an incident (operators). */
export async function declareIncident(input: DeclareInput): Promise<Incident> {
  const body: components['schemas']['IncidentDeclareRequest'] = {
    title: input.title,
    severity: input.severity,
    app_ids: [...input.appIds],
  };
  if (input.commanderId !== undefined) {
    body.commander_id = input.commanderId;
  }
  if (input.impact !== undefined && input.impact.trim() !== '') {
    body.impact = input.impact;
  }
  if (input.channelIds !== undefined && input.channelIds.length > 0) {
    body.channel_ids = [...input.channelIds];
  }
  if (input.alertEventId !== undefined) {
    body.alert_event_id = input.alertEventId;
  }
  if (input.startedAt !== undefined) {
    body.started_at = input.startedAt;
  }
  const result = await unwrap<CreateEnvelope>(api().client.POST('/api/v1/incidents', { body }));
  return result.data;
}

/** A change; absent fields keep their values, an empty string clears an optional text or time. */
export type IncidentPatch = components['schemas']['IncidentUpdateRequest'];

/** Changes an incident (operators). */
export async function updateIncident(id: string, patch: IncidentPatch): Promise<Incident> {
  const result = await unwrap<UpdateEnvelope>(
    api().client.PATCH('/api/v1/incidents/{incidentId}', { params: path(id), body: patch }),
  );
  return result.data;
}

/** Deletes an incident (administrators). */
export async function deleteIncident(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/incidents/{incidentId}', { params: path(id) }),
  );
}

/** The merged timeline (`meta.range_from`, `range_to`: the window of the read-only sources). */
export async function getIncidentTimeline(
  id: string,
  signal?: AbortSignal,
): Promise<Enveloped<IncidentTimelineEntry[]>> {
  return unwrap<TimelineEnvelope>(
    api().client.GET('/api/v1/incidents/{incidentId}/timeline', {
      params: path(id),
      ...withSignal(signal),
    }),
  );
}

/** Adds a note (operators); `ts` back-dates it (ISO-8601). */
export async function addIncidentNote(
  id: string,
  text: string,
  ts?: string,
): Promise<IncidentTimelineEntry> {
  const body: components['schemas']['IncidentNoteRequest'] = { text };
  if (ts !== undefined) {
    body.ts = ts;
  }
  const result = await unwrap<NoteEnvelope>(
    api().client.POST('/api/v1/incidents/{incidentId}/notes', { params: path(id), body }),
  );
  return result.data;
}

/** Deletes a note (its author or an administrator). */
export async function deleteIncidentNote(id: string, noteId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/incidents/{incidentId}/notes/{noteId}', {
      params: { path: { incidentId: id, noteId } },
    }),
  );
}

/** The linked alerts the caller may see. */
export async function getIncidentAlerts(
  id: string,
  signal?: AbortSignal,
): Promise<IncidentLinkedAlert[]> {
  const result = await unwrap<AlertsEnvelope>(
    api().client.GET('/api/v1/incidents/{incidentId}/alerts', {
      params: path(id),
      ...withSignal(signal),
    }),
  );
  return result.data;
}

/** Links an alert of the history (operators; linking twice changes nothing). */
export async function attachIncidentAlert(id: string, eventId: string): Promise<void> {
  await expectNoContent(
    api().client.POST('/api/v1/incidents/{incidentId}/alerts', {
      params: path(id),
      body: { event_id: eventId },
    }),
  );
}

/** Unlinks an alert (operators). */
export async function detachIncidentAlert(id: string, eventId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/incidents/{incidentId}/alerts/{eventId}', {
      params: { path: { incidentId: id, eventId } },
    }),
  );
}

/** What changed in the hour before the start, nearest first. */
export async function getIncidentChanges(
  id: string,
  signal?: AbortSignal,
): Promise<Enveloped<IncidentChange[]>> {
  return unwrap<ChangesEnvelope>(
    api().client.GET('/api/v1/incidents/{incidentId}/changes', {
      params: path(id),
      ...withSignal(signal),
    }),
  );
}

/** The postmortem draft for the editor (plain text with Markdown headings). */
export async function getPostmortemDraft(id: string, signal?: AbortSignal): Promise<string> {
  const result = await unwrap<DraftEnvelope>(
    api().client.GET('/api/v1/incidents/{incidentId}/postmortem/draft', {
      params: path(id),
      ...withSignal(signal),
    }),
  );
  return result.data.text;
}

/** The same-origin download path of the Markdown postmortem (an `<a download>` target). */
export function postmortemDownloadHref(id: string): string {
  return `/api/v1/incidents/${encodeURIComponent(id)}/postmortem.md`;
}

/** Whether an error is the 400 of a limit, with its detail field (`incidents`, `notes`, ...). */
export function limitField(error: unknown): string | null {
  if (!isApiError(error) || error.code !== 'limit_exceeded') {
    return null;
  }
  return error.details[0]?.field ?? null;
}

/** The detail reason of a 409 invalid_state (`reopen_window_passed`, `not_allowed`, `conflict`). */
export function invalidStateReason(error: unknown): string | null {
  if (!isApiError(error) || error.status !== 409) {
    return null;
  }
  return error.details[0]?.reason ?? 'conflict';
}
