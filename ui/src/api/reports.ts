// SPDX-License-Identifier: Apache-2.0
//
// Server calls of the reports (docs/14 §4.19, docs/15 §9.17, ADR-0010 C-275) through the generated
// client: the report list (filters and keyset pages), one report with its stored snapshot, a report
// made now, and the report schedules with their deliveries. The cache keys of these queries live in
// this file only (prefix 'reports'). Errors come back as ApiError (docs/14 §2.6): 400
// invalid_request with the detail `day: not_complete` or `day: too_old` for a period that cannot be
// reported, 409 invalid_state `schedules: too_many` at 50 schedules, 429 rate_limited past 10 new
// reports a minute.
import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import { isApiError } from './errors';
import type { components } from './generated/schema';

export type ReportSummary = components['schemas']['ReportSummary'];
export type Report = components['schemas']['Report'];
export type ReportBody = components['schemas']['ReportBody'];
export type ReportKpis = components['schemas']['ReportKpis'];
export type ReportBucket = components['schemas']['ReportBucket'];
export type ReportAppRow = components['schemas']['ReportAppRow'];
export type ReportServiceRow = components['schemas']['ReportServiceRow'];
export type ReportSqlRow = components['schemas']['ReportSqlRow'];
export type ReportErrorRow = components['schemas']['ReportErrorRow'];
export type ReportHostRow = components['schemas']['ReportHostRow'];
export type ReportDeploy = components['schemas']['ReportDeploy'];
export type ReportAlerts = components['schemas']['ReportAlerts'];
export type ReportSchedule = components['schemas']['ReportSchedule'];
export type ReportDelivery = components['schemas']['ReportDelivery'];
export type ReportKind = ReportSummary['kind'];

type ListEnvelope = EnvelopeOf<'/api/v1/reports', 'get'>;
type CreateEnvelope = EnvelopeOf<'/api/v1/reports', 'post'>;
type GetEnvelope = EnvelopeOf<'/api/v1/reports/{reportId}', 'get'>;
type SchedulesEnvelope = EnvelopeOf<'/api/v1/reports/schedules', 'get'>;
type CreateScheduleEnvelope = EnvelopeOf<'/api/v1/reports/schedules', 'post'>;
type UpdateScheduleEnvelope = EnvelopeOf<'/api/v1/reports/schedules/{scheduleId}', 'put'>;
type DeliveriesEnvelope = EnvelopeOf<'/api/v1/reports/schedules/{scheduleId}/deliveries', 'get'>;

/** The filters of the report list. */
export interface ReportFilter {
  /** One application's reports. */
  readonly app?: number | undefined;
  /** Only reports of all applications. */
  readonly allApps?: boolean | undefined;
  readonly kind?: ReportKind | undefined;
  /**
   * The team filter (a team id or `mine`, ADR-0010 C-284 (3)): without an application and outside
   * "all applications", only the reports of the team's applications.
   */
  readonly team?: string | undefined;
}

/** Cache keys (all start with 'reports'). */
export const reportKeys = {
  all: () => ['reports'] as const,
  list: (filter: ReportFilter) =>
    [
      'reports',
      'list',
      filter.app ?? null,
      filter.allApps === true,
      filter.kind ?? null,
      filter.team ?? null,
    ] as const,
  detail: (id: string) => ['reports', 'detail', id] as const,
  schedules: () => ['reports', 'schedules'] as const,
  deliveries: (scheduleId: string) => ['reports', 'deliveries', scheduleId] as const,
};

function withSignal(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** One page of reports, newest first (at most `limit`, `meta.next_cursor` for the next page). */
export async function listReports(
  filter: ReportFilter,
  cursor: string | null,
  limit: number,
  signal?: AbortSignal,
): Promise<Enveloped<ReportSummary[]>> {
  const query: Record<string, string | number | boolean> = { limit };
  if (filter.app !== undefined) {
    query.app = filter.app;
  } else if (filter.allApps === true) {
    query.all_apps = true;
  } else if (filter.team !== undefined) {
    query.team = filter.team;
  }
  if (filter.kind !== undefined) {
    query.kind = filter.kind;
  }
  if (cursor !== null) {
    query.cursor = cursor;
  }
  return unwrap<ListEnvelope>(
    api().client.GET('/api/v1/reports', { params: { query }, ...withSignal(signal) }),
  );
}

/** One report with its stored snapshot (and the deliveries of a scheduled one). */
export async function getReport(id: string, signal?: AbortSignal): Promise<Report> {
  const result = await unwrap<GetEnvelope>(
    api().client.GET('/api/v1/reports/{reportId}', {
      params: { path: { reportId: id } },
      ...withSignal(signal),
    }),
  );
  return result.data;
}

/** What "Create report" sends. */
export interface CreateReportInput {
  /** The application, or null for all applications. */
  readonly appId: number | null;
  /** The environment filter of all applications (ignored with an application). */
  readonly env: string | null;
  readonly kind: ReportKind;
  /** A day of the period (`yyyy-MM-dd`), or null for the last complete period. */
  readonly day: string | null;
}

/** Makes a report now (201) and returns it with its snapshot. */
export async function createReport(input: CreateReportInput): Promise<Report> {
  const body: components['schemas']['ReportCreateRequest'] = { kind: input.kind };
  if (input.appId !== null) {
    body.app_id = input.appId;
  } else if (input.env !== null && input.env !== '') {
    body.env = input.env;
  }
  if (input.day !== null) {
    body.day = input.day;
  }
  const result = await unwrap<CreateEnvelope>(api().client.POST('/api/v1/reports', { body }));
  return result.data;
}

/** Every report schedule, by name. */
export async function listReportSchedules(
  signal?: AbortSignal,
): Promise<Enveloped<ReportSchedule[]>> {
  return unwrap<SchedulesEnvelope>(
    api().client.GET('/api/v1/reports/schedules', withSignal(signal)),
  );
}

/** What a schedule editor sends. */
export interface ScheduleInput {
  readonly name: string;
  readonly appId: number | null;
  readonly env: string | null;
  readonly kind: ReportKind;
  /** `HH:mm` in the server's display time zone. */
  readonly sendTime: string;
  /** ISO day of week, 1 = Monday. */
  readonly weekday: number;
  readonly channelIds: readonly string[];
  readonly enabled: boolean;
}

function scheduleBody(input: ScheduleInput): components['schemas']['ReportScheduleRequest'] {
  const body: components['schemas']['ReportScheduleRequest'] = {
    name: input.name,
    kind: input.kind,
    send_time: input.sendTime,
    weekday: input.weekday,
    channel_ids: [...input.channelIds],
    enabled: input.enabled,
  };
  if (input.appId !== null) {
    body.app_id = input.appId;
  } else if (input.env !== null && input.env !== '') {
    body.env = input.env;
  }
  return body;
}

/** Creates a schedule (operators and administrators). */
export async function createReportSchedule(input: ScheduleInput): Promise<ReportSchedule> {
  const result = await unwrap<CreateScheduleEnvelope>(
    api().client.POST('/api/v1/reports/schedules', { body: scheduleBody(input) }),
  );
  return result.data;
}

/** Replaces a schedule (operators and administrators). */
export async function updateReportSchedule(
  id: string,
  input: ScheduleInput,
): Promise<ReportSchedule> {
  const result = await unwrap<UpdateScheduleEnvelope>(
    api().client.PUT('/api/v1/reports/schedules/{scheduleId}', {
      params: { path: { scheduleId: id } },
      body: scheduleBody(input),
    }),
  );
  return result.data;
}

/** Deletes a schedule; its reports stay. */
export async function deleteReportSchedule(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/reports/schedules/{scheduleId}', {
      params: { path: { scheduleId: id } },
    }),
  );
}

/** The latest deliveries of a schedule, newest first. */
export async function listScheduleDeliveries(
  id: string,
  signal?: AbortSignal,
): Promise<ReportDelivery[]> {
  const result = await unwrap<DeliveriesEnvelope>(
    api().client.GET('/api/v1/reports/schedules/{scheduleId}/deliveries', {
      params: { path: { scheduleId: id } },
      ...withSignal(signal),
    }),
  );
  return result.data;
}

/** True for the 400 of a period that has not ended yet. */
export function isPeriodNotComplete(error: unknown): boolean {
  return isApiError(error) && error.status === 400 && error.hasDetail('not_complete', 'day');
}

/** True for the 400 of a period that starts too long ago. */
export function isPeriodTooOld(error: unknown): boolean {
  return isApiError(error) && error.status === 400 && error.hasDetail('too_old', 'day');
}

/** True for the 409 at 50 schedules. */
export function isScheduleLimit(error: unknown): boolean {
  return (
    isApiError(error) &&
    error.status === 409 &&
    error.code === 'invalid_state' &&
    error.hasDetail('too_many', 'schedules')
  );
}
