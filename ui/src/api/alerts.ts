// SPDX-License-Identifier: Apache-2.0
//
// Server calls of the alert history and channel screens (docs/14 §4.13, docs/15 §9.9, 05 §2.9,
// WO-38) through the generated client: the event history (cursor pages, every server filter),
// the acknowledgement, one-off mutes, the per-rule statistics, the notification channels (CRUD,
// test send, webhook signing-key rotation) and the active alerts of every application
// (`GET /overview/alerts`, the pinned panel). No hand-written requests (03 §3.3); errors come back
// as ApiError (docs/14 §2.6), and errorInfo/alertErrorCode turn them into screen messages.
//
// Secrets (SEC-52, docs/16 §8): a channel's URL or recipients are sent once and never come back
// (`target_masked` only); a generated or rotated signing secret is returned once by the server and
// handed to the caller as is. Nothing here caches or stores either: the screens keep them in
// component state only while the one-time dialog is open.
import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import { isApiError } from './errors';
import type { components } from './generated/schema';

export type AlertEvent = components['schemas']['AlertEvent'];
export type AlertEventItem = components['schemas']['AlertEventItem'];
export type AlertRuleRef = components['schemas']['AlertRuleRef'];
export type AlertTarget = components['schemas']['AlertTarget'];
export type AlertDelivery = components['schemas']['AlertDelivery'];
export type AlertAck = components['schemas']['AlertAck'];
export type AlertMute = components['schemas']['AlertMute'];
export type AlertMuteRequest = components['schemas']['AlertMuteRequest'];
export type AlertRuleStats = components['schemas']['AlertRuleStats'];
export type AlertChannel = components['schemas']['ChannelView'];
export type CreatedChannel = components['schemas']['CreatedChannelView'];
export type CreateChannelRequest = components['schemas']['CreateChannelRequest'];
export type UpdateChannelRequest = components['schemas']['UpdateChannelRequest'];
export type RotatedKey = components['schemas']['RotatedKeyView'];
export type ChannelSettings = components['schemas']['ChannelSettingsView'];
export type ChannelHeaderRequest = components['schemas']['ChannelHeaderRequest'];
export type TemplatePreviewRequest = components['schemas']['TemplatePreviewRequest'];
export type TemplatePreview = components['schemas']['TemplatePreviewView'];
export type ChannelTestResult = components['schemas']['TestResultView'];
export type AlertRuleSummary = components['schemas']['AlertRule'];
export type AlertCapture = components['schemas']['AlertCapture'];
export type AlertBulkItemResult = components['schemas']['AlertBulkItemResult'];
export type AlertHealth = components['schemas']['AlertHealth'];
export type AlertHealthFinding = components['schemas']['AlertHealthFinding'];

/** Channel types (docs/14 §4.13; teams to webhook_template: ADR-0011 C-315~C-318). */
export const CHANNEL_TYPES = [
  'webhook',
  'slack',
  'email',
  'teams',
  'telegram',
  'snmp_trap',
  'webhook_template',
] as const;
export type ChannelType = (typeof CHANNEL_TYPES)[number];

/** Channel types whose requests can carry `X-Argos-Signature` (signing key rotation). */
export const SIGNABLE_CHANNEL_TYPES: readonly ChannelType[] = ['webhook', 'webhook_template'];

/**
 * Channel types that can carry a scheduled report (server `PayloadSender`): a body template and an
 * SNMP trap are alert formats only (docs/12 §5.14.2), so the report editor does not offer them.
 */
export const REPORT_CHANNEL_TYPES: readonly ChannelType[] = [
  'email',
  'slack',
  'webhook',
  'teams',
  'telegram',
];

/**
 * SNMPv3 authentication protocols a channel may use, the default first (docs/16 §8.7: MD5 is
 * refused, so it is not offered; SHA-1 is allowed with a warning).
 */
export const SNMP_AUTH_PROTOCOLS = ['sha256', 'sha224', 'sha384', 'sha512', 'sha1'] as const;
/** SNMPv3 privacy protocols, the default first (DES is refused, so it is not offered). */
export const SNMP_PRIV_PROTOCOLS = [
  'aes128',
  'aes192-blumenthal',
  'aes256-blumenthal',
  'aes192-cisco',
  'aes256-cisco',
] as const;
/** One of {@link SNMP_AUTH_PROTOCOLS}. */
export type SnmpAuthProtocol = (typeof SNMP_AUTH_PROTOCOLS)[number];
/** One of {@link SNMP_PRIV_PROTOCOLS}. */
export type SnmpPrivProtocol = (typeof SNMP_PRIV_PROTOCOLS)[number];
/** The base OID of a new SNMP trap channel (the documentation enterprise number, C-317). */
export const SNMP_DEFAULT_BASE_OID = '1.3.6.1.4.1.32473.1';

/**
 * The variables of a body template (docs/16 §8.8, server `BodyTemplate.VARIABLES`): the SEC-39
 * list and the notification variables; `labels.<key>` is allowed too.
 */
export const TEMPLATE_VARIABLES = [
  'title',
  'text',
  'severity',
  'kind',
  'state',
  'app',
  'env',
  'instance',
  'service',
  'host',
  'metric',
  'value',
  'threshold',
  'duration',
  'started_at',
  'rule',
  'group',
  'link',
  'ack_link',
  'runbook',
  'event_id',
  'items_count',
  'omitted',
  'items_text',
] as const;
/** Headers of a templated webhook at most (C-318). */
export const TEMPLATE_HEADERS_MAX = 10;
/** Longest body template, bytes of UTF-8 (C-318). */
export const TEMPLATE_MAX_BYTES = 8 * 1024;

/** Rows of an event page: the server default 100, at most 500 (docs/14 §4.13). */
export const EVENTS_PAGE_SIZE = 100;
export const EVENTS_PAGE_MAX = 500;
/** ACK note: at most 512 characters (ADR-0010 C-226 (7); the server also caps 1 KB of UTF-8). */
export const ACK_NOTE_MAX_CHARS = 512;
/** Mute reason: at most 512 characters (docs/14 §4.13 AlertMuteRequest). */
export const MUTE_REASON_MAX_CHARS = 512;
/** A one-off mute lasts at most 30 days (docs/14 §4.13). */
export const MUTE_MAX_MS = 30 * 24 * 60 * 60 * 1000;
/** Acknowledgement expiries the server accepts, in hours (ADR-0010 C-285 (4)); null: never. */
export const ACK_EXPIRY_HOURS = [1, 4, 8, 24] as const;
export type AckExpiryHours = (typeof ACK_EXPIRY_HOURS)[number];
/** Alerts of one bulk request at most (ADR-0010 C-285 (4)). */
export const BULK_MAX = 100;

/**
 * Reasons of a state transition (ADR-0010 C-227 (3), `alert_events.reason`): the closed list the
 * server records. Rows written before the column exist carry null ('—' on screen).
 */
export type AlertReason = NonNullable<AlertEvent['reason']>;

/** Every reason of the generated enum (a missing or extra key fails the type check). */
const REASONS: Readonly<Record<AlertReason, true>> = {
  condition: true,
  cleared: true,
  escalated: true,
  acked: true,
  resolved: true,
  target_gone: true,
  rule_disabled: true,
  rule_deleted: true,
  no_data: true,
  data_returned: true,
  // ADR-0010 C-285 (4): an acknowledgement taken back or expired (ACKED to FIRING).
  unacked: true,
  ack_expired: true,
};
export const ALERT_REASONS = Object.keys(REASONS) as readonly AlertReason[];

/** The reason of an event (null for old rows and for a value outside the known list). */
export function eventReason(event: { readonly reason?: unknown }): AlertReason | null {
  const reason = event.reason;
  return typeof reason === 'string' && (ALERT_REASONS as readonly string[]).includes(reason)
    ? (reason as AlertReason)
    : null;
}

/**
 * The unit of a rule reference (`rule.unit`, ADR-0010 C-227 (4) additive field): the raw string
 * for AlertValue, or null while the server does not send it.
 */
export function ruleUnit(rule: { readonly unit?: unknown }): string | null {
  return typeof rule.unit === 'string' ? rule.unit : null;
}

/** API states of the history filter (URL `state`, lower case). */
const STATE_PARAM = {
  firing: 'FIRING',
  acked: 'ACKED',
  resolved: 'RESOLVED',
  nodata: 'NO_DATA',
  pending: 'PENDING',
  ok: 'OK',
} as const;

export type AlertStateFilter = keyof typeof STATE_PARAM | 'all';

/** Filters and page of an event request (docs/14 §4.13 `GET /alerts/events`). */
export interface AlertEventsRequest {
  /** Absolute range (epoch ms), at most 366 days. */
  readonly from: number;
  readonly to: number;
  /** One application, or null for every application (05 §2.9-6). */
  readonly appId: number | null;
  readonly env: string | null;
  readonly severity: 'warn' | 'critical' | 'all';
  readonly state: AlertStateFilter;
  readonly ruleId: string | null;
  /** Only events with a failed delivery (`delivery=failed`). */
  readonly failedOnly: boolean;
  /** Rows per page (clamped to 1..500). */
  readonly limit?: number;
  /**
   * The team filter of every application's history: a team id or `mine` (ADR-0010 C-284 (3)),
   * sent only without an application.
   */
  readonly team?: string | null | undefined;
}

export interface AlertEventsQuery {
  from: string;
  to: string;
  app?: number;
  env?: string;
  severity?: string;
  state?: string;
  rule?: string;
  delivery?: string;
  cursor?: string;
  limit?: number;
  team?: string;
}

/** The query of an event request as the generated client types it (defaults left out). */
export function alertEventsQuery(
  request: AlertEventsRequest,
  cursor: string | null = null,
): AlertEventsQuery {
  const query: AlertEventsQuery = {
    from: new Date(request.from).toISOString(),
    to: new Date(request.to).toISOString(),
  };
  if (request.appId !== null) {
    query.app = request.appId;
  } else if (request.team !== undefined && request.team !== null) {
    query.team = request.team;
  }
  if (request.env !== null && request.env !== '') {
    query.env = request.env;
  }
  if (request.severity !== 'all') {
    query.severity = request.severity;
  }
  if (request.state !== 'all') {
    query.state = STATE_PARAM[request.state];
  }
  if (request.ruleId !== null) {
    query.rule = request.ruleId;
  }
  if (request.failedOnly) {
    query.delivery = 'failed';
  }
  if (cursor !== null) {
    query.cursor = cursor;
  }
  const limit = Math.min(
    EVENTS_PAGE_MAX,
    Math.max(1, Math.trunc(request.limit ?? EVENTS_PAGE_SIZE)),
  );
  if (limit !== EVENTS_PAGE_SIZE) {
    query.limit = limit;
  }
  return query;
}

function withSignal(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

type EventsEnvelope = EnvelopeOf<'/api/v1/alerts/events', 'get'>;
type AckEnvelope = EnvelopeOf<'/api/v1/alerts/events/{eventId}/ack', 'post'>;
type MutesEnvelope = EnvelopeOf<'/api/v1/alerts/mutes', 'get'>;
type MuteEnvelope = EnvelopeOf<'/api/v1/alerts/mutes', 'post'>;
type StatsEnvelope = EnvelopeOf<'/api/v1/alerts/stats', 'get'>;
type ChannelsEnvelope = EnvelopeOf<'/api/v1/alerts/channels', 'get'>;
type ChannelCreateEnvelope = EnvelopeOf<'/api/v1/alerts/channels', 'post'>;
type ChannelUpdateEnvelope = EnvelopeOf<'/api/v1/alerts/channels/{id}', 'put'>;
type ChannelTestEnvelope = EnvelopeOf<'/api/v1/alerts/channels/{id}/test', 'post'>;
type RotateEnvelope = EnvelopeOf<'/api/v1/alerts/channels/{id}/signing-key/rotate', 'post'>;
type TemplatePreviewEnvelope = EnvelopeOf<'/api/v1/alerts/channels/template-preview', 'post'>;
type OverviewAlertsEnvelope = EnvelopeOf<'/api/v1/overview/alerts', 'get'>;
type RulesEnvelope = EnvelopeOf<'/api/v1/alerts/rules', 'get'>;
type UnackEnvelope = EnvelopeOf<'/api/v1/alerts/events/{eventId}/unack', 'post'>;
type BulkAckEnvelope = EnvelopeOf<'/api/v1/alerts/events/bulk-ack', 'post'>;
type BulkMuteEnvelope = EnvelopeOf<'/api/v1/alerts/events/bulk-mute', 'post'>;
type CapturesEnvelope = EnvelopeOf<'/api/v1/alerts/events/{eventId}/captures', 'get'>;
type HealthEnvelope = EnvelopeOf<'/api/v1/alerts/health', 'get'>;

/** One page of the event history, newest first; `meta.next_cursor` continues it. */
export async function listAlertEvents(
  request: AlertEventsRequest,
  cursor: string | null = null,
  signal?: AbortSignal,
): Promise<Enveloped<AlertEvent[]>> {
  return unwrap<EventsEnvelope>(
    api().client.GET('/api/v1/alerts/events', {
      params: { query: alertEventsQuery(request, cursor) },
      ...withSignal(signal),
    }),
  );
}

/**
 * Acknowledges a firing alert (`eventId` = the FIRING event of the current firing). 409
 * invalid_state when it is no longer FIRING (already acknowledged or resolved).
 */
export async function ackAlert(
  eventId: string,
  note: string,
  expiresInHours: AckExpiryHours | null = null,
): Promise<AlertAck> {
  const trimmed = note.trim();
  // The dialog keeps the note within 512 characters and 1 KB; the server checks both again.
  const body: { note?: string; expires_in_hours?: number } = {};
  if (trimmed !== '') {
    body.note = trimmed;
  }
  if (expiresInHours !== null) {
    body.expires_in_hours = expiresInHours;
  }
  const result = await unwrap<AckEnvelope>(
    api().client.POST('/api/v1/alerts/events/{eventId}/ack', {
      params: { path: { eventId } },
      body,
    }),
  );
  return result.data;
}

/** Takes an acknowledgement back: ACKED becomes FIRING (ADR-0010 C-285 (4)); 409 when not ACKED. */
export async function unackAlert(eventId: string): Promise<void> {
  await unwrap<UnackEnvelope>(
    api().client.POST('/api/v1/alerts/events/{eventId}/unack', {
      params: { path: { eventId } },
    }),
  );
}

/** Acknowledges up to 100 active alerts; one result per id (ADR-0010 C-285 (4)). */
export async function bulkAckAlerts(
  eventIds: readonly string[],
  note: string,
  expiresInHours: AckExpiryHours | null,
): Promise<AlertBulkItemResult[]> {
  const trimmed = note.trim();
  const body: { event_ids: string[]; note?: string; expires_in_hours?: number } = {
    event_ids: eventIds.slice(0, BULK_MAX),
  };
  if (trimmed !== '') {
    body.note = trimmed;
  }
  if (expiresInHours !== null) {
    body.expires_in_hours = expiresInHours;
  }
  const result = await unwrap<BulkAckEnvelope>(
    api().client.POST('/api/v1/alerts/events/bulk-ack', { body }),
  );
  return result.data.items;
}

/** Mutes up to 100 active alerts until `to` (each its own target); one result per id. */
export async function bulkMuteAlerts(
  eventIds: readonly string[],
  to: string,
  reason: string,
): Promise<AlertBulkItemResult[]> {
  const trimmed = reason.trim();
  const body: { event_ids: string[]; to: string; reason?: string } = {
    event_ids: eventIds.slice(0, BULK_MAX),
    to,
  };
  if (trimmed !== '') {
    body.reason = trimmed;
  }
  const result = await unwrap<BulkMuteEnvelope>(
    api().client.POST('/api/v1/alerts/events/bulk-mute', { body }),
  );
  return result.data.items;
}

/** The automatic evidence of an alert episode (ADR-0010 C-285 (6)). */
export async function listAlertCaptures(
  eventId: string,
  signal?: AbortSignal,
): Promise<Enveloped<AlertCapture[]>> {
  return unwrap<CapturesEnvelope>(
    api().client.GET('/api/v1/alerts/events/{eventId}/captures', {
      params: { path: { eventId } },
      ...withSignal(signal),
    }),
  );
}

/** The alert setup health check (ADR-0010 C-285 (5)). */
export async function getAlertHealth(signal?: AbortSignal): Promise<AlertHealth> {
  const result = await unwrap<HealthEnvelope>(
    api().client.GET('/api/v1/alerts/health', withSignal(signal)),
  );
  return result.data;
}

/** The one-off mutes that have not ended (operator and above). */
export async function listAlertMutes(signal?: AbortSignal): Promise<Enveloped<AlertMute[]>> {
  return unwrap<MutesEnvelope>(api().client.GET('/api/v1/alerts/mutes', withSignal(signal)));
}

/** Creates a one-off mute (at most 30 days, ending in the future). */
export async function createAlertMute(request: AlertMuteRequest): Promise<AlertMute> {
  const result = await unwrap<MuteEnvelope>(
    api().client.POST('/api/v1/alerts/mutes', { body: request }),
  );
  return result.data;
}

/** Ends a mute now. */
export async function deleteAlertMute(muteId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/alerts/mutes/{muteId}', { params: { path: { muteId } } }),
  );
}

/** Per-rule statistics of the last 7 or 30 days (one application or every application). */
export async function getAlertStats(
  request: { readonly days: 7 | 30; readonly appId: number | null },
  signal?: AbortSignal,
): Promise<Enveloped<AlertRuleStats[]>> {
  const query: { days?: number; app?: number } = {};
  if (request.days !== 7) {
    query.days = request.days;
  }
  if (request.appId !== null) {
    query.app = request.appId;
  }
  return unwrap<StatsEnvelope>(
    api().client.GET('/api/v1/alerts/stats', { params: { query }, ...withSignal(signal) }),
  );
}

/** The rules of the history's rule filter (names and ids; one application or all). */
export async function listAlertRuleOptions(
  appId: number | null,
  signal?: AbortSignal,
): Promise<Enveloped<AlertRuleSummary[]>> {
  const query: { app?: number } = {};
  if (appId !== null) {
    query.app = appId;
  }
  return unwrap<RulesEnvelope>(
    api().client.GET('/api/v1/alerts/rules', { params: { query }, ...withSignal(signal) }),
  );
}

/** The active (FIRING and ACKED) alerts of every application (the pinned panel). */
export async function listActiveAlerts(
  env: string | null,
  signal?: AbortSignal,
  team?: string | null,
): Promise<Enveloped<AlertEventItem[]>> {
  const query: { env?: string; team?: string } = {};
  if (env !== null && env !== '') {
    query.env = env;
  }
  if (team !== undefined && team !== null) {
    query.team = team;
  }
  return unwrap<OverviewAlertsEnvelope>(
    api().client.GET('/api/v1/overview/alerts', { params: { query }, ...withSignal(signal) }),
  );
}

/** The notification channels, by name; targets masked. */
export async function listChannels(signal?: AbortSignal): Promise<Enveloped<AlertChannel[]>> {
  return unwrap<ChannelsEnvelope>(api().client.GET('/api/v1/alerts/channels', withSignal(signal)));
}

/**
 * Creates a channel (administrator). A webhook without a given secret gets a generated one,
 * returned once in `signing_key`.
 */
export async function createChannel(request: CreateChannelRequest): Promise<CreatedChannel> {
  const result = await unwrap<ChannelCreateEnvelope>(
    api().client.POST('/api/v1/alerts/channels', { body: request }),
  );
  return result.data;
}

/** Changes the re-entered fields of a channel (administrator). */
export async function updateChannel(
  channelId: string,
  request: UpdateChannelRequest,
): Promise<AlertChannel> {
  const result = await unwrap<ChannelUpdateEnvelope>(
    api().client.PUT('/api/v1/alerts/channels/{id}', {
      params: { path: { id: channelId } },
      body: request,
    }),
  );
  return result.data;
}

/** Deletes a channel; 409 invalid_state while a rule refers to it. */
export async function deleteChannel(channelId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/alerts/channels/{id}', { params: { path: { id: channelId } } }),
  );
}

/** Sends a test message through the delivery path (delivered, status code, duration only). */
export async function testChannel(channelId: string): Promise<ChannelTestResult> {
  const result = await unwrap<ChannelTestEnvelope>(
    api().client.POST('/api/v1/alerts/channels/{id}/test', {
      params: { path: { id: channelId } },
    }),
  );
  return result.data;
}

/**
 * Renders a body template with the server's fixed sample values (administrator, C-318): nothing is
 * sent. The answer is the rendered text, shown as text only.
 */
export async function previewTemplate(request: TemplatePreviewRequest): Promise<TemplatePreview> {
  const result = await unwrap<TemplatePreviewEnvelope>(
    api().client.POST('/api/v1/alerts/channels/template-preview', { body: request }),
  );
  return result.data;
}

/** Rotates a webhook signing key: the new secret is returned once. */
export async function rotateSigningKey(channelId: string): Promise<RotatedKey> {
  const result = await unwrap<RotateEnvelope>(
    api().client.POST('/api/v1/alerts/channels/{id}/signing-key/rotate', {
      params: { path: { id: channelId } },
    }),
  );
  return result.data;
}

/** Reasons of a refused channel destination (422 webhook_destination_blocked, docs/16 §8.1). */
export const DESTINATION_REASONS = [
  'scheme',
  'userinfo',
  'invalid_url',
  'dns',
  'own_address',
  'loopback',
  'private',
  'link_local',
  'unique_local',
  'shared_address',
  'multicast',
  'broadcast',
  'reserved',
  'unspecified',
  'this_network',
  'documentation',
  'benchmarking',
  'protocol_assignment',
  'invalid_host',
] as const;
export type DestinationReason = (typeof DESTINATION_REASONS)[number];

/**
 * The destination refusal of a channel request: the field (`target`, Telegram `api_base`, SNMP
 * `host`) and the reason of a 422 webhook_destination_blocked ('blocked' for a reason outside the
 * known list), or null for any other error.
 */
export function destinationBlocked(
  error: unknown,
): { readonly field: string; readonly reason: DestinationReason | 'blocked' } | null {
  if (!isApiError(error) || error.status !== 422 || error.code !== 'webhook_destination_blocked') {
    return null;
  }
  const detail = error.details.find((d) => d.field !== null);
  const reason = detail?.reason;
  return {
    field: detail?.field ?? 'target',
    reason:
      reason !== undefined && (DESTINATION_REASONS as readonly string[]).includes(reason)
        ? (reason as DestinationReason)
        : 'blocked',
  };
}

/** The reason of a destination refusal of any field, or null (see {@link destinationBlocked}). */
export function destinationBlockedReason(error: unknown): DestinationReason | 'blocked' | null {
  return destinationBlocked(error)?.reason ?? null;
}

/**
 * The `{field, reason}` of the first detail of an invalid_request: a 400, or the 422 of a channel
 * setting the server refuses (ADR-0011 C-315~C-318), if any.
 */
export function invalidField(error: unknown): { field: string; reason: string } | null {
  if (
    !isApiError(error) ||
    !(error.status === 400 || (error.status === 422 && error.code === 'invalid_request'))
  ) {
    return null;
  }
  const detail = error.details.find((d) => d.field !== null);
  return detail === undefined || detail.field === null
    ? null
    : { field: detail.field, reason: detail.reason };
}

/** True for a 409 (ACK of an alert that is no longer firing, a channel still in use). */
export function isConflict(error: unknown): boolean {
  return isApiError(error) && error.status === 409;
}
